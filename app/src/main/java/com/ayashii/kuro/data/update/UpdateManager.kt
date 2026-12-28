package com.ayashii.kuro.data.update

import android.app.Activity
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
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
    val progress: Float? = null,
    /* A previously verified APK that is still installable, kept
       separate from [versionName] so a failed/cancelled download of a
       newer release never hides or replaces the Ready one. */
    val readyVersionName: String? = null
)

/* A failed check (offline, rate-limited, broken release/asset) is not
   "already up to date": the UI must be able to say so honestly. */
sealed class UpdateCheckResult {
    data class Available(val update: UpdateInfo) : UpdateCheckResult()
    object UpToDate : UpdateCheckResult()
    object Failed : UpdateCheckResult()
}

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

    @Volatile
    private var readyVersionName: String? = null

    /* Single-flight download + check. [downloadGeneration] invalidates
       a download the user postponed with Later, so a late completion
       can never surface the installer prompt anyway. */
    private val stateLock = Any()
    private val checkMutex = Mutex()
    private var downloadJob: Job? = null
    private var downloadGeneration = 0L

    @Volatile
    private var activeDownloadCall: Call? = null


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
        private const val KEY_LAST_CHECK_FAILED = "last_check_failed"
        private const val KEY_READY_VERSION = "ready_update_version"
        private const val KEY_READY_APK_NAME = "ready_update_apk_name"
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
            Build.SUPPORTED_ABIS?.map { it.lowercase(java.util.Locale.ROOT) }?.filter { it.isNotBlank() }.orEmpty()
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

    /* Token match, not substring: an x86 device must not select an
       x86_64 asset just because "x86" is a prefix of it. */
    private fun apkMatchesAbi(name: String, abi: String): Boolean {
        val lower = name.lowercase(java.util.Locale.ROOT)
        var from = 0
        while (true) {
            val idx = lower.indexOf(abi, from)
            if (idx < 0) return false
            val beforeOk = idx == 0 ||
                !(lower[idx - 1].isLetterOrDigit() || lower[idx - 1] == '_')
            val end = idx + abi.length
            val afterOk = end >= lower.length ||
                !(lower[end].isLetterOrDigit() || lower[end] == '_')
            if (beforeOk && afterOk) return true
            from = idx + 1
        }
    }

    private fun isAbiTaggedApk(name: String): Boolean {
        val lower = name.lowercase(java.util.Locale.ROOT)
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
    suspend fun checkForUpdate(force: Boolean = false): UpdateCheckResult =
        /* Serialized: two overlapping checks must not race the cache,
           throttle stamp, or each other's result. */
        checkMutex.withLock { checkForUpdateLocked(force) }

    private suspend fun checkForUpdateLocked(force: Boolean): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastCheck = runCatching { prefs.getLong(KEY_LAST_CHECK_TIME, 0L) }
                .getOrDefault(0L)
            val now = System.currentTimeMillis()

            /* Age must be in [0, interval): a future timestamp (clock
               moved forward, then corrected) must not throttle
               automatic checks forever. */
            if (!force && now - lastCheck in 0 until MIN_CHECK_INTERVAL_MS) {
                Log.d(TAG, "Update check throttled. Returning cached result.")
                val cached = cachedUpdate(prefs)
                return@withContext when {
                    cached != null && !isDismissed(prefs, cached.versionName) ->
                        UpdateCheckResult.Available(cached)
                    cached != null -> UpdateCheckResult.UpToDate
                    runCatching { prefs.getBoolean(KEY_LAST_CHECK_FAILED, false) }
                        .getOrDefault(false) -> UpdateCheckResult.Failed
                    else -> UpdateCheckResult.UpToDate
                }
            }

            try {
                val bodyString = fetchReleaseJson() ?: run {
                    recordCheckFailure(prefs, now)
                    return@withContext failedOrCached(prefs, force)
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
                    return@withContext failedOrCached(prefs, force)
                }
                val tagName = json.optString("tag_name", "").trim().removePrefix("v").removePrefix("V").trim()
                val releaseNotes = json.optString("body", "").trim()

                if (!isValidVersionTag(tagName)) {
                    recordCheckFailure(prefs, now)
                    return@withContext failedOrCached(prefs, force)
                }

                val currentVersion = BuildConfig.VERSION_NAME
                if (!isNewerVersion(currentVersion, tagName)) {
                    /* Latest release is not newer than the installed build
                       (e.g. the user just updated): drop any stale cache so
                       the old prompt does not resurface between checks.
                       Only a conclusive answer starts the throttle window. */
                    clearCachedUpdate(prefs)
                    recordCheckSuccess(prefs, now)
                    return@withContext UpdateCheckResult.UpToDate
                }

                val assets = json.optJSONArray("assets")
                val assetCount = minOf(assets?.length() ?: 0, MAX_RELEASE_ASSETS)
                val supportedAbis = resolveDeviceSupportedAbis()
                var downloadUrl: String? = null
                var fileName: String? = null
                var apkSizeBytes: Long? = null

                if (assets != null) {
                    for (abi in supportedAbis) {
                        for (i in 0 until assetCount) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name", "")
                            if (name.endsWith(".apk", ignoreCase = true) &&
                                !name.contains("debug", ignoreCase = true) &&
                                apkMatchesAbi(name, abi)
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
                }

                val assetUrl = downloadUrl
                val assetName = fileName
                if (assetUrl == null || assetName == null ||
                    !isTrustedUpdateDownloadUrl(assetUrl, tagName, assetName) ||
                    !isSafeApkFileName(assetName)
                ) {
                    /* A newer release without a usable asset is a failed
                       check, not "up to date", and must not start the
                       full throttle window: the asset may be uploaded or
                       fixed minutes later. Only the short failure backoff
                       applies. A cached update for an older version is
                       stale next to this release and is dropped; a cached
                       asset for this same release was already validated
                       and may still be offered. */
                    Log.w(TAG, "Release $tagName has no usable APK asset")
                    recordCheckFailure(prefs, now)
                    val cached = cachedUpdate(prefs)
                    if (cached != null && cached.versionName != tagName) {
                        clearCachedUpdate(prefs)
                        return@withContext UpdateCheckResult.Failed
                    }
                    return@withContext failedOrCached(prefs, force)
                }

                val update = UpdateInfo(
                    versionName = tagName,
                    releaseNotes = cleanReleaseNotes(releaseNotes),
                    downloadUrl = assetUrl,
                    apkFileName = assetName,
                    apkSizeBytes = apkSizeBytes
                )
                cacheUpdate(prefs, update)
                /* The throttle timestamp is written only now, after the
                   release and its asset have both validated. Writing it
                   earlier meant one asset-less release silently hid the
                   fixed release for the next hour. */
                recordCheckSuccess(prefs, now)
                /* Automatic checks do not re-prompt a version the user
                   already dismissed; a manual check still offers it, and
                   a newer version prompts again. */
                if (!force && isDismissed(prefs, update.versionName)) {
                    UpdateCheckResult.UpToDate
                } else {
                    UpdateCheckResult.Available(update)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error checking for update: ${e.message}")
                recordCheckFailure(prefs, now)
                failedOrCached(prefs, force)
            } catch (e: StackOverflowError) {
                /* Defense in depth; JsonGuard should reject deep nesting
                   before the parser ever recurses. */
                Log.e(TAG, "Error checking for update: ${e.message}")
                recordCheckFailure(prefs, now)
                failedOrCached(prefs, force)
            }
        }

    /* A fetch/parse failure still offers a previously validated cached
       update when one exists; otherwise it is reported as Failed, never
       disguised as UpToDate. */
    private fun failedOrCached(
        prefs: android.content.SharedPreferences,
        force: Boolean
    ): UpdateCheckResult {
        val cached = cachedUpdate(prefs) ?: return UpdateCheckResult.Failed
        return if (!force && isDismissed(prefs, cached.versionName)) {
            UpdateCheckResult.UpToDate
        } else {
            UpdateCheckResult.Available(cached)
        }
    }

    /* Whether an UpdateInfo (fresh, cached, or restored from saved
       dialog state) may still be offered: newer than the installed
       build, with a download URL bound to that exact release/asset. */
    fun isOfferableUpdate(update: UpdateInfo): Boolean =
        isValidVersionTag(update.versionName) &&
            isNewerVersion(BuildConfig.VERSION_NAME, update.versionName) &&
            isSafeApkFileName(update.apkFileName) &&
            isTrustedUpdateDownloadUrl(update.downloadUrl, update.versionName, update.apkFileName)

    fun markUpdateDismissed(versionName: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_DISMISSED_VERSION, versionName).apply()
    }

    private fun isDismissed(prefs: android.content.SharedPreferences, versionName: String): Boolean =
        runCatching { prefs.getString(KEY_DISMISSED_VERSION, null) }.getOrNull() == versionName

    /* Stamp the throttle so the next automatic retry happens after the
       backoff instead of on every activity start, without locking out
       detection for the full interval like the old pre-fetch write. */
    private fun recordCheckFailure(prefs: android.content.SharedPreferences, now: Long) {
        prefs.edit()
            .putLong(KEY_LAST_CHECK_TIME, now - MIN_CHECK_INTERVAL_MS + FAILURE_BACKOFF_MS)
            .putBoolean(KEY_LAST_CHECK_FAILED, true)
            .apply()
    }

    private fun recordCheckSuccess(prefs: android.content.SharedPreferences, now: Long) {
        prefs.edit()
            .putLong(KEY_LAST_CHECK_TIME, now)
            .putBoolean(KEY_LAST_CHECK_FAILED, false)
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
        /* Wrong-type prefs values (old version, OEM restore) fail
           closed to "no cache" instead of crashing every check. */
        return try {
            val version = prefs.getString(KEY_CACHED_VERSION, null)?.takeIf { it.isNotBlank() }
                ?: return null
            val url = prefs.getString(KEY_CACHED_URL, null)?.takeIf { it.isNotBlank() }
                ?: return null
            val apkName = prefs.getString(KEY_CACHED_APK_NAME, null)?.takeIf { it.isNotBlank() }
                ?: return null
            if (!isValidVersionTag(version) ||
                !isNewerVersion(BuildConfig.VERSION_NAME, version) ||
                !isTrustedUpdateDownloadUrl(url, version, apkName) ||
                !isSafeApkFileName(apkName)
            ) {
                clearCachedUpdate(prefs)
                return null
            }
            UpdateInfo(
                versionName = version,
                releaseNotes = prefs.getString(KEY_CACHED_NOTES, "") ?: "",
                downloadUrl = url,
                apkFileName = apkName,
                apkSizeBytes = prefs.getLong(KEY_CACHED_APK_SIZE, 0L).takeIf { it > 0L }
            )
        } catch (_: Exception) {
            clearCachedUpdate(prefs)
            null
        }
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
        if (!isOfferableUpdate(updateInfo)) {
            Log.e(TAG, "Refusing update that is not newer or not bound to its release asset")
            emitState(UpdateDownloadStatus.Failed, updateInfo.versionName)
            return
        }
        val generation: Long
        synchronized(stateLock) {
            /* Single-flight: a second start (double tap, restored
               dialog, Settings + main dialog) never launches a rival
               download that could delete the first one's files. */
            if (downloadJob?.isActive == true) return
            generation = ++downloadGeneration
            emitState(UpdateDownloadStatus.Downloading, updateInfo.versionName, 0f)
            downloadJob = downloadScope.launch {
                try {
                    val file = downloadUpdateApk(updateInfo, generation)
                    /* Claim completion under the lock: a Later tapped
                       after this point has already been overtaken by a
                       finished download, and one tapped before it
                       suppresses the state change and prompt below. */
                    val claimed = synchronized(stateLock) {
                        if (downloadGeneration != generation) {
                            false
                        } else {
                            if (file == null) {
                                emitState(UpdateDownloadStatus.Failed, updateInfo.versionName)
                            } else {
                                emitState(UpdateDownloadStatus.Ready, updateInfo.versionName, 1f)
                            }
                            true
                        }
                    }
                    if (!claimed) return@launch
                    if (file == null) {
                        if (!isAppForeground() && isCurrentDownload(generation)) {
                            /* Restore the Ready prompt instead of burying
                               it under a failure notification. */
                            val ready = readyApkFile
                            val readyVersion = readyVersionName
                            if (ready != null && readyVersion != null) {
                                showInstallNotification(readyVersion, ready)
                            } else {
                                showDownloadFailedNotification()
                            }
                        }
                        return@launch
                    }
                    if (!isCurrentDownload(generation)) return@launch
                    if (!hasInstallPermission()) {
                        showInstallPermissionNotification()
                    } else if (isAppForeground()) {
                        installApk(file, updateInfo.versionName)
                    } else {
                        showInstallNotification(updateInfo.versionName, file)
                    }
                } catch (e: CancellationException) {
                    /* Later: no failure state, no notification, no
                       installer prompt. A previous Ready APK (if any)
                       becomes the visible state again. */
                    revertToReadyOrIdle()
                } finally {
                    synchronized(stateLock) {
                        if (downloadGeneration == generation) downloadJob = null
                    }
                }
            }
        }
    }

    private fun isCurrentDownload(generation: Long): Boolean =
        synchronized(stateLock) { downloadGeneration == generation }

    private fun emitState(
        status: UpdateDownloadStatus,
        versionName: String?,
        progress: Float? = null
    ) {
        _downloadState.value = UpdateDownloadState(
            status = status,
            versionName = versionName,
            progress = progress,
            readyVersionName = readyVersionName
        )
    }

    /* Progress/verify emits from the download itself: dropped if the
       user already postponed this generation, so they cannot overwrite
       the state Later restored. */
    private fun emitDownloadState(
        generation: Long,
        status: UpdateDownloadStatus,
        versionName: String?,
        progress: Float? = null
    ) {
        synchronized(stateLock) {
            if (downloadGeneration == generation) emitState(status, versionName, progress)
        }
    }

    private fun revertToReadyOrIdle() {
        val readyVersion = readyVersionName
        if (readyVersion != null && readyApkFile != null) {
            emitState(UpdateDownloadStatus.Ready, readyVersion, 1f)
        } else {
            emitState(UpdateDownloadStatus.Idle, null)
        }
    }

    /* "Later" (button, back, or outside tap) postpones the update for
       real: the in-flight download is cancelled, its staged file is
       discarded by the download itself, and any install/permission
       prompt notification is withdrawn. A previously verified Ready
       APK is kept for a later manual install. */
    fun cancelDownloadAndPrompt() {
        val job: Job?
        synchronized(stateLock) {
            downloadGeneration++
            job = downloadJob
            downloadJob = null
        }
        activeDownloadCall?.cancel()
        job?.cancel()
        runCatching {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.cancel(NOTIFICATION_ID_UPDATE)
        }
        val status = _downloadState.value.status
        if (status == UpdateDownloadStatus.Downloading ||
            status == UpdateDownloadStatus.Verifying
        ) {
            revertToReadyOrIdle()
        }
    }

    /* Re-opens the installer for an already downloaded+verified APK,
       e.g. after the user grants install permission or dismisses the
       system prompt. createInstallIntent re-verifies before building. */
    fun installReadyUpdate() {
        val ready = restoreReadyUpdate() ?: return
        if (!hasInstallPermission()) {
            showInstallPermissionNotification()
            return
        }
        installApk(ready.first, ready.second)
    }

    /* Notification tap entry (via UpdateInstallActivity): the APK is
       re-verified against the advertised version immediately before
       the installer intent is built, never trusted from when the
       notification was posted. Without install permission the tap
       goes to the permission settings; tapping the notification again
       after granting installs. */
    fun handleInstallNotificationTap() {
        val ready = restoreReadyUpdate() ?: return
        if (!hasInstallPermission()) {
            try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
                Log.w(TAG, "Install-permission settings unavailable: ${e.message}")
                showInstallPermissionNotification()
            }
            return
        }
        installApk(ready.first, ready.second)
    }

    /* Restores the Ready APK across process death from prefs, but only
       after re-verifying it; a stale (already installed / sidegrade),
       swapped, or mismatched file is discarded instead of offered. */
    private fun restoreReadyUpdate(): Pair<File, String>? {
        val memoryFile = readyApkFile
        val memoryVersion = readyVersionName
        if (memoryFile != null && memoryVersion != null) {
            if (isVerifiedUpdateApk(memoryFile, memoryVersion)) {
                return memoryFile to memoryVersion
            }
            clearReadyUpdate(deleteFile = true, expectedVersion = memoryVersion)
            revertToReadyOrIdle()
            return null
        }
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val version = runCatching { prefs.getString(KEY_READY_VERSION, null) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val apkName = runCatching { prefs.getString(KEY_READY_APK_NAME, null) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (!isValidVersionTag(version) || !isSafeApkFileName(apkName)) {
            clearReadyUpdate(deleteFile = false)
            return null
        }
        val file = File(File(context.filesDir, PRIVATE_UPDATE_DIR), apkName)
        if (!file.exists() || !isInPrivateUpdateDir(file) ||
            !isVerifiedUpdateApk(file, version)
        ) {
            /* Only clear if a concurrent promotion has not already
               installed a newer Ready APK in the meantime. */
            val superseded = synchronized(stateLock) {
                readyVersionName != null && readyVersionName != version
            }
            if (!superseded) {
                clearReadyUpdate(deleteFile = false)
                if (isInPrivateUpdateDir(file)) runCatching { file.delete() }
            }
            return null
        }
        synchronized(stateLock) {
            readyApkFile = file
            readyVersionName = version
        }
        if (_downloadState.value.status == UpdateDownloadStatus.Idle) {
            emitState(UpdateDownloadStatus.Ready, version, 1f)
        }
        return file to version
    }

    /* Lets the dialog surface a Ready APK restored after process death
       without doing archive verification on the main thread. */
    fun refreshReadyState() {
        synchronized(stateLock) {
            if (readyApkFile != null || downloadJob?.isActive == true) return
        }
        downloadScope.launch { restoreReadyUpdate() }
    }

    private fun clearReadyUpdate(deleteFile: Boolean, expectedVersion: String? = null) {
        val file: File?
        synchronized(stateLock) {
            /* A newer Ready APK promoted since the caller checked must
               never be cleared or deleted by the stale caller. */
            if (expectedVersion != null && readyVersionName != expectedVersion) return
            file = readyApkFile
            readyApkFile = null
            readyVersionName = null
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_READY_VERSION)
            .remove(KEY_READY_APK_NAME)
            .apply()
        if (deleteFile && file != null && isInPrivateUpdateDir(file)) {
            runCatching { file.delete() }
        }
    }

    private suspend fun downloadUpdateApk(updateInfo: UpdateInfo, generation: Long): File? {
        val dir = File(context.filesDir, PRIVATE_UPDATE_DIR)
        /* Unique staging per attempt: this download only ever deletes
           its own staged file, never a Ready APK or another attempt's
           file. The Ready APK is replaced only after its replacement
           has been fully downloaded and verified. */
        val staged = File(
            dir,
            ".${updateInfo.apkFileName}.$generation.${System.nanoTime()}.part"
        )
        val target = File(dir, updateInfo.apkFileName)
        var promoted = false
        try {
            if (!dir.exists() && !dir.mkdirs()) return null
            /* Orphaned staging from a killed process; single-flight
               means no live download owns a .part file right now.
               Verified .apk files are deliberately untouched. */
            dir.listFiles()?.forEach { entry ->
                if (entry.name.endsWith(".part") && entry != staged) {
                    runCatching { entry.delete() }
                }
            }
            val client = downloadClient
            var url = updateInfo.downloadUrl
            var hops = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val request = Request.Builder().url(url)
                    .header("User-Agent", "Kuro-Android-App")
                    .build()
                val call = client.newCall(request)
                activeDownloadCall = call
                try {
                    call.execute().use { response ->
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
                                    if (!isCurrentDownload(generation)) {
                                        throw CancellationException("Update postponed")
                                    }
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    copied += read
                                    if (copied > MAX_UPDATE_APK_BYTES) {
                                        throw java.io.IOException("Update APK exceeds size cap")
                                    }
                                    output.write(buffer, 0, read)
                                    if (total > 0 && isCurrentDownload(generation)) {
                                        val percent = (copied * 100 / total).toInt()
                                        if (percent != lastPercent) {
                                            lastPercent = percent
                                            emitDownloadState(
                                                generation,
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
                        /* The asset size GitHub advertised for this exact
                           release asset must match what arrived. */
                        val expectedSize = updateInfo.apkSizeBytes
                        if (expectedSize != null && expectedSize > 0L && copied != expectedSize) {
                            Log.e(TAG, "Update APK size mismatch: $copied != $expectedSize")
                            return null
                        }
                        if (!isCurrentDownload(generation)) {
                            throw CancellationException("Update postponed")
                        }
                        emitDownloadState(
                            generation, UpdateDownloadStatus.Verifying, updateInfo.versionName, 1f
                        )
                        /* Verify the staged file before it may replace
                           anything: package, signer, advertised
                           versionName, and a strictly higher versionCode
                           than installed (no reinstall/sidegrade). */
                        if (!isVerifiedUpdateApk(staged, updateInfo.versionName)) {
                            Log.e(TAG, "Downloaded APK failed verification; discarding")
                            return null
                        }
                        if (!isCurrentDownload(generation)) {
                            throw CancellationException("Update postponed")
                        }
                        if (!staged.renameTo(target)) return null
                        promoted = true
                        synchronized(stateLock) {
                            readyApkFile = target
                            readyVersionName = updateInfo.versionName
                        }
                        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                            .putString(KEY_READY_VERSION, updateInfo.versionName)
                            .putString(KEY_READY_APK_NAME, updateInfo.apkFileName)
                            .commit()
                        /* Only now that the replacement is verified and
                           in place may older APKs leave the directory. */
                        dir.listFiles()?.forEach { entry ->
                            if (entry != target && entry.name.endsWith(".apk", ignoreCase = true)) {
                                runCatching { entry.delete() }
                            }
                        }
                        return target
                    }
                } finally {
                    if (activeDownloadCall === call) activeDownloadCall = null
                }
                /* Only reached after a redirect hop. */
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isCurrentDownload(generation)) {
                throw CancellationException("Update postponed")
            }
            Log.e(TAG, "Update download failed: ${e.message}")
        } finally {
            if (!promoted) runCatching { staged.delete() }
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
    private fun isTrustedUpdateDownloadUrl(
        url: String,
        versionName: String,
        apkFileName: String
    ): Boolean {
        if (url.contains("%2e", ignoreCase = true)) return false
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (!parsed.hasStrictHttpsShape() || parsed.host != "github.com") return false
        val segments = parsed.encodedPathSegments
        if (segments.size != 6 ||
            segments[0] != "ayashiiiyo" ||
            segments[1] != "kuro" ||
            segments[2] != "releases" ||
            segments[3] != "download"
        ) return false
        /* Bind the URL to the advertised release and asset, not just
           to a repo-shaped path: the tag segment must be this version
           (with or without the v prefix) and the file segment this
           exact asset name. */
        val tagSegment = parsed.pathSegments.getOrNull(4) ?: return false
        val fileSegment = parsed.pathSegments.getOrNull(5) ?: return false
        val normalizedVersion = normalizeVersionName(versionName)
        return (tagSegment == normalizedVersion ||
            tagSegment == "v$normalizedVersion" ||
            tagSegment == "V$normalizedVersion") &&
            fileSegment == apkFileName
    }

    private fun normalizeVersionName(version: String): String =
        version.trim().removePrefix("v").removePrefix("V").trim()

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
       signed with exactly the installed app's certificate(s), carries
       exactly the advertised versionName, and has a strictly higher
       versionCode than the installed build. This runs on the staged
       download before it may replace a Ready APK, again when a Ready
       APK is restored, and again in createInstallIntent immediately
       before any installer intent is built (including the tap path
       from the install notification, which routes through
       UpdateInstallActivity instead of carrying a ready-made install
       PendingIntent). Note debug builds (applicationId suffix + debug
       signer) will reject release APKs, which is the intended
       behavior. */
    private fun isVerifiedUpdateApk(file: File, expectedVersionName: String): Boolean {
        return try {
            val expected = normalizeVersionName(expectedVersionName)
            if (!isValidVersionTag(expected) ||
                !isNewerVersion(BuildConfig.VERSION_NAME, expected)
            ) return false
            val pm = context.packageManager
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                android.content.pm.PackageManager.GET_SIGNATURES
            }
            val archive = pm.getPackageArchiveInfo(file.absolutePath, flags) ?: return false
            if (archive.packageName != context.packageName) return false
            /* The archive must be the version the dialog/release
               advertised, not merely some same-signer build. */
            val archiveVersion = archive.versionName?.let { normalizeVersionName(it) }
            if (archiveVersion != expected) {
                Log.e(TAG, "APK versionName $archiveVersion != advertised $expected")
                return false
            }
            val installed = pm.getPackageInfo(context.packageName, flags)
            val archiveSigners = signerDigests(archive)
            val installedSigners = signerDigests(installed)
            if (archiveSigners.isEmpty() || archiveSigners != installedSigners) return false
            /* Strictly higher versionCode: reinstalling the installed
               build or a same-code sidegrade is not an update. */
            versionCodeOf(archive) > versionCodeOf(installed)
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

    private fun showInstallNotification(versionName: String, file: File) {
        val notificationManager = ensureChannel() ?: return
        /* Verify before posting, and again at tap time: the
           PendingIntent opens UpdateInstallActivity, which re-verifies
           the private APK against the advertised version before any
           installer intent exists. The notification itself never
           carries a direct install intent for a file checked earlier. */
        if (!isInPrivateUpdateDir(file) || !isVerifiedUpdateApk(file, versionName)) {
            showDownloadFailedNotification()
            return
        }
        val pendingIntent = installTapPendingIntent(NOTIFICATION_ID_UPDATE)

        val notification = NotificationCompat.Builder(context, NOTIFICATION_CHANNEL_UPDATE)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(R.string.update_ready_title))
            .setContentText(context.getString(R.string.update_ready_text, versionName))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(context.getString(R.string.update_ready_bigtext, versionName))
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .addAction(R.drawable.ic_notification, context.getString(R.string.update_install_now), pendingIntent)
            .build()

        notificationManager.notify(NOTIFICATION_ID_UPDATE, notification)
    }

    private fun installTapPendingIntent(requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            context,
            requestCode,
            Intent(context, UpdateInstallActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /** Android 8+ requires per-app permission before the package installer can be launched. */
    private fun showInstallPermissionNotification() {
        val notificationManager = ensureChannel() ?: return
        /* The tap routes through UpdateInstallActivity: without the
           install permission it opens the permission settings, and
           after the user grants it, tapping this same notification
           re-verifies and installs instead of looping to settings. */
        val pendingIntent = installTapPendingIntent(NOTIFICATION_ID_UPDATE + 1)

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
            .setContentIntent(pendingIntent)
            .addAction(
                R.drawable.ic_notification,
                context.getString(R.string.update_permission_title),
                pendingIntent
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
       signer, advertised versionName, and strictly-higher versionCode
       immediately beforehand and refuses any file outside the private
       update dir, so no caller can hand the installer an unverified or
       externally writable APK. */
    private fun createInstallIntent(file: File, expectedVersionName: String): Intent? {
        if (!file.exists() || !isInPrivateUpdateDir(file) ||
            !isVerifiedUpdateApk(file, expectedVersionName)
        ) {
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

    private fun installApk(file: File, expectedVersionName: String) {
        val intent = createInstallIntent(file, expectedVersionName) ?: return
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

/* Non-exported trampoline-free entry for the install notification:
   tapping it lands here first, the Ready APK is re-verified against
   the advertised version, and only then is the installer opened.
   Declared exported=false in the manifest; only Kuro's own
   PendingIntent can start it. */
class UpdateInstallActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UpdateManager.getInstance(this).handleInstallNotificationTap()
        finish()
    }
}
