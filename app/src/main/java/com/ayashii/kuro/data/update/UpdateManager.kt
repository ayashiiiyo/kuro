package com.ayashii.kuro.data.update

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.ayashii.kuro.BuildConfig
import com.ayashii.kuro.R
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.remote.hasStrictHttpsShape
import com.ayashii.kuro.data.remote.readStringCapped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionName: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val apkFileName: String,
    /* Size of the selected APK asset in bytes, when GitHub reports it. */
    val apkSizeBytes: Long? = null
)

enum class UpdateDownloadStatus { Idle, Downloading, Verifying, Ready, Failed }

data class UpdateDownloadState(
    val status: UpdateDownloadStatus = UpdateDownloadStatus.Idle,
    val versionName: String? = null,
    /* 0f..1f, null while the total size is unknown. */
    val progress: Float? = null
)

class UpdateManager private constructor(private val context: Context) {

    private val httpClient = com.ayashii.kuro.data.remote.HttpClientProvider.baseClient

    /* Run-3 #18/#19: the update check must not follow redirects to
       arbitrary cleartext/private hosts and must have a total deadline
       so a slow-drip endpoint cannot hold the call indefinitely.
       Redirects are followed manually in fetchReleaseJson, staying on
       strict-https api.github.com only. */
    private val updateCheckClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /* APK download client, built once on first download instead of a
       fresh derived client per attempt. Same configuration as the
       per-download builder it replaces (manual redirects, 5-minute
       total deadline); OkHttpClient is thread-safe and sharing it
       reuses the connection pool across retries. */
    private val downloadClient: OkHttpClient by lazy {
        httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(5, TimeUnit.MINUTES)
            .build()
    }

    private val downloadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _downloadState = MutableStateFlow(UpdateDownloadState())
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    @Volatile
    private var readyApkFile: File? = null


    companion object {
        private const val TAG = "KuroUpdateManager"
        private const val PREFS_NAME = "kuro_update_prefs"
        private const val KEY_LAST_CHECK_TIME = "last_check_timestamp"
        private const val KEY_CACHED_VERSION = "cached_update_version"
        private const val KEY_CACHED_NOTES = "cached_update_notes"
        private const val KEY_CACHED_URL = "cached_update_url"
        private const val KEY_CACHED_APK_NAME = "cached_update_apk_name"
        private const val KEY_CACHED_APK_SIZE = "cached_update_apk_size"
        private const val KEY_DISMISSED_VERSION = "dismissed_update_version"
        /* A failed fetch retries after this, not on every app open. */
        private const val FAILURE_BACKOFF_MS = 10 * 60 * 1000L
        /* 1h between network fetches: far below the unauthenticated GitHub*/
        /* API rate limit, short enough that a same-day release is offered*/
        /* automatically. The last found update is cached and surfaced*/
        /* between checks. (The old 6h window, with the timestamp written*/
        /* before the fetch and no cache, hid same-day releases and made*/
        /* users update manually.)*/
        private const val MIN_CHECK_INTERVAL_MS = 60 * 60 * 1000L
        private const val NOTIFICATION_CHANNEL_UPDATE = "kuro_app_update_channel"
        private const val NOTIFICATION_ID_UPDATE = 2002
        private const val GITHUB_RELEASES_API_URL = "https://api.github.com/repos/ayashiiiyo/kuro/releases/latest"
        private const val MAX_RELEASE_JSON_BYTES = 2L * 1024L * 1024L
        /* JsonGuard node budget for the release JSON, checked before
           org.json materializes the DOM: the 2MB byte cap alone still
           allows ~650k empty objects (tens of MB of JSONObject/HashMap).
           Half the old { [ , : structural-token budget (nodes run at
           roughly half the token count, and an empty-object flood
           costs 2 of those tokens per node, so the flood bound is
           unchanged); a real latest-release payload is a few hundred
           nodes. */
        private const val MAX_RELEASE_JSON_NODES = 10_000
        /* Asset scan cap: a release ships a handful of APKs. */
        private const val MAX_RELEASE_ASSETS = 64
        /* Private dir (filesDir) holding the verified APK until install. */
        private const val PRIVATE_UPDATE_DIR = "updates"
        /* Kuro APKs are ~5MB; this only stops a swapped/compromised
           download from filling internal storage during the copy. */
        private const val MAX_UPDATE_APK_BYTES = 128L * 1024L * 1024L
        private val VERSION_TAG_REGEX =
            Regex("""\d{1,6}(\.\d{1,6}){0,3}([-+][0-9A-Za-z.-]{1,16})?""")

        @Volatile
        private var instance: UpdateManager? = null

        fun getInstance(context: Context): UpdateManager {
            return instance ?: synchronized(this) {
                instance ?: UpdateManager(context.applicationContext).also { instance = it }
            }
        }
    }

    private fun resolveDevicePrimaryAbi(): String = resolveDeviceSupportedAbis().firstOrNull() ?: "armeabi-v7a"

    private fun resolveDeviceSupportedAbis(): List<String> {
        val abis = try {
            Build.SUPPORTED_ABIS?.map { it.lowercase() }?.filter { it.isNotBlank() }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        if (abis.isNotEmpty()) return abis
        val is64 = try {
            Process.is64Bit()
        } catch (_: Throwable) {
            true
        }
        return listOf(if (is64) "arm64-v8a" else "armeabi-v7a")
    }

    private fun isAbiTaggedApk(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("arm64-v8a") ||
            lower.contains("armeabi-v7a") ||
            lower.contains("x86_64") ||
            lower.contains("x86")
    }

    /**
     * Checks GitHub API for newer releases and automatically selects the smaller
     * ABI-matched APK (arm64-v8a or armeabi-v7a) for the user's phone, with a
     * seamless fallback to the universal -release.apk asset.
     */
    suspend fun checkForUpdate(force: Boolean = false): UpdateInfo? = withContext(Dispatchers.IO) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastCheck = prefs.getLong(KEY_LAST_CHECK_TIME, 0L)
        val now = System.currentTimeMillis()

        if (!force && (now - lastCheck < MIN_CHECK_INTERVAL_MS)) {
            Log.d(TAG, "Update check throttled. Returning cached result.")
            return@withContext cachedUpdate(prefs)?.takeUnless { isDismissed(prefs, it.versionName) }
        }

        try {
            val bodyString = fetchReleaseJson() ?: run {
                recordCheckFailure(prefs, now)
                return@withContext null
            }
            /* Depth+node caps in one JsonGuard scan, then parse (which
               re-checks depth and absorbs StackOverflowError): neither
               a deeply nested nor a node-flooded body may reach the
               org.json DOM. */
            val json = if (JsonGuard.exceeds(
                    bodyString, JsonGuard.MAX_JSON_DEPTH, MAX_RELEASE_JSON_NODES
                )
            ) {
                null
            } else {
                JsonGuard.parseObjectOrNull(bodyString)
            } ?: run {
                recordCheckFailure(prefs, now)
                return@withContext null
            }
            val tagName = json.optString("tag_name", "").trim().removePrefix("v").removePrefix("V").trim()
            val releaseNotes = json.optString("body", "").trim()

            if (!isValidVersionTag(tagName)) {
                recordCheckFailure(prefs, now)
                return@withContext null
            }

            /* Only a successful fetch starts the throttle window. Writing
               the timestamp before the request (as before) meant one
               failed or rate-limited check silently suppressed automatic
               update detection for the next 6 hours. */
            prefs.edit().putLong(KEY_LAST_CHECK_TIME, now).apply()

            val currentVersion = BuildConfig.VERSION_NAME
            if (isNewerVersion(currentVersion, tagName)) {
                val assets = json.optJSONArray("assets") ?: return@withContext null
                val assetCount = minOf(assets.length(), MAX_RELEASE_ASSETS)
                val supportedAbis = resolveDeviceSupportedAbis()
                var downloadUrl: String? = null
                var fileName: String? = null
                var apkSizeBytes: Long? = null

                for (abi in supportedAbis) {
                    for (i in 0 until assetCount) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true) &&
                            !name.contains("debug", ignoreCase = true) &&
                            name.contains(abi, ignoreCase = true)
                        ) {
                            downloadUrl = asset.optString("browser_download_url")
                            fileName = name
                            apkSizeBytes = asset.optLong("size", 0L).takeIf { it > 0L }
                            break
                        }
                    }
                    if (downloadUrl != null) break
                }

                if (downloadUrl == null) {
                    for (i in 0 until assetCount) {
                        val asset = assets.optJSONObject(i) ?: continue
                        val name = asset.optString("name", "")
                        if (name.endsWith(".apk", ignoreCase = true) &&
                            !name.contains("debug", ignoreCase = true) &&
                            !isAbiTaggedApk(name)
                        ) {
                            downloadUrl = asset.optString("browser_download_url")
                            fileName = name
                            apkSizeBytes = asset.optLong("size", 0L).takeIf { it > 0L }
                            break
                        }
                    }
                }

                if (downloadUrl != null && fileName != null &&
                    isTrustedUpdateDownloadUrl(downloadUrl) &&
                    isSafeApkFileName(fileName)
                ) {
                    val update = UpdateInfo(
                        versionName = tagName,
                        releaseNotes = cleanReleaseNotes(releaseNotes),
                        downloadUrl = downloadUrl,
                        apkFileName = fileName,
                        apkSizeBytes = apkSizeBytes
                    )
                    cacheUpdate(prefs, update)
                    /* Automatic checks do not re-prompt a version the
                       user already dismissed; a manual check still
                       offers it, and a newer version prompts again. */
                    return@withContext if (!force && isDismissed(prefs, update.versionName)) null else update
                }
            } else {
                /* Latest release is not newer than the installed build
                   (e.g. the user just updated): drop any stale cache so
                   the old prompt does not resurface between checks. */
                clearCachedUpdate(prefs)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error checking for update: ${e.message}")
            recordCheckFailure(prefs, now)
        } catch (e: StackOverflowError) {
            /* Defense in depth; JsonGuard should reject deep nesting
               before the parser ever recurses. */
            Log.e(TAG, "Error checking for update: ${e.message}")
            recordCheckFailure(prefs, now)
        }
        null
    }

    fun markUpdateDismissed(versionName: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_DISMISSED_VERSION, versionName).apply()
    }

    private fun isDismissed(prefs: android.content.SharedPreferences, versionName: String): Boolean =
        prefs.getString(KEY_DISMISSED_VERSION, null) == versionName

    /* Stamp the throttle so the next automatic retry happens after the
       backoff instead of on every activity start, without locking out
       detection for the full interval like the old pre-fetch write. */
    private fun recordCheckFailure(prefs: android.content.SharedPreferences, now: Long) {
        prefs.edit()
            .putLong(KEY_LAST_CHECK_TIME, now - MIN_CHECK_INTERVAL_MS + FAILURE_BACKOFF_MS)
            .apply()
    }

    private fun cacheUpdate(prefs: android.content.SharedPreferences, update: UpdateInfo) {
        prefs.edit()
            .putString(KEY_CACHED_VERSION, update.versionName)
            .putString(KEY_CACHED_NOTES, update.releaseNotes)
            .putString(KEY_CACHED_URL, update.downloadUrl)
            .putString(KEY_CACHED_APK_NAME, update.apkFileName)
            .putLong(KEY_CACHED_APK_SIZE, update.apkSizeBytes ?: 0L)
            .apply()
    }

    private fun clearCachedUpdate(prefs: android.content.SharedPreferences) {
        prefs.edit()
            .remove(KEY_CACHED_VERSION)
            .remove(KEY_CACHED_NOTES)
            .remove(KEY_CACHED_URL)
            .remove(KEY_CACHED_APK_NAME)
            .remove(KEY_CACHED_APK_SIZE)
            .apply()
    }

    /* The update found by the last successful check, revalidated against
       the installed version and the same trust rules as a fresh result,
       so a stale or tampered cache can never offer a downgrade or an
       untrusted download. */
    private fun cachedUpdate(prefs: android.content.SharedPreferences): UpdateInfo? {
        val version = prefs.getString(KEY_CACHED_VERSION, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val url = prefs.getString(KEY_CACHED_URL, null)?.takeIf { it.isNotBlank() }
            ?: return null
        val apkName = prefs.getString(KEY_CACHED_APK_NAME, null)?.takeIf { it.isNotBlank() }
            ?: return null
        if (!isValidVersionTag(version) ||
            !isNewerVersion(BuildConfig.VERSION_NAME, version) ||
            !isTrustedUpdateDownloadUrl(url) ||
            !isSafeApkFileName(apkName)
        ) {
            clearCachedUpdate(prefs)
            return null
        }
        return UpdateInfo(
            versionName = version,
            releaseNotes = prefs.getString(KEY_CACHED_NOTES, "") ?: "",
            downloadUrl = url,
            apkFileName = apkName,
            apkSizeBytes = prefs.getLong(KEY_CACHED_APK_SIZE, 0L).takeIf { it > 0L }
        )
    }


    /* Fetches the latest-release JSON, manually following at most 3
       redirects that stay on strict-https api.github.com (run-3 #18).
       The derived client carries a 30s total callTimeout (run-3 #19),
       so slow-drip bodies cannot hold the check open. */
    private fun fetchReleaseJson(): String? {
        var url = GITHUB_RELEASES_API_URL
        var hops = 0
        while (true) {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Kuro-Android-App")
                .build()
            updateCheckClient.newCall(request).execute().use { response ->
                if (response.code in 301..308) {
                    val location = response.header("Location") ?: return null
                    if (++hops > 3) return null
                    val next = response.request.url.resolve(location) ?: return null
                    if (!next.hasStrictHttpsShape() || next.host != "api.github.com") {
                        Log.w(TAG, "Refusing update-check redirect to ${next.host}")
                        return null
                    }
                    url = next.toString()
                    return@use
                }
                if (!response.isSuccessful) {
                    Log.w(TAG, "GitHub API returned ${response.code}")
                    return null
                }
                return response.body.readStringCapped(MAX_RELEASE_JSON_BYTES)
            }
        }
    }

    /* Run-3 #20: the release tag is cached in prefs and shown in the
       dialog/notification, so bound its length and charset before it
       is stored or displayed. Real Kuro tags are plain semver. */
    private fun isValidVersionTag(tag: String): Boolean =
        tag.length in 1..32 && tag.matches(VERSION_TAG_REGEX)

    private fun cleanReleaseNotes(raw: String): String {
        /* lineSequence + take(40): a huge release body is no longer
           split into a full line list just to keep the first 40
           surviving lines. Same lines, filters and caps as before. */
        return raw.lineSequence()
            .filterNot { it.contains("Published signed release", ignoreCase = true) }
            .filterNot { it.contains("SHA-256", ignoreCase = true) || it.contains("SHA256SUMS", ignoreCase = true) }
            .take(40)
            .joinToString("\n")
            .take(4000)
            .trim()
    }

    /**
     * Downloads the APK in-app (OkHttp) straight into private storage,
     * reporting progress through [downloadState] so the update dialog
     * can show it, then verifies package/signer/version and opens the
     * system installer directly. DownloadManager is deliberately not
     * used: it forced an external-storage staging copy plus a system
     * "Download complete" notification the user had to tap, and its
     * completion broadcast could arrive while the app was backgrounded,
     * leaving only that notification. The private file is never
     * externally writable, so no swap window exists at any point.
     * If the app is backgrounded when the download finishes, Kuro's own
     * install notification is the fallback instead.
     */
    fun startDownloadAndInstall(updateInfo: UpdateInfo) {
        if (!isTrustedUpdateDownloadUrl(updateInfo.downloadUrl) ||
            !isSafeApkFileName(updateInfo.apkFileName)
        ) {
            Log.e(TAG, "Refusing update with untrusted download URL or file name")
            _downloadState.value = UpdateDownloadState(UpdateDownloadStatus.Failed, updateInfo.versionName)
            return
        }
        if (_downloadState.value.status == UpdateDownloadStatus.Downloading ||
            _downloadState.value.status == UpdateDownloadStatus.Verifying
        ) return
        _downloadState.value = UpdateDownloadState(UpdateDownloadStatus.Downloading, updateInfo.versionName, 0f)
        downloadScope.launch {
            val file = downloadUpdateApk(updateInfo)
            if (file == null) {
                _downloadState.value = UpdateDownloadState(UpdateDownloadStatus.Failed, updateInfo.versionName)
                if (!isAppForeground()) showDownloadFailedNotification()
                return@launch
            }
            readyApkFile = file
            _downloadState.value = UpdateDownloadState(UpdateDownloadStatus.Ready, updateInfo.versionName, 1f)
            if (!hasInstallPermission()) {
                showInstallPermissionNotification()
            } else if (isAppForeground()) {
                installApk(file)
            } else {
                showInstallNotification(updateInfo, file)
            }
        }
    }

    /* Re-opens the installer for an already downloaded+verified APK,
       e.g. after the user grants install permission or dismisses the
       system prompt. createInstallIntent re-verifies before building. */
    fun installReadyUpdate() {
        val file = readyApkFile ?: return
        if (!hasInstallPermission()) {
            showInstallPermissionNotification()
            return
        }
        installApk(file)
    }

    private fun downloadUpdateApk(updateInfo: UpdateInfo): File? {
        val dir = File(context.filesDir, PRIVATE_UPDATE_DIR)
        val staged = File(dir, updateInfo.apkFileName + ".part")
        val target = File(dir, updateInfo.apkFileName)
        try {
            if (!dir.exists() && !dir.mkdirs()) return null
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            val client = downloadClient
            var url = updateInfo.downloadUrl
            var hops = 0
            while (true) {
                val request = Request.Builder().url(url)
                    .header("User-Agent", "Kuro-Android-App")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code in 301..308 && response.header("Location") != null) {
                        if (++hops > 5) return null
                        val next = response.request.url.resolve(response.header("Location")!!)
                            ?: return null
                        if (!isTrustedUpdateRedirectUrl(next.toString())) {
                            Log.e(TAG, "Refusing update redirect to untrusted host: ${next.host}")
                            return null
                        }
                        url = next.toString()
                        return@use
                    }
                    if (!response.isSuccessful) {
                        Log.w(TAG, "Update download HTTP ${response.code}")
                        return null
                    }
                    val body = response.body ?: return null
                    val total = body.contentLength()
                    if (total > MAX_UPDATE_APK_BYTES) return null
                    var copied = 0L
                    var lastPercent = -1
                    body.byteStream().use { input ->
                        staged.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                copied += read
                                if (copied > MAX_UPDATE_APK_BYTES) {
                                    throw java.io.IOException("Update APK exceeds size cap")
                                }
                                output.write(buffer, 0, read)
                                if (total > 0) {
                                    val percent = (copied * 100 / total).toInt()
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        _downloadState.value = UpdateDownloadState(
                                            UpdateDownloadStatus.Downloading,
                                            updateInfo.versionName,
                                            copied.toFloat() / total.toFloat()
                                        )
                                    }
                                }
                            }
                        }
                    }
                    if (copied <= 0L) return null
                    _downloadState.value = UpdateDownloadState(
                        UpdateDownloadStatus.Verifying, updateInfo.versionName, 1f
                    )
                    if (!staged.renameTo(target)) return null
                    if (!isVerifiedUpdateApk(target)) {
                        Log.e(TAG, "Downloaded APK failed package/signer verification; discarding")
                        runCatching { target.delete() }
                        return null
                    }
                    return target
                }
                /* Only reached after a redirect hop. */
            }
        } catch (e: Exception) {
            Log.e(TAG, "Update download failed: ${e.message}")
            runCatching { staged.delete() }
        }
        return null
    }

    /* GitHub release downloads redirect github.com -> a signed asset
       host. Every hop must stay https on 443 with no userinfo and land
       on one of GitHub's own asset hosts; the APK is additionally
       package/signer/version verified before install regardless. */
    private fun isTrustedUpdateRedirectUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.hasStrictHttpsShape() &&
            parsed.host in setOf(
                "github.com",
                "objects.githubusercontent.com",
                "release-assets.githubusercontent.com"
            )
    }

    /* The download URL comes from the GitHub API response; only the
       project's own release assets over https may be downloaded.
       Run-3 #21: parse canonically with OkHttp so dot-segments cannot
       escape the owner/repo prefix, and require the strict https
       shape (443, no userinfo) plus the exact canonical path-segment
       prefix. Encoded dots are rejected outright. */
    private fun isTrustedUpdateDownloadUrl(url: String): Boolean {
        if (url.contains("%2e", ignoreCase = true)) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (!parsed.hasStrictHttpsShape() || parsed.host != "github.com") return false
        val segments = parsed.encodedPathSegments
        return segments.size > 4 &&
            segments[0] == "ayashiiiyo" &&
            segments[1] == "kuro" &&
            segments[2] == "releases" &&
            segments[3] == "download" &&
            segments[4].isNotEmpty()
    }

    /* Asset names become a file name in the downloads directory; reject
       anything that could traverse out of it. */
    private fun isSafeApkFileName(name: String): Boolean =
        name.length in 5..128 &&
            name.endsWith(".apk", ignoreCase = true) &&
            name.none { it == '/' || it == '\\' || it < ' ' } &&
            !name.contains("..")

    private fun isInPrivateUpdateDir(file: File): Boolean = try {
        val dir = File(context.filesDir, PRIVATE_UPDATE_DIR).canonicalPath
        file.canonicalPath.startsWith(dir + File.separator)
    } catch (_: Exception) {
        false
    }

    /* A downloaded APK is only offered for install when it is this app,
       signed with exactly the installed app's certificate(s), and not a
       downgrade. This runs after download, again on the private-storage
       copy, and again in createInstallIntent before any install intent
       (direct or notification PendingIntent) is built, so a swapped or
       compromised release asset cannot ride the update flow into the
       installer. Note debug builds (applicationId suffix + debug
       signer) will reject release APKs, which is the intended
       behavior. */
    private fun isVerifiedUpdateApk(file: File): Boolean {
        return try {
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                android.content.pm.PackageManager.GET_SIGNATURES
            }
            val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
            if (archive.packageName != context.packageName) return false
            val installed = pm.getPackageInfo(context.packageName, flags)
            val archiveSigners = signerDigests(archive)
            val installedSigners = signerDigests(installed)
            if (archiveSigners.isEmpty() || archiveSigners != installedSigners) return false
            versionCodeOf(archive) >= versionCodeOf(installed)
        } catch (e: Exception) {
            Log.e(TAG, "APK verification failed: ${e.message}")
            false
        }
    }

    private fun signerDigests(info: android.content.pm.PackageInfo): Set<String> {
        val signatures: Array<android.content.pm.Signature>? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.signingInfo?.apkContentsSigners
            } else {
                @Suppress("DEPRECATION")
                info.signatures
            }
        return signatures.orEmpty().map { signature ->
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun versionCodeOf(info: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    private fun ensureChannel(): NotificationManager? {
        val notificationManager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_UPDATE,
                context.getString(R.string.update_channel_name),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = context.getString(R.string.update_channel_desc)
                enableVibration(true)
            }
            notificationManager.createNotificationChannel(channel)
        }
        return notificationManager
    }

    private fun showInstallNotification(updateInfo: UpdateInfo, file: File) {
        val notificationManager = ensureChannel() ?: return
        /* createInstallIntent re-verifies the private APK; the file
           then sits in app-private storage, so it cannot be swapped
           between this check and the notification tap. */
        val installIntent = createInstallIntent(file) ?: run {
            showDownloadFailedNotification()
            return
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_UPDATE,
            installIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_UPDATE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_ready_title))
            .setContentText(context.getString(R.string.update_ready_text, updateInfo.versionName))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.update_ready_bigtext, updateInfo.versionName))
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_notification, context.getString(R.string.update_install_now), pendingIntent)
            .build()

        notificationManager.notify(NOTIFICATION_ID_UPDATE, notification)
    }

    /** Android 8+ requires per-app permission before the package installer can be launched. */
    private fun showInstallPermissionNotification() {
        val notificationManager = ensureChannel() ?: return
        /* No install PendingIntent is built here: without the install
           permission it could not run, and the verified APK waits in
           private storage (see downloadUpdateApk). */
        val settingsIntent = Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val settingsPendingIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID_UPDATE + 1,
            settingsIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_UPDATE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_permission_title))
            .setContentText(context.getString(R.string.update_permission_text))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.update_permission_text))
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setAutoCancel(true)
            .setContentIntent(settingsPendingIntent)
            .addAction(
                R.drawable.ic_notification,
                context.getString(R.string.update_permission_title),
                settingsPendingIntent
            )
            .build()

        notificationManager.notify(NOTIFICATION_ID_UPDATE, notification)
    }

    private fun showDownloadFailedNotification() {
        val notificationManager = ensureChannel() ?: return
        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_UPDATE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_available))
            .setContentText(context.getString(R.string.update_download_failed))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(NOTIFICATION_ID_UPDATE, notification)
    }

    /* The only place an install intent is built. Re-verifies package,
       signer, and versionCode immediately beforehand and refuses any
       file outside the private update dir, so no caller can hand the
       installer an unverified or externally writable APK. */
    private fun createInstallIntent(file: File): Intent? {
        if (!file.exists() || !isInPrivateUpdateDir(file) || !isVerifiedUpdateApk(file)) {
            Log.e(TAG, "Refusing install intent for unverified or non-private APK")
            return null
        }
        val uri = try {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        } catch (e: Exception) {
            Log.e(TAG, "No FileProvider path for staged APK: ${e.message}")
            return null
        }
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    private fun installApk(file: File) {
        val intent = createInstallIntent(file) ?: return
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Direct install prompt unavailable: ${e.message}")
        }
    }

    private fun hasInstallPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                context.packageManager.canRequestPackageInstalls()
            } catch (_: Exception) {
                false
            }
        } else {
            true
        }
    }

    private fun isAppForeground(): Boolean {
        return try {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return false
            val pid = Process.myPid()
            activityManager.runningAppProcesses?.any {
                it.pid == pid && it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
            } == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Compares semantic versioning (e.g. "3.4.5" vs "3.5.0").
     */
    private fun isNewerVersion(current: String, latest: String): Boolean {
        val cleanCurr = current.trim().removePrefix("v").removePrefix("V")
        val cleanLatest = latest.trim().removePrefix("v").removePrefix("V")
        val currCore = cleanCurr.substringBefore("-").substringBefore("+")
        val latestCore = cleanLatest.substringBefore("-").substringBefore("+")
        val currParts = currCore.split(".").mapNotNull { it.toIntOrNull() }
        val latestParts = latestCore.split(".").mapNotNull { it.toIntOrNull() }

        val maxLen = maxOf(currParts.size, latestParts.size)
        for (i in 0 until maxLen) {
            val currVal = currParts.getOrElse(i) { 0 }
            val latestVal = latestParts.getOrElse(i) { 0 }
            if (latestVal > currVal) return true
            if (latestVal < currVal) return false
        }
        val currIsPre = cleanCurr.contains("-")
        val latestIsPre = cleanLatest.contains("-")
        return currIsPre && !latestIsPre
    }
}
