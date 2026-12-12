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
    private val httpClient = com.ayashii.kuro.data.remote.HttpClientProvider.client
    private val authScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _authState = MutableStateFlow<UserAccount?>(loadStoredAccount())
    val authState: StateFlow<UserAccount?> = _authState.asStateFlow()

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
        val cookie = account?.cookie?.takeIf { it.isNotBlank() } ?: return null
        return fingerprintForCookie(cookie)
    }

    fun currentAccountFingerprint(): String? = accountFingerprint(_authState.value)

    private fun fingerprintForCookie(cookie: String): String {
        val map = parseCookies(cookie)
        val identity = map["SAPISID"]
            ?: map["__Secure-3PAPISID"]
            ?: map["__Secure-1PAPISID"]
            ?: cookie
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun loadStoredAccount(): UserAccount? {
        val rawCookie = readStoredCookie(migratePlaintext = true) ?: return null
        val cookie = sanitizeCookieHeader(rawCookie)
        if (cookie.isBlank()) return null
        var name = prefs.getString(KEY_NAME, "YouTube User") ?: "YouTube User"
        var email = prefs.getString(KEY_EMAIL, "") ?: ""
        var handle = prefs.getString(KEY_HANDLE, "") ?: ""
        val rawAvatar = prefs.getString(KEY_AVATAR, "") ?: ""
        val avatar = normalizeAvatarUrl(rawAvatar)
        val authUser = sanitizeAuthUser(prefs.getString(KEY_AUTH_USER, "0") ?: "0").ifBlank { "0" }
        val pageId = sanitizePageId(prefs.getString(KEY_PAGE_ID, "") ?: "")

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
        u = u.replace(Regex("=s\\d+(-c)?[^&?\"']*"), "=s240-c")
        if (!u.contains("=s") && !u.contains("=w")) {
            u = "$u=s240-c"
        }
        return u
    }

    private fun parseRawJsonRuns(jsonStr: String): String {
        return try {
            val json = JSONObject(jsonStr)
            extractTextFromAny(json)
        } catch (_: Exception) {
            jsonStr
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
        return bytes.joinToString("") { "%02x".format(it) }
    }

    @Synchronized
    fun handleLoginSuccess(
        cookie: String,
        initialName: String = "",
        initialAvatar: String = "",
        initialEmail: String = "",
        authUser: String = "0",
        pageId: String = ""
    ) {
        val cleanCookie = sanitizeCookieHeader(cookie)
        if (cleanCookie.isBlank() || cleanCookie.length > MAX_COOKIE_LENGTH) return
        /* A login is only a login when it carries a SAPISID-family identity
           cookie; anything else must not replace the stored session. */
        val cookieKeys = parseCookies(cleanCookie).keys
        if (cookieKeys.none { it == "SAPISID" || it == "__Secure-3PAPISID" || it == "__Secure-1PAPISID" }) return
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
            sameAccount -> prefs.getString(KEY_NAME, "YouTube User") ?: "YouTube User"
            else -> "YouTube User"
        }
        val savedAvatar = when {
            cleanAvatar.isNotBlank() -> cleanAvatar
            sameAccount -> normalizeAvatarUrl(prefs.getString(KEY_AVATAR, "") ?: "")
            else -> ""
        }
        val savedEmail = when {
            initialEmail.isNotBlank() -> sanitizeProfileText(initialEmail, 320)
            sameAccount -> prefs.getString(KEY_EMAIL, "") ?: ""
            else -> ""
        }
        val savedHandle = if (sameAccount) prefs.getString(KEY_HANDLE, "") ?: "" else ""
        val resolvedAuthUser = sanitizeAuthUser(authUser).ifBlank {
            if (sameAccount) sanitizeAuthUser(prefs.getString(KEY_AUTH_USER, "0") ?: "0").ifBlank { "0" } else "0"
        }
        val resolvedPageId = sanitizePageId(pageId).ifBlank {
            if (sameAccount) sanitizePageId(prefs.getString(KEY_PAGE_ID, "") ?: "") else ""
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
        putCookie(editor, cleanCookie)
        editor
            .putString(KEY_NAME, savedName)
            .putString(KEY_EMAIL, savedEmail)
            .putString(KEY_HANDLE, savedHandle)
            .putString(KEY_AVATAR, savedAvatar)
            .putString(KEY_AUTH_USER, resolvedAuthUser)
            .putString(KEY_PAGE_ID, resolvedPageId)
            .apply {
                if (!sameAccount) remove(KEY_LAST_CHECK)
            }
            .apply()

        /* Bump before publishing the new account so collectors reacting to
           the new state already observe the new generation, and any async
           work captured under the old generation is stale from here on. */
        val generation = accountGeneration.incrementAndGet()
        _authState.value = initialAccount

        authScope.launch {
            fetchAccountInfo(cleanCookie, generation)
        }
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
       stored session is a flat header replayed to youtube.com hosts:
       - The responding host must be one of the exact hosts the app talks
         to authenticated (music/www/m youtube, accounts.google.com), so
         a less-trusted subdomain cannot toss cookies into the session.
       - A Domain attribute must domain-match the responding host and stay
         inside youtube.com/google.com.
       - A Path other than "/" is rejected: merging it would widen a
         narrowly-scoped cookie to every path.
       - Max-Age<=0 / a past Expires deletes the (non-identity) cookie.
       - __Secure-/__Host- prefixed cookies must carry the attributes
         browsers require for those prefixes. */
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
                    "domain" -> domain = aValue.lowercase().removePrefix(".").trimEnd('.')
                    "path" -> path = aValue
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
            if (path != null && path != "/") continue
            val cookieDomain = domain
            if (cookieDomain != null) {
                val domainOk = (cookieDomain == "youtube.com" || cookieDomain.endsWith(".youtube.com") ||
                    cookieDomain == "google.com" || cookieDomain.endsWith(".google.com")) &&
                    (host == cookieDomain || host.endsWith(".$cookieDomain"))
                if (!domainOk) continue
            }
            if (key.startsWith("__Secure-") && !secure) continue
            if (key.startsWith("__Host-") && (!secure || domain != null || path != "/")) continue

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
            putCookie(editor, updatedCookie)
            editor.apply()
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
        val lastCheck = prefs.getLong(KEY_LAST_CHECK, 0L)
        val isStale = (System.currentTimeMillis() - lastCheck) >= 12L * 60L * 60L * 1000L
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
        expectedGeneration: Long? = null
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
        val newPageId = sanitizePageId(pageId).ifBlank { current.pageId }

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
        var foundPageId = ""

        fun inspectRenderer(obj: JSONObject, isHeader: Boolean) {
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

            val tokens = obj.optJSONObject("serviceEndpoint")
                ?.optJSONObject("selectActiveIdentityEndpoint")
                ?.optJSONArray("supportedTokens")
            if (tokens != null) {
                for (i in 0 until tokens.length()) {
                    val tok = tokens.optJSONObject(i) ?: continue
                    val pid = tok.optJSONObject("pageIdToken")?.optString("pageId", "").orEmpty()
                    if (pid.isNotBlank() && foundPageId.isBlank()) {
                        foundPageId = pid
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
                        inspectRenderer(it, isHeader = true)
                    }
                    node.optJSONObject("googleAccountHeaderRenderer")?.let {
                        inspectRenderer(it, isHeader = true)
                    }
                    node.optJSONObject("accountItem")?.let { item ->
                        val isSelected = item.optBoolean("isSelected", false)
                        if (isSelected || (foundName.isBlank() && foundAvatar.isBlank())) {
                            inspectRenderer(item, isHeader = isSelected)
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
                pageId = foundPageId,
                expectedGeneration = expectedGeneration
            )
            return true
        }
        return false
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

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val respString = resp.body.readStringCapped(MAX_ACCOUNT_INFO_BYTES).orEmpty()
                if (resp.isSuccessful && respString.isNotBlank()) {
                    val json = JSONObject(respString)
                    if (extractAccountDetailsFromJson(json, expectedGeneration)) {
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

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val respString = resp.body.readStringCapped(MAX_ACCOUNT_INFO_BYTES).orEmpty()
                if (resp.isSuccessful && respString.isNotBlank()) {
                    val json = JSONObject(respString)
                    if (extractAccountDetailsFromJson(json, expectedGeneration)) {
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

                httpClient.newCall(req).execute().use { resp ->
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

       Failure policy is deliberately biased toward keeping the user
       logged in:
       - Encrypting fails (broken OEM Keystore): fall back to the legacy
         plaintext key, exactly as before this change.
       - A legacy plaintext cookie is migrated only after the encrypted
         copy round-trips back to the identical value, and the plaintext
         key is removed in the same commit; any failure leaves the
         plaintext untouched and the session usable.
       - Decrypting fails while a plaintext copy still exists (interrupted
         migration): the plaintext copy wins and migration is retried.
       - Decrypting fails with no plaintext copy: report "no session"
         without clearing prefs, so a transient Keystore error does not
         destroy the stored login. */
    private fun readStoredCookie(migratePlaintext: Boolean): String? {
        val encrypted = prefs.getString(KEY_COOKIE_ENC, null)
        val plaintext = prefs.getString(KEY_COOKIE, null)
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
            /* Fall through to the plaintext copy below. */
        }
        if (plaintext.isNullOrBlank()) return null
        if (migratePlaintext) {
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
                }
            } else {
                Log.w("KuroAuth", "Cookie encryption unavailable; keeping legacy storage")
            }
        }
        return plaintext
    }

    /* Writes [cookie] encrypted when possible, plaintext otherwise, and
       always removes the other representation so a stale copy can never
       resurrect an old session. */
    private fun putCookie(editor: SharedPreferences.Editor, cookie: String) {
        val encrypted = encryptCookie(cookie)
        if (encrypted != null && decryptCookie(encrypted) == cookie) {
            editor.putString(KEY_COOKIE_ENC, encrypted)
            editor.remove(KEY_COOKIE)
        } else {
            editor.putString(KEY_COOKIE, cookie)
            editor.remove(KEY_COOKIE_ENC)
        }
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

    @Synchronized
    fun logout() {
        /* Invalidate the session generation first: every in-flight operation
           captured under it becomes stale before collectors react to the
           signed-out state and clear account-scoped local data. */
        accountGeneration.incrementAndGet()
        prefs.edit().clear().commit()
        _authState.value = null
        try {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            android.webkit.CookieManager.getInstance().flush()
        } catch (e: Exception) {
            Log.e("KuroAuth", "Failed to clear WebView cookies: ${e.message}")
        }
    }

    companion object {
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
