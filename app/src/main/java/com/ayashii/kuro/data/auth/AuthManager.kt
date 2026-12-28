package com.ayashii.kuro.data.auth

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.safeGetLong
import com.ayashii.kuro.data.safeGetString
import com.ayashii.kuro.data.remote.TrustedHosts
import com.ayashii.kuro.data.remote.executeWithValidatedRedirects
import com.ayashii.kuro.data.remote.readStringCapped
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class UserAccount(
    val name: String,
    val email: String,
    val channelHandle: String,
    val avatarUrl: String,
    val cookie: String,
    val authUser: String = "0",
    val pageId: String = ""
)

class AuthManager private constructor(private val context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    /* Run-3 potong C: bounded derived client (total callTimeout,
       automatic redirects off); hops are validated against the
       InnerTube allowlist before connecting at each call site. */
    private val httpClient = com.ayashii.kuro.data.remote.HttpClientProvider.apiClient
    private val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _authState = MutableStateFlow<UserAccount?>(loadStoredAccount())
    val authState: StateFlow<UserAccount?> = _authState.asStateFlow()

    /* One-entry fingerprint cache keyed by the exact cookie string:
       currentAccountFingerprint() is called on hot paths (every
       snapshot/history/playlist account check) and used to re-parse
       the cookie, re-hash and re-hex on every call. Only the current
       session's cookie is ever stored (see fingerprintForCookie), and
       the entry is dropped on login, cookie merge and logout, so no
       previous account's cookie is retained after a switch. The
       cached value is byte-identical to a fresh computation. */
    @Volatile
    private var fingerprintCache: Pair<String, String>? = null

    /* Monotonic account-session generation. It changes on every login and
       logout (including re-login as the same account), but NOT on profile
       refreshes or cookie merges. Async work captures the generation when it
       starts and must discard its result / skip its write when the generation
       has moved on, so a slow operation from a previous session can never
       land in the next account. */
    private val accountGeneration = AtomicLong(0L)

    fun currentAccountGeneration(): Long = accountGeneration.get()

    fun isCurrentAccountGeneration(generation: Long): Boolean =
        accountGeneration.get() == generation

    /* Stable, non-reversible identity of an account session, derived from the
       long-lived SAPISID-family cookie (falling back to the whole cookie).
       Two logins as the same Google account normally share it, a different
       account does not. Used only to tell "re-authenticated as the same
       account" apart from an actual account switch; never logged or sent. */
    fun accountFingerprint(account: UserAccount?): String? {
        if (account == null) {
            /* Signed out: never retain the previous session's cookie
               in the fingerprint cache. */
            fingerprintCache = null
            return null
        }
        val cookie = account.cookie.takeIf { it.isNotBlank() } ?: return null
        return fingerprintForCookie(cookie)
    }

    fun currentAccountFingerprint(): String? = accountFingerprint(_authState.value)

    private fun fingerprintForCookie(cookie: String): String {
        fingerprintCache?.let { cached ->
            if (cached.first == cookie) return cached.second
        }
        val map = parseCookies(cookie)
        val identity = map["SAPISID"]
            ?: map["__Secure-3PAPISID"]
            ?: map["__Secure-1PAPISID"]
            ?: cookie
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
        val fingerprint = bytes.toHex()
        /* Cache only the live session's cookie: a fingerprint computed
           for a stored/previous cookie (login comparison, a fetch
           racing logout or an account switch) must not leave that
           cookie retained here. Check-and-store holds this monitor,
           the same one login/merge/logout hold while clearing the
           cache and publishing the new state, so a racing store can
           never land after logout's clear. */
        synchronized(this) {
            if (_authState.value?.cookie == cookie) {
                fingerprintCache = cookie to fingerprint
            }
        }
        return fingerprint
    }

    /* Lowercase hex via a char table; identical output to the old
       "%02x".format per byte, without the formatter allocation. */
    private fun ByteArray.toHex(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    private fun loadStoredAccount(): UserAccount? {
        /* Safe getters throughout: this runs in the _authState
           initializer, so one poisoned key type used to crash
           construction on every cold start. A poisoned cookie key
           is removed and reads as signed out; poisoned profile
           fields fall back to their defaults. Credentials are never
           quarantined/backed up. */
        val rawCookie = readStoredCookie(migratePlaintext = true) ?: return null
        val cookie = sanitizeCookieHeader(rawCookie)
        if (cookie.isBlank()) return null
        var name = prefs.safeGetString(KEY_NAME, "YouTube User") ?: "YouTube User"
        var email = prefs.safeGetString(KEY_EMAIL, "") ?: ""
        var handle = prefs.safeGetString(KEY_HANDLE, "") ?: ""
        val rawAvatar = prefs.safeGetString(KEY_AVATAR, "") ?: ""
        val avatar = normalizeAvatarUrl(rawAvatar)
        val authUser = sanitizeAuthUser(prefs.safeGetString(KEY_AUTH_USER, "0") ?: "0").ifBlank { "0" }
        val pageId = sanitizePageId(prefs.safeGetString(KEY_PAGE_ID, "") ?: "")

        if (name.startsWith("{") || name.contains("\"runs\"")) {
            name = parseRawJsonRuns(name).ifBlank { "YouTube User" }
        }
        if (email.startsWith("{") || email.contains("\"runs\"")) {
            email = parseRawJsonRuns(email)
        }
        if (handle.startsWith("{") || handle.contains("\"runs\"")) {
            handle = parseRawJsonRuns(handle)
        }

        return UserAccount(name, email, handle, avatar, cookie, authUser, pageId)
    }

    private fun sanitizeCookieHeader(raw: String): String {
        /* No control characters may reach a Cookie header value. */
        return raw.filter { it >= ' ' && it != '\u007F' }.trim()
    }

    /* Profile fields arrive from page JS / account payloads; bound them
       before persisting so a hostile or broken payload cannot bloat prefs
       or smuggle control characters into the UI. */
    private fun sanitizeProfileText(raw: String, maxLength: Int): String =
        raw.filter { it >= ' ' && it != '\u007F' }.trim().take(maxLength)

    private fun sanitizeAuthUser(raw: String): String {
        val v = raw.trim()
        return if (v.isNotEmpty() && v.length <= 4 && v.all { it.isDigit() }) v else ""
    }

    private fun sanitizePageId(raw: String): String {
        val v = raw.trim()
        return if (v.length <= 64 && v.all { it.isLetterOrDigit() || it == '_' || it == '-' }) v else ""
    }

    fun normalizeAvatarUrl(raw: String): String {
        if (raw.isBlank() || raw.length > 2048) return ""
        var u = raw.trim().replace("\\/", "/").replace("\\u0026", "&").replace("\\u003d", "=")
        if (u.startsWith("//")) {
            u = "https:$u"
        }
        /* Only https on a Google user-content host may be persisted and
           later fetched by the image loader. Anything else (http, LAN or
           attacker hosts injected via the login page or a compromised
           account payload) is dropped; callers keep the previous avatar
           or fall back to the placeholder. */
        if (!com.ayashii.kuro.data.remote.TrustedHosts.isAvatarUrl(u)) return ""
        u = u.replace(AVATAR_SIZE_REGEX, "=s240-c")
        if (!u.contains("=s") && !u.contains("=w")) {
            u = "$u=s240-c"
        }
        return u
    }

    /* Legacy stored profile fields (name/email/handle) may hold raw
       runs JSON from older builds. It is local prefs data, but a
       corrupt or bloated value must not reach org.json unbounded:
       its parser recurses per nesting level (StackOverflowError is
       an Error, not caught by catch (Exception)) and materializes
       one DOM node per element. JsonGuard bounds depth and node
       count before parsing; the
       length cap bounds a single huge string value, which neither
       scan counts. A legitimate runs/simpleText value is a few
       hundred bytes, far below all three budgets. Over-budget
       values fail closed to "" (callers fall back to a placeholder
       name / empty email/handle) instead of surfacing raw JSON. */
    private fun parseRawJsonRuns(jsonStr: String): String {
        if (jsonStr.length > MAX_LEGACY_PROFILE_JSON_LENGTH ||
            JsonGuard.exceeds(
                jsonStr, JsonGuard.MAX_JSON_DEPTH, MAX_LEGACY_PROFILE_JSON_NODES
            )
        ) {
            return ""
        }
        return try {
            val json = JSONObject(jsonStr)
            extractTextFromAny(json)
        } catch (_: Exception) {
            jsonStr
        } catch (_: StackOverflowError) {
            /* Defense in depth: the depth scan above should already
               have rejected anything deep enough to overflow. */
            ""
        }
    }

    private fun extractTextFromAny(obj: Any?): String {
        if (obj == null) return ""
        return when (obj) {
            is String -> obj.trim()
            is JSONObject -> {
                val runs = obj.optJSONArray("runs")
                if (runs != null && runs.length() > 0) {
                    val sb = StringBuilder()
                    for (i in 0 until runs.length()) {
                        sb.append(runs.optJSONObject(i)?.optString("text", "").orEmpty())
                    }
                    val joined = sb.toString().trim()
                    if (joined.isNotBlank()) return joined
                }
                obj.optString("simpleText", "").trim()
            }
            else -> ""
        }
    }

    private fun extractBestThumbnailUrl(photoObj: JSONObject?): String {
        if (photoObj == null) return ""
        val directThumbs = photoObj.optJSONArray("thumbnails")
            ?: photoObj.optJSONObject("musicThumbnailRenderer")?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            ?: photoObj.optJSONObject("avatar")?.optJSONArray("thumbnails")
        if (directThumbs != null && directThumbs.length() > 0) {
            val raw = directThumbs.optJSONObject(directThumbs.length() - 1)?.optString("url", "").orEmpty()
            return normalizeAvatarUrl(raw)
        }
        return ""
    }

    fun isLoggedIn(): Boolean = _authState.value != null

    fun getCookie(): String? = _authState.value?.cookie

    /* Cookie plus the generation it belongs to, read atomically so a
       caller tagging a request can never pair one account's cookie with
       the next account's generation. */
    @Synchronized
    fun cookieWithGeneration(): Pair<String, Long>? {
        val cookie = _authState.value?.cookie?.takeIf { it.isNotBlank() } ?: return null
        return cookie to currentAccountGeneration()
    }

    fun getAuthUser(): String = _authState.value?.authUser?.ifBlank { "0" } ?: "0"

    fun getPageId(): String = _authState.value?.pageId.orEmpty()

    fun parseCookies(cookieStr: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        cookieStr.split(";")
            .map { it.trim() }
            .filter { it.contains("=") }
            .forEach { part ->
                val idx = part.indexOf("=")
                val key = part.substring(0, idx).trim()
                val value = part.substring(idx + 1).trim()
                if (key.isNotEmpty() && (value.isNotEmpty() || !result.containsKey(key))) {
                    result[key] = value
                }
            }
        return result
    }

    fun getSapisidHash(origin: String = "https://music.youtube.com", cookieOverride: String? = null): String? {
        val cookie = cookieOverride ?: getCookie() ?: return null
        val map = parseCookies(cookie)
        val sapisid = map["SAPISID"]
            ?: map["__Secure-3PAPISID"]
            ?: map["__Secure-1PAPISID"]
            ?: return null
        if (sapisid.isBlank()) return null
        val time = System.currentTimeMillis() / 1000
        val sha1 = sha1Hex("$time $sapisid $origin")
        return "SAPISIDHASH ${time}_$sha1"
    }

    /* Tags a request that carries the session cookie with the account
       generation that issued it, so the HTTP interceptor can bind merged
       Set-Cookie rotations to that session. */
    fun tagAuthGeneration(reqBuilder: Request.Builder, generation: Long) {
        reqBuilder.tag(
            com.ayashii.kuro.data.remote.AuthGenerationTag::class.java,
            com.ayashii.kuro.data.remote.AuthGenerationTag(generation)
        )
    }

    /* Applies the current account's credentials. When [expectedGeneration]
       is given and the account session has changed since the caller captured
       it, nothing is applied and false is returned so the caller aborts
       instead of silently re-targeting the request at the new account.
       Synchronized with login/logout/merge so a request is never built from
       a half-switched account. Anonymous requests (no account, generation
       still current) return true with nothing applied.

       [requestUrl] is mandatory for credential attachment: OkHttp's
       Request.Builder does not expose the URL it was given, so callers
       pass the URL they set on the builder. Credentials are attached only
       when it parses as https on a youtube.com/google.com host; otherwise
       false is returned and the caller must abort rather than send the
       request (this is what keeps server-supplied tracking URLs from
       harvesting the session cookie). The SAPISIDHASH [origin] is held to
       the same allowlist. */
    @Synchronized
    fun applyAuthToRequest(
        reqBuilder: Request.Builder,
        payload: JSONObject? = null,
        origin: String = "https://music.youtube.com",
        expectedGeneration: Long? = null,
        requestUrl: String? = null
    ): Boolean {
        if (expectedGeneration != null && !isCurrentAccountGeneration(expectedGeneration)) {
            return false
        }
        val account = _authState.value ?: return true
        val cookie = sanitizeCookieHeader(account.cookie)
        if (cookie.isBlank()) return true
        val trustedHosts = com.ayashii.kuro.data.remote.TrustedHosts
        if (!trustedHosts.isAuthUrl(requestUrl) || !trustedHosts.isAuthUrl(origin)) {
            Log.w("KuroAuth", "Refusing to attach session credentials to untrusted URL")
            return false
        }
        reqBuilder.header("Cookie", cookie)
        tagAuthGeneration(reqBuilder, expectedGeneration ?: currentAccountGeneration())
        val authUser = account.authUser.ifBlank { "0" }
        reqBuilder.header("X-Goog-AuthUser", authUser)
        if (account.pageId.isNotBlank()) {
            reqBuilder.header("X-Goog-PageId", account.pageId)
            payload?.optJSONObject("context")?.let { ctx ->
                val userObj = ctx.optJSONObject("user") ?: JSONObject().also { ctx.put("user", it) }
                userObj.put("onBehalfOfUser", account.pageId)
            }
        }
        getSapisidHash(origin, cookie)?.let { hash ->
            reqBuilder.header("Authorization", hash)
        }
        return true
    }

    private fun sha1Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.toHex()
    }

    /* Returns true only when the new session was accepted (published in
       memory, and persisted unless encryption/commit failure forced the
       memory-only path below). Callers must not report login success on
       false: the previous session, if any, is still the active one
       (run-3 #24). */
    @Synchronized
    fun handleLoginSuccess(
        cookie: String,
        initialName: String = "",
        initialAvatar: String = "",
        initialEmail: String = "",
        authUser: String = "0",
        pageId: String = ""
    ): Boolean {
        val cleanCookie = sanitizeCookieHeader(cookie)
        if (cleanCookie.isBlank() || cleanCookie.length > MAX_COOKIE_LENGTH) return false
        /* A login is only a login when it carries a SAPISID-family identity
           cookie; anything else must not replace the stored session. */
        val cookieKeys = parseCookies(cleanCookie).keys
        if (cookieKeys.none { it == "SAPISID" || it == "__Secure-3PAPISID" || it == "__Secure-1PAPISID" }) return false
        val cleanAvatar = normalizeAvatarUrl(initialAvatar)
        val validInitialName = sanitizeProfileText(initialName, 200)
            .takeIf { it.isNotBlank() && it != "null" } ?: ""
        /* Stored profile fields belong to whoever was signed in before. Only
           reuse them when this login is the same account re-authenticating;
           on an account switch they would leak the previous account's name,
           email, avatar and pageId into the new session until (unless) the
           profile fetch overwrites them. */
        val storedCookie = readStoredCookie(migratePlaintext = false)
        val sameAccount = !storedCookie.isNullOrBlank() &&
            fingerprintForCookie(storedCookie) == fingerprintForCookie(cleanCookie)
        val savedName = when {
            validInitialName.isNotBlank() -> validInitialName
            sameAccount -> prefs.safeGetString(KEY_NAME, "YouTube User") ?: "YouTube User"
            else -> "YouTube User"
        }
        val savedAvatar = when {
            cleanAvatar.isNotBlank() -> cleanAvatar
            sameAccount -> normalizeAvatarUrl(prefs.safeGetString(KEY_AVATAR, "") ?: "")
            else -> ""
        }
        val savedEmail = when {
            initialEmail.isNotBlank() -> sanitizeProfileText(initialEmail, 320)
            sameAccount -> prefs.safeGetString(KEY_EMAIL, "") ?: ""
            else -> ""
        }
        val savedHandle = if (sameAccount) prefs.safeGetString(KEY_HANDLE, "") ?: "" else ""
        val resolvedAuthUser = sanitizeAuthUser(authUser).ifBlank {
            if (sameAccount) sanitizeAuthUser(prefs.safeGetString(KEY_AUTH_USER, "0") ?: "0").ifBlank { "0" } else "0"
        }
        val resolvedPageId = sanitizePageId(pageId).ifBlank {
            if (sameAccount) sanitizePageId(prefs.safeGetString(KEY_PAGE_ID, "") ?: "") else ""
        }

        val initialAccount = UserAccount(
            name = savedName,
            email = savedEmail,
            channelHandle = savedHandle,
            avatarUrl = savedAvatar,
            cookie = cleanCookie,
            authUser = resolvedAuthUser,
            pageId = resolvedPageId
        )
        /* Write every profile field unconditionally so no stale value from a
           previous account survives in prefs when the new login did not
           provide one. */
        val editor = prefs.edit()
        if (!putCookie(editor, cleanCookie)) {
            /* Run-2 #10: Keystore encryption failed, so the session is
               kept in memory only for this process instead of being
               persisted in plaintext. Both stored representations are
               removed so a previous account's cookie cannot resurrect
               on the next start; the user simply has to sign in again
               after a restart on such a device. */
            Log.w("KuroAuth", "Cookie encryption unavailable; session will not persist")
            editor.remove(KEY_COOKIE).remove(KEY_COOKIE_ENC)
        }
        editor
            .putString(KEY_NAME, savedName)
            .putString(KEY_EMAIL, savedEmail)
            .putString(KEY_HANDLE, savedHandle)
            .putString(KEY_AVATAR, savedAvatar)
            .putString(KEY_AUTH_USER, resolvedAuthUser)
            .putString(KEY_PAGE_ID, resolvedPageId)
        if (!sameAccount) editor.remove(KEY_LAST_CHECK)
        /* Run-3 #4: commit synchronously and check the result before
           publishing. With apply(), process death before the async disk
           write landed resurrected the previous account's stored
           cookie/profile on the next start. On commit failure the new
           session is kept memory-only (like the encryption-failure path
           above) and both stored cookie representations are removed with
           a checked commit, so the previous session cannot come back;
           the user signs in again after a restart. */
        val committed = runCatching { editor.commit() }.getOrDefault(false)
        if (!committed) {
            Log.w("KuroAuth", "Login could not be persisted; session will not persist")
            val cleared = runCatching {
                prefs.edit().remove(KEY_COOKIE).remove(KEY_COOKIE_ENC).commit()
            }.getOrDefault(false)
            if (!cleared) {
                Log.w("KuroAuth", "Stored session could not be cleared after login commit failure")
            }
        }

        /* Bump before publishing the new account so collectors reacting to
           the new state already observe the new generation, and any async
           work captured under the old generation is stale from here on. */
        val generation = accountGeneration.incrementAndGet()
        fingerprintCache = null
        _authState.value = initialAccount

        authScope.launch {
            fetchAccountInfo(cleanCookie, generation)
        }
        return true
    }

    /* Merges Set-Cookie rotations into the current session. The HTTP
       interceptor passes the generation tagged on the issuing request and
       the host that actually answered (per redirect hop), and stale or
       unattributed responses are dropped. As a second line of defense
       identity cookies are never added, overwritten or deleted here: a
       late response from a previous account must not be able to replace
       the new account's SAPISID/SID-family cookies. Login is the only
       source of identity cookies; only session/rotation cookies merge.

       Cookie attributes are honored instead of discarded, because the
       stored session is a flat header replayed to youtube.com/google.com
       hosts and every path, with no per-cookie scope stored (run-2 #9):
       - The responding host must be one of the exact hosts the app talks
         to authenticated (music/www/m youtube, accounts.google.com), so
         a less-trusted subdomain cannot toss cookies into the session.
       - An explicit Domain attribute is required and must be exactly
         youtube.com or google.com (the scope the flat header is
         replayed at) and domain-match the responding host. A missing
         Domain is a host-only cookie (RFC 6265) and a subdomain Domain
         is narrower than the replay scope; merging either would widen
         it to every host, so both are rejected.
       - An explicit Path=/ is required. A missing Path means the
         default-path of the request URI, and any other Path is
         narrower than "/"; merging either would widen it to every
         path, so both are rejected.
       - Duplicate Domain/Path attributes are malformed and rejected
         rather than letting attribute order decide the scope.
       - Max-Age<=0 / a past Expires deletes the (non-identity) cookie,
         under the same scope requirements, so a narrowly-scoped
         deletion cannot delete a broadly-scoped cookie.
       - __Secure- prefixed cookies must carry Secure. __Host- cookies
         are host-only by definition (no Domain allowed), so the
         explicit-Domain rule above always rejects them. */
    @Synchronized
    fun mergeResponseCookies(
        setCookieHeaders: List<String>,
        expectedGeneration: Long? = null,
        responseHost: String? = null
    ) {
        if (expectedGeneration == null || !isCurrentAccountGeneration(expectedGeneration)) return
        val host = responseHost?.lowercase()?.trimEnd('.') ?: return
        if (host !in COOKIE_MERGE_HOSTS) return
        val current = _authState.value ?: return
        if (setCookieHeaders.isEmpty()) return
        val merged = LinkedHashMap<String, String>(parseCookies(current.cookie))
        var changed = false
        for (rawHeader in setCookieHeaders) {
            val parts = rawHeader.split(";")
            val pair = parts.firstOrNull()?.trim().orEmpty()
            val eqIdx = pair.indexOf("=")
            if (eqIdx <= 0) continue
            val key = pair.substring(0, eqIdx).trim()
            val value = pair.substring(eqIdx + 1).trim()
            if (key.isEmpty() || key.length > 256 || value.length > 4096) continue
            if (!key.all { it > ' ' && it != '\u007F' && it !in "()<>@,;:\\\"/?={}" }) continue
            if (value.any { it < ' ' || it == '\u007F' }) continue
            if (key in IDENTITY_COOKIE_KEYS) continue

            var domain: String? = null
            var path: String? = null
            var secure = false
            var expired = false
            var maxAgeSeen = false
            var malformed = false
            for (attrRaw in parts.drop(1)) {
                val attr = attrRaw.trim()
                val aEq = attr.indexOf("=")
                val aName = (if (aEq >= 0) attr.substring(0, aEq) else attr).trim().lowercase()
                val aValue = if (aEq >= 0) attr.substring(aEq + 1).trim() else ""
                when (aName) {
                    "domain" -> {
                        if (domain != null) malformed = true
                        domain = aValue.lowercase().removePrefix(".").trimEnd('.')
                    }
                    "path" -> {
                        if (path != null) malformed = true
                        path = aValue
                    }
                    "secure" -> secure = true
                    "max-age" -> {
                        val seconds = aValue.toLongOrNull()
                        if (seconds == null) {
                            malformed = true
                        } else {
                            /* Max-Age wins over Expires when both are sent. */
                            maxAgeSeen = true
                            expired = seconds <= 0L
                        }
                    }
                    "expires" -> if (!maxAgeSeen) {
                        val whenMs = parseCookieExpiry(aValue)
                        if (whenMs != null && whenMs <= System.currentTimeMillis()) expired = true
                    }
                }
            }
            if (malformed) continue
            /* Run-2 #9: absent Path is default-path scope, absent Domain
               is host-only scope. The flat session header has no place
               to record either, so only cookies explicitly scoped to
               Path=/ on an apex domain the responding host belongs to
               may merge; everything narrower is dropped, not widened. */
            if (path != "/") continue
            val cookieDomain = domain ?: continue
            val domainOk = (cookieDomain == "youtube.com" || cookieDomain == "google.com") &&
                (host == cookieDomain || host.endsWith(".$cookieDomain"))
            if (!domainOk) continue
            if (key.startsWith("__Secure-") && !secure) continue
            if (key.startsWith("__Host-")) continue

            if (expired || value.isEmpty() || value.equals("deleted", ignoreCase = true)) {
                if (merged.remove(key) != null) changed = true
            } else if (merged[key] != value) {
                if (!merged.containsKey(key) && merged.size >= MAX_COOKIE_COUNT) continue
                merged[key] = value
                changed = true
            }
        }
        if (changed) {
            val updatedCookie = merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
            if (updatedCookie.length > MAX_COOKIE_LENGTH) return
            val editor = prefs.edit()
            if (!putCookie(editor, updatedCookie)) {
                /* Run-2 #10: never persist the merged cookie in
                   plaintext. Drop the merge entirely so the in-memory
                   and stored cookies stay consistent (a later response
                   retries the rotation); the existing session, encrypted
                   or in-memory-only, is untouched. */
                Log.w("KuroAuth", "Cookie encryption unavailable; dropping cookie merge")
                return
            }
            editor.apply()
            fingerprintCache = null
            _authState.value = current.copy(cookie = updatedCookie)
        }
    }

    private fun parseCookieExpiry(raw: String): Long? {
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in formats) {
            try {
                val format = SimpleDateFormat(pattern, Locale.US)
                format.isLenient = false
                return format.parse(raw)?.time
            } catch (_: Exception) {
                /* Try the next historical cookie date format. */
            }
        }
        return null
    }

    fun refreshAccountInfoIfNeeded(force: Boolean = false) {
        val current = _authState.value ?: return
        if (current.cookie.isBlank()) return
        val lastCheck = prefs.safeGetLong(KEY_LAST_CHECK, 0L)
        /* A future timestamp (clock rollback / corrupt value) is
           stale, not fresh forever. */
        val ageMs = System.currentTimeMillis() - lastCheck
        val isStale = ageMs < 0L || ageMs >= 12L * 60L * 60L * 1000L
        val needsRefresh = force ||
            isStale ||
            current.avatarUrl.isBlank() ||
            current.name.isBlank() ||
            current.name == "YouTube User"
        if (needsRefresh) {
            val generation = currentAccountGeneration()
            val cookie = current.cookie
            authScope.launch {
                if (!isCurrentAccountGeneration(generation)) return@launch
                prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
                fetchAccountInfo(cookie, generation)
            }
        }
    }

    @Synchronized
    fun updateProfile(
        name: String,
        email: String,
        avatarUrl: String,
        channelHandle: String = "",
        authUser: String = "",
        pageId: String = "",
        expectedGeneration: Long? = null,
        /* True when [pageId] came from the selected/header identity
           itself (run-3 #29): a blank value then means that identity
           has no pageId and any stale one must be cleared, instead of
           the usual keep-previous fallback for best-effort scrapes. */
        pageIdAuthoritative: Boolean = false
    ) {
        /* Profile data fetched for a previous session must never be written
           onto whichever account happens to be current when it arrives. */
        if (expectedGeneration != null && !isCurrentAccountGeneration(expectedGeneration)) return
        val current = _authState.value ?: return
        val cleanName = sanitizeProfileText(name, 200).takeIf { it.isNotBlank() && it != "null" }
        val newName = if (!cleanName.isNullOrBlank()) cleanName else current.name
        val cleanEmail = sanitizeProfileText(email, 320)
        val newEmail = if (cleanEmail.isNotBlank() && cleanEmail != "null") cleanEmail else current.email
        val normAvatar = normalizeAvatarUrl(avatarUrl)
        val newAvatar = if (normAvatar.isNotBlank()) normAvatar else current.avatarUrl
        val cleanHandle = sanitizeProfileText(channelHandle, 100)
        val newHandle = if (cleanHandle.isNotBlank() && cleanHandle != "null") cleanHandle else current.channelHandle
        val newAuthUser = sanitizeAuthUser(authUser).ifBlank { current.authUser }
        val newPageId = if (pageIdAuthoritative) {
            sanitizePageId(pageId)
        } else {
            sanitizePageId(pageId).ifBlank { current.pageId }
        }

        /* No-op refresh (the common case once the profile is known):
           every resulting field already equals the live account, so
           skip the prefs rewrite and the StateFlow emission. The
           persisted values already describe this same profile; a
           legacy raw value in prefs re-normalizes to these fields on
           load exactly as it did for the live account. */
        if (newName == current.name && newEmail == current.email &&
            newAvatar == current.avatarUrl && newHandle == current.channelHandle &&
            newAuthUser == current.authUser && newPageId == current.pageId
        ) {
            return
        }

        prefs.edit()
            .putString(KEY_NAME, newName)
            .putString(KEY_EMAIL, newEmail)
            .putString(KEY_AVATAR, newAvatar)
            .putString(KEY_HANDLE, newHandle)
            .putString(KEY_AUTH_USER, newAuthUser)
            .putString(KEY_PAGE_ID, newPageId)
            .apply()

        _authState.value = current.copy(
            name = newName,
            email = newEmail,
            channelHandle = newHandle,
            avatarUrl = newAvatar,
            authUser = newAuthUser,
            pageId = newPageId
        )
        Log.d("KuroAuth", "Profile updated")
    }

    suspend fun fetchAccountInfo(
        cookie: String,
        expectedGeneration: Long = currentAccountGeneration()
    ) {
        if (!isCurrentAccountGeneration(expectedGeneration)) return
        if (tryFetchAccountMenu(cookie, isMusic = true, expectedGeneration)) return
        if (!isCurrentAccountGeneration(expectedGeneration)) return
        if (tryFetchAccountMenu(cookie, isMusic = false, expectedGeneration)) return
        if (!isCurrentAccountGeneration(expectedGeneration)) return
        if (tryFetchAccountsList(cookie, expectedGeneration)) return
        if (!isCurrentAccountGeneration(expectedGeneration)) return
        tryScrapeWebProfile(cookie, expectedGeneration)
    }

    private fun extractAccountDetailsFromJson(root: JSONObject, expectedGeneration: Long): Boolean {
        var foundName = ""
        var foundEmail = ""
        var foundHandle = ""
        var foundAvatar = ""
        /* Run-3 #29: pageId is bound to the selected/header identity
           only. Null means no such identity was seen yet; a selected
           accountItem (priority 2) outranks a header renderer
           (priority 1), so a header token can never override the
           selected identity, and an authoritative blank clears any
           stale pageId instead of keeping it. Unselected items
           (priority 0) never contribute a pageId, even when they are
           inspected as a name/avatar fallback. */
        var authoritativePageId: String? = null
        var authoritativePageIdPriority = 0

        fun inspectRenderer(obj: JSONObject, isHeader: Boolean, pageIdPriority: Int) {
            val nameCandidate = extractTextFromAny(obj.opt("accountName"))
                .ifBlank { extractTextFromAny(obj.opt("name")) }
            val emailCandidate = extractTextFromAny(obj.opt("email"))
                .ifBlank {
                    val byline = extractTextFromAny(obj.opt("accountByline"))
                    if (byline.contains("@")) byline else ""
                }
            val handleCandidate = extractTextFromAny(obj.opt("channelHandle"))
            val photoCandidate = extractBestThumbnailUrl(obj.optJSONObject("accountPhoto"))
                .ifBlank { extractBestThumbnailUrl(obj.optJSONObject("avatar")) }

            if (nameCandidate.isNotBlank() && (foundName.isBlank() || isHeader)) {
                foundName = nameCandidate
            }
            if (emailCandidate.isNotBlank() && (foundEmail.isBlank() || isHeader)) {
                foundEmail = emailCandidate
            }
            if (handleCandidate.isNotBlank() && (foundHandle.isBlank() || isHeader)) {
                foundHandle = handleCandidate
            }
            if (photoCandidate.isNotBlank() && (foundAvatar.isBlank() || isHeader)) {
                foundAvatar = photoCandidate
            }

            if (pageIdPriority > 0) {
                var pid = ""
                val tokens = obj.optJSONObject("serviceEndpoint")
                    ?.optJSONObject("selectActiveIdentityEndpoint")
                    ?.optJSONArray("supportedTokens")
                if (tokens != null) {
                    for (i in 0 until tokens.length()) {
                        val tok = tokens.optJSONObject(i) ?: continue
                        val candidate = tok.optJSONObject("pageIdToken")
                            ?.optString("pageId", "").orEmpty()
                        if (candidate.isNotBlank()) {
                            pid = candidate
                            break
                        }
                    }
                }
                when {
                    pageIdPriority > authoritativePageIdPriority -> {
                        authoritativePageId = pid
                        authoritativePageIdPriority = pageIdPriority
                    }
                    /* Same identity tier seen again: a non-blank token
                       overwrites, a blank one does not erase it (the
                       header and selected item describe the same
                       identity; only one of them may carry the token). */
                    pageIdPriority == authoritativePageIdPriority && pid.isNotBlank() -> {
                        authoritativePageId = pid
                    }
                }
            }
        }

        fun walk(node: Any?, depth: Int = 0) {
            /* Depth cap: a deeply nested account payload must not blow the
               stack. Real account-menu trees are far shallower than this. */
            if (depth > 64) return
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("activeAccountHeaderRenderer")?.let {
                        inspectRenderer(it, isHeader = true, pageIdPriority = 1)
                    }
                    node.optJSONObject("googleAccountHeaderRenderer")?.let {
                        inspectRenderer(it, isHeader = true, pageIdPriority = 1)
                    }
                    node.optJSONObject("accountItem")?.let { item ->
                        val isSelected = item.optBoolean("isSelected", false)
                        if (isSelected || (foundName.isBlank() && foundAvatar.isBlank())) {
                            inspectRenderer(
                                item,
                                isHeader = isSelected,
                                pageIdPriority = if (isSelected) 2 else 0
                            )
                        }
                    }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        walk(node.opt(k), depth + 1)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until node.length()) {
                        walk(node.opt(i), depth + 1)
                    }
                }
            }
        }

        walk(root)

        if (foundName.isNotBlank() || foundAvatar.isNotBlank()) {
            updateProfile(
                name = foundName,
                email = foundEmail,
                avatarUrl = foundAvatar,
                channelHandle = foundHandle,
                pageId = authoritativePageId.orEmpty(),
                expectedGeneration = expectedGeneration,
                pageIdAuthoritative = authoritativePageId != null
            )
            return true
        }
        if (authoritativePageId != null) {
            /* No usable profile, but the selected/header identity was
               seen: still apply its pageId (or clear a stale one) so
               requests cannot keep acting for a previous identity,
               then report failure so the caller tries the next
               profile source. Blank fields keep the current profile. */
            updateProfile(
                name = "",
                email = "",
                avatarUrl = "",
                pageId = authoritativePageId.orEmpty(),
                expectedGeneration = expectedGeneration,
                pageIdAuthoritative = true
            )
        }
        return false
    }

    /* Run-2 #32: the 4 MB byte cap alone admits ~1.3M empty objects,
       which JSONObject materializes as ~1.3M HashMap nodes before the
       depth-capped, length-capped profile extraction can run (and
       OutOfMemoryError is not caught by the fetchers). Bound the DOM
       before parsing: JsonGuard rejects nesting deep enough to overflow
       org.json's recursive parser, and JsonGuard's node scan bounds
       the DOM node count directly.
       Real account-menu/accounts-list payloads are far below it;
       over-budget bodies are a fetch failure, like over-size ones. */
    private fun parseAccountInfoJson(text: String): JSONObject? {
        if (text.isBlank() || JsonGuard.exceeds(
                text, JsonGuard.MAX_JSON_DEPTH, MAX_ACCOUNT_INFO_JSON_NODES
            )
        ) return null
        return JsonGuard.parseObjectOrNull(text)
    }

    private fun tryFetchAccountMenu(cookie: String, isMusic: Boolean, expectedGeneration: Long): Boolean {
        if (!isCurrentAccountGeneration(expectedGeneration)) return false
        try {
            val origin = if (isMusic) "https://music.youtube.com" else "https://www.youtube.com"
            val clientName = if (isMusic) "WEB_REMIX" else "WEB"
            val clientNum = if (isMusic) "67" else "1"
            val clientVer = if (isMusic) "1.20241028.01.00" else "2.20241028.01.00"
            val sapisidHash = getSapisidHash(origin, cookie)
            /* Snapshot from the initiating session, not whatever account is
               current when this runs. */
            val snapshot = _authState.value?.takeIf { accountFingerprint(it) == fingerprintForCookie(cookie) }
            val authUser = snapshot?.authUser?.ifBlank { "0" } ?: "0"
            val pageId = snapshot?.pageId.orEmpty()

            val jsonBody = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", clientName)
                        put("clientVersion", clientVer)
                        put("hl", "en")
                        put("gl", "US")
                    })
                    if (pageId.isNotBlank()) {
                        put("user", JSONObject().apply {
                            put("onBehalfOfUser", pageId)
                        })
                    }
                })
            }

            val reqBuilder = Request.Builder()
                .url("$origin/youtubei/v1/account/account_menu")
                .header("Content-Type", "application/json")
                .header("Cookie", sanitizeCookieHeader(cookie))
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-Goog-AuthUser", authUser)
                .header("X-YouTube-Client-Name", clientNum)
                .header("X-YouTube-Client-Version", clientVer)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36")
                .post(jsonBody.toString().toRequestBody("application/json".toMediaType()))

            if (pageId.isNotBlank()) {
                reqBuilder.header("X-Goog-PageId", pageId)
            }
            if (sapisidHash != null) {
                reqBuilder.header("Authorization", sapisidHash)
            }
            tagAuthGeneration(reqBuilder, expectedGeneration)

            httpClient.executeWithValidatedRedirects(
                reqBuilder.build(),
                TrustedHosts::isInnerTubeUrl
            ).use { resp ->
                val respString = resp.body.readStringCapped(MAX_ACCOUNT_INFO_BYTES).orEmpty()
                if (resp.isSuccessful && respString.isNotBlank()) {
                    val json = parseAccountInfoJson(respString)
                    if (json != null && extractAccountDetailsFromJson(json, expectedGeneration)) {
                        return true
                    }
                }
            }
        } catch (e: StackOverflowError) {
            /* org.json parses recursively; a hostile nesting depth must
               fail this fetch, not crash the app. */
            Log.d("KuroAuth", "Account menu payload too deeply nested")
        } catch (e: Exception) {
            Log.d("KuroAuth", "Account menu fetch error: ${e.message}")
        }
        return false
    }

    private fun tryFetchAccountsList(cookie: String, expectedGeneration: Long): Boolean {
        if (!isCurrentAccountGeneration(expectedGeneration)) return false
        try {
            val origin = "https://www.youtube.com"
            val sapisidHash = getSapisidHash(origin, cookie)
            val authUser = _authState.value?.takeIf { accountFingerprint(it) == fingerprintForCookie(cookie) }
                ?.authUser?.ifBlank { "0" } ?: "0"
            val jsonBody = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20241028.01.00")
                        put("hl", "en")
                        put("gl", "US")
                    })
                })
            }
            val reqBuilder = Request.Builder()
                .url("$origin/youtubei/v1/account/accounts_list")
                .header("Content-Type", "application/json")
                .header("Cookie", sanitizeCookieHeader(cookie))
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-Goog-AuthUser", authUser)
                .header("X-YouTube-Client-Name", "1")
                .header("X-YouTube-Client-Version", "2.20241028.01.00")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36")
                .post(jsonBody.toString().toRequestBody("application/json".toMediaType()))

            if (sapisidHash != null) {
                reqBuilder.header("Authorization", sapisidHash)
            }
            tagAuthGeneration(reqBuilder, expectedGeneration)

            httpClient.executeWithValidatedRedirects(
                reqBuilder.build(),
                TrustedHosts::isInnerTubeUrl
            ).use { resp ->
                val respString = resp.body.readStringCapped(MAX_ACCOUNT_INFO_BYTES).orEmpty()
                if (resp.isSuccessful && respString.isNotBlank()) {
                    val json = parseAccountInfoJson(respString)
                    if (json != null && extractAccountDetailsFromJson(json, expectedGeneration)) {
                        return true
                    }
                }
            }
        } catch (e: StackOverflowError) {
            Log.d("KuroAuth", "Accounts list payload too deeply nested")
        } catch (e: Exception) {
            Log.d("KuroAuth", "Accounts list fetch error: ${e.message}")
        }
        return false
    }

    private fun tryScrapeWebProfile(cookie: String, expectedGeneration: Long): Boolean {
        val urls = listOf("https://music.youtube.com/", "https://www.youtube.com/")
        val userRegex = Regex("\"(?:USER_NAME|ACCOUNT_NAME)\"\\s*:\\s*\"([^\"]+)\"")
        val delegatedRegex = Regex("\"DELEGATED_SESSION_ID\"\\s*:\\s*\"([^\"]+)\"")
        val sessionIdxRegex = Regex("\"SESSION_INDEX\"\\s*:\\s*\"?(\\d+)\"?")
        val avatarUrlRegex = Regex("https?:\\\\?/\\\\?/(?:yt3\\.ggpht\\.com|lh3\\.googleusercontent\\.com)[^\"'\\s\\\\]+")
        val simpleNameRegex = Regex("\"accountName\"\\s*:\\s*\\{\\s*\"simpleText\"\\s*:\\s*\"([^\"]+)\"")

        for (url in urls) {
            if (!isCurrentAccountGeneration(expectedGeneration)) return false
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .header("Cookie", sanitizeCookieHeader(cookie))
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36")
                    .get()
                tagAuthGeneration(reqBuilder, expectedGeneration)
                val req = reqBuilder.build()

                httpClient.executeWithValidatedRedirects(req, TrustedHosts::isInnerTubeUrl).use { resp ->
                    val html = resp.body.readStringCapped(MAX_PROFILE_HTML_BYTES).orEmpty()
                    if (!resp.isSuccessful || html.isBlank()) return@use

                    var scrapedName = userRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
                    val delegatedSessionId = delegatedRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
                    val sessionIndex = sessionIdxRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
                    val avatarMatch = avatarUrlRegex.find(html)?.value.orEmpty()

                    if (scrapedName.isBlank()) {
                        scrapedName = simpleNameRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
                    }
                    val normAvatar = normalizeAvatarUrl(avatarMatch)
                    if (scrapedName.isNotBlank() || normAvatar.isNotBlank() || delegatedSessionId.isNotBlank()) {
                        updateProfile(
                            name = scrapedName,
                            email = "",
                            avatarUrl = normAvatar,
                            authUser = sessionIndex,
                            pageId = delegatedSessionId,
                            expectedGeneration = expectedGeneration
                        )
                        if (scrapedName.isNotBlank() && normAvatar.isNotBlank()) {
                            return true
                        }
                    }
                }
            } catch (_: StackOverflowError) {
            } catch (_: Exception) {}
        }
        return false
    }
    /* --- Session cookie at rest -------------------------------------------
       The cookie is stored AES-256/GCM-encrypted under a key that never
       leaves the Android Keystore (platform APIs only, no new dependency;
       KeyGenParameterSpec/GCM are available since API 23, minSdk is 26).
       Stored format under KEY_COOKIE_ENC: "v1:" + Base64(IV || ciphertext).

       Failure policy is fail-closed (run-2 #10): the long-lived session
       cookie is never persisted in plaintext.
       - Encrypting fails at login (broken OEM Keystore): the session
         lives in memory only for this process and both stored
         representations are removed, so no previous cookie resurrects
         and nothing recoverable is left in prefs. The user signs in
         again after a restart on such a device.
       - Encrypting fails during a cookie merge: the merge is dropped,
         keeping the in-memory and stored cookies consistent.
       - A legacy plaintext cookie is migrated only after the encrypted
         copy round-trips back to the identical value, with the
         plaintext key removed in the same commit. If migration cannot
         encrypt, the plaintext key is removed and the value is returned
         for this process only, so the current session survives but the
         plaintext copy does not.
       - Decrypting fails with no plaintext copy: report "no session"
         without clearing prefs, so a transient Keystore error does not
         destroy the stored login. */
    private fun readStoredCookie(migratePlaintext: Boolean): String? {
        val encrypted = prefs.safeGetString(KEY_COOKIE_ENC, null)
        val plaintext = prefs.safeGetString(KEY_COOKIE, null)
        if (!encrypted.isNullOrBlank()) {
            val decrypted = decryptCookie(encrypted)
            if (!decrypted.isNullOrBlank()) {
                if (plaintext != null) {
                    /* Migration finished encrypting but was interrupted
                       before removing the plaintext copy. */
                    runCatching { prefs.edit().remove(KEY_COOKIE).commit() }
                }
                return decrypted
            }
            if (plaintext.isNullOrBlank()) {
                Log.w("KuroAuth", "Stored session cookie could not be decrypted")
                return null
            }
            /* Fall through to the plaintext copy below; the undecryptable
               encrypted copy is kept (it may be a transient Keystore
               error) unless migration overwrites it. */
        }
        if (plaintext.isNullOrBlank()) return null
        if (!migratePlaintext) {
            /* The login path only compares fingerprints here and then
               overwrites or removes both representations itself. */
            return plaintext
        }
        val migrated = encryptCookie(plaintext)
        if (migrated != null && decryptCookie(migrated) == plaintext) {
            val committed = runCatching {
                prefs.edit()
                    .putString(KEY_COOKIE_ENC, migrated)
                    .remove(KEY_COOKIE)
                    .commit()
            }.getOrDefault(false)
            if (!committed) {
                Log.w("KuroAuth", "Cookie encryption migration could not be committed")
                runCatching { prefs.edit().remove(KEY_COOKIE).commit() }
            }
        } else {
            /* Fail closed: do not keep the plaintext copy on disk just
               because encryption is unavailable. The caller still gets
               the value, so this process keeps its session; it simply
               will not persist across a restart. */
            Log.w("KuroAuth", "Cookie encryption unavailable; session will not persist")
            runCatching { prefs.edit().remove(KEY_COOKIE).commit() }
        }
        return plaintext
    }

    /* Writes [cookie] encrypted into [editor] and removes the plaintext
       representation, returning true. On encryption failure the editor
       is left untouched and false is returned; callers decide between
       an in-memory-only session (login) and dropping the write (merge).
       Plaintext is never written. */
    private fun putCookie(editor: SharedPreferences.Editor, cookie: String): Boolean {
        val encrypted = encryptCookie(cookie)
        if (encrypted == null || decryptCookie(encrypted) != cookie) return false
        editor.putString(KEY_COOKIE_ENC, encrypted)
        editor.remove(KEY_COOKIE)
        return true
    }

    private fun cookieKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore")
            keyStore.load(null)
            (keyStore.getKey(COOKIE_KEY_ALIAS, null) as? SecretKey) ?: run {
                val generator = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES,
                    "AndroidKeyStore"
                )
                val spec = KeyGenParameterSpec.Builder(
                    COOKIE_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                generator.init(spec)
                generator.generateKey()
            }
        } catch (e: Exception) {
            Log.w("KuroAuth", "Keystore unavailable for cookie storage: ${e.message}")
            null
        }
    }

    private fun encryptCookie(plain: String): String? {
        return try {
            val key = cookieKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv ?: return null
            val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            "v1:" + Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.w("KuroAuth", "Cookie encryption failed: ${e.message}")
            null
        }
    }

    private fun decryptCookie(stored: String): String? {
        return try {
            if (!stored.startsWith("v1:")) return null
            val raw = Base64.decode(stored.removePrefix("v1:"), Base64.NO_WRAP)
            if (raw.size <= GCM_IV_BYTES) return null
            val key = cookieKey() ?: return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key,
                GCMParameterSpec(128, raw.copyOfRange(0, GCM_IV_BYTES))
            )
            String(
                cipher.doFinal(raw.copyOfRange(GCM_IV_BYTES, raw.size)),
                Charsets.UTF_8
            )
        } catch (e: Exception) {
            Log.w("KuroAuth", "Cookie decryption failed: ${e.message}")
            null
        }
    }

    /* Returns true only when the stored cookie/profile are durably gone.
       On false the session is still the active one in memory and on disk:
       callers must not report a successful logout, and the user can retry
       (e.g. after freeing storage) instead of the old account silently
       resurrecting on the next start. */
    @Synchronized
    fun logout(): Boolean {
        /* Invalidate the session generation first: every in-flight operation
           captured under it becomes stale before collectors react to the
           signed-out state and clear account-scoped local data. The bump
           stands even if the clear below fails; discarding work captured
           under the old generation is the safe direction. */
        accountGeneration.incrementAndGet()
        fingerprintCache = null
        /* Check the commit result instead of discarding it: a failed disk
           write leaves the previous cookie/profile in the prefs file even
           though the in-memory map is already cleared, so the account
           would come back on restart. Retry with a fresh editor removing
           every known key, then delete the prefs file itself as a last
           resort (an unlink can succeed where a rewrite cannot, e.g. a
           full disk; this manager is the file's only holder and its map
           is already cleared, so a later write recreates an empty file,
           never the old session). */
        val cleared = (runCatching {
            prefs.edit().clear().commit()
        }.getOrDefault(false) || runCatching {
            prefs.edit().clear()
                .remove(KEY_COOKIE)
                .remove(KEY_COOKIE_ENC)
                .remove(KEY_NAME)
                .remove(KEY_EMAIL)
                .remove(KEY_HANDLE)
                .remove(KEY_AVATAR)
                .remove(KEY_AUTH_USER)
                .remove(KEY_PAGE_ID)
                .remove(KEY_LAST_CHECK)
                .commit()
        }.getOrDefault(false) || runCatching {
            context.deleteSharedPreferences(PREF_NAME)
        }.getOrDefault(false)) && prefs.all.isEmpty()
        if (!cleared) {
            Log.e(
                "KuroAuth",
                "Logout could not clear the stored session; still signed in"
            )
            return false
        }
        _authState.value = null
        try {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            android.webkit.CookieManager.getInstance().flush()
        } catch (e: Exception) {
            Log.e("KuroAuth", "Failed to clear WebView cookies: ${e.message}")
        }
        return true
    }

    companion object {
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        /* Avatar size suffix rewritten to =s240-c in normalizeAvatarUrl. */
        private val AVATAR_SIZE_REGEX = Regex("=s\\d+(-c)?[^&?\"']*")
        /* Long-lived Google identity cookies. Only login may set these. */
        private val IDENTITY_COOKIE_KEYS = setOf(
            "SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID",
            "SID", "__Secure-1PSID", "__Secure-3PSID",
            "HSID", "SSID", "APISID", "LOGIN_INFO"
        )
        /* Exact hosts whose Set-Cookie rotations may merge into the
           stored session (see mergeResponseCookies). */
        private val COOKIE_MERGE_HOSTS = setOf(
            "music.youtube.com",
            "www.youtube.com",
            "m.youtube.com",
            "youtube.com",
            "accounts.google.com"
        )
        private const val MAX_COOKIE_LENGTH = 64 * 1024
        private const val MAX_COOKIE_COUNT = 128
        private const val MAX_ACCOUNT_INFO_BYTES = 4L * 1024L * 1024L
        /* JsonGuard node budget for account-info JSON (run-2 #32):
           half the old structural-token budget (nodes run at roughly
           half the token count), far above real account-menu /
           accounts-list payloads. */
        private const val MAX_ACCOUNT_INFO_JSON_NODES = 50_000
        /* Budgets for legacy runs JSON in stored profile fields
           (parseRawJsonRuns): length, plus a JsonGuard node budget
           at half the old structural-token count. */
        private const val MAX_LEGACY_PROFILE_JSON_LENGTH = 16 * 1024
        private const val MAX_LEGACY_PROFILE_JSON_NODES = 1_000
        private const val MAX_PROFILE_HTML_BYTES = 8L * 1024L * 1024L
        private const val COOKIE_KEY_ALIAS = "kuro_auth_cookie_v1"
        private const val GCM_IV_BYTES = 12
        private const val PREF_NAME = "kuro_auth_prefs"
        private const val KEY_COOKIE = "yt_cookie"
        private const val KEY_COOKIE_ENC = "yt_cookie_enc"
        private const val KEY_NAME = "yt_name"
        private const val KEY_EMAIL = "yt_email"
        private const val KEY_HANDLE = "yt_handle"
        private const val KEY_AVATAR = "yt_avatar"
        private const val KEY_AUTH_USER = "yt_auth_user"
        private const val KEY_PAGE_ID = "yt_page_id"
        private const val KEY_LAST_CHECK = "yt_last_check"

        @Volatile
        private var instance: AuthManager? = null

        fun init(context: Context): AuthManager {
            return instance ?: synchronized(this) {
                instance ?: AuthManager(context.applicationContext).also { instance = it }
            }
        }

        fun getInstance(): AuthManager {
            return instance ?: throw IllegalStateException("AuthManager must be initialized in Application.onCreate")
        }
    }
}
