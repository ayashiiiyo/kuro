package com.ayashii.kuro.data.update

import android.app.ActivityManager
import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.ayashii.kuro.BuildConfig
import com.ayashii.kuro.R
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.remote.readStringCapped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val versionName: String,
    val releaseNotes: String,
    val downloadUrl: String,
    val apkFileName: String
)

class UpdateManager private constructor(private val context: Context) {

    private val httpClient = com.ayashii.kuro.data.remote.HttpClientProvider.baseClient

    @Volatile
    private var activeDownloadReceiver: BroadcastReceiver? = null

    companion object {
        private const val TAG = "KuroUpdateManager"
        private const val PREFS_NAME = "kuro_update_prefs"
        private const val KEY_LAST_CHECK_TIME = "last_check_timestamp"
        private const val KEY_CACHED_VERSION = "cached_update_version"
        private const val KEY_CACHED_NOTES = "cached_update_notes"
        private const val KEY_CACHED_URL = "cached_update_url"
        private const val KEY_CACHED_APK_NAME = "cached_update_apk_name"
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
            val request = Request.Builder()
                .url(GITHUB_RELEASES_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "Kuro-Android-App")
                .build()

            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                Log.w(TAG, "GitHub API returned ${response.code}")
                response.close()
                recordCheckFailure(prefs, now)
                return@withContext null
            }

            val bodyString = try {
                response.body.readStringCapped(MAX_RELEASE_JSON_BYTES)
            } finally {
                response.close()
            } ?: run {
                recordCheckFailure(prefs, now)
                return@withContext null
            }
            /* Node cap first, then JsonGuard's depth scan + parse (which
               also absorbs StackOverflowError): neither a deeply nested
               nor a node-flooded body may reach the org.json DOM. */
            val json = if (JsonGuard.nodeCountExceeds(bodyString, MAX_RELEASE_JSON_NODES)) {
                null
            } else {
                JsonGuard.parseObjectOrNull(bodyString)
            } ?: run {
                recordCheckFailure(prefs, now)
                return@withContext null
            }
            val tagName = json.optString("tag_name", "").trim().removePrefix("v").removePrefix("V").trim()
            val releaseNotes = json.optString("body", "").trim()

            if (tagName.isBlank()) {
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
                        apkFileName = fileName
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
            .apply()
    }

    private fun clearCachedUpdate(prefs: android.content.SharedPreferences) {
        prefs.edit()
            .remove(KEY_CACHED_VERSION)
            .remove(KEY_CACHED_NOTES)
            .remove(KEY_CACHED_URL)
            .remove(KEY_CACHED_APK_NAME)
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
        if (!isNewerVersion(BuildConfig.VERSION_NAME, version) ||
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
            apkFileName = apkName
        )
    }

    private fun cleanReleaseNotes(raw: String): String {
        return raw.lines()
            .filterNot { it.contains("Published signed release", ignoreCase = true) }
            .take(10)
            .joinToString("\n")
            .trim()
    }

    /**
     * Downloads the APK file using Android's native DownloadManager.
     * When completed, verifies the download and prompts the package installer.
     */
    fun startDownloadAndInstall(updateInfo: UpdateInfo) {
        if (!isTrustedUpdateDownloadUrl(updateInfo.downloadUrl) ||
            !isSafeApkFileName(updateInfo.apkFileName)
        ) {
            Log.e(TAG, "Refusing update with untrusted download URL or file name")
            return
        }
        val downloadManager = context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        if (downloadManager == null) {
            Log.e(TAG, "DownloadManager unavailable")
            return
        }
        val uri = Uri.parse(updateInfo.downloadUrl)

        val downloadDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        if (downloadDir == null) {
            Log.e(TAG, "External files dir unavailable; cannot download update")
            return
        }
        val destinationFile = File(downloadDir, updateInfo.apkFileName)
        if (destinationFile.exists()) {
            destinationFile.delete()
        }

        val request = try {
            DownloadManager.Request(uri)
                .setTitle(context.getString(R.string.update_download_title, updateInfo.versionName))
                .setDescription(context.getString(R.string.update_download_desc))
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, updateInfo.apkFileName)
                .setMimeType("application/vnd.android.package-archive")
        } catch (e: Exception) {
            Log.e(TAG, "Invalid update download URL: ${e.message}")
            openDownloadPage(updateInfo.downloadUrl)
            return
        }

        val downloadIdRef = java.util.concurrent.atomic.AtomicLong(-1L)
        /* Tracks whether onComplete is currently registered so every failure path*/
        /* can unregister it exactly once in a guard block.*/
        val receiverRegistered = java.util.concurrent.atomic.AtomicBoolean(false)
        val onComplete = object : BroadcastReceiver() {
            override fun onReceive(ctxt: Context, intent: Intent) {
                val expectedId = downloadIdRef.get()
                val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                if (expectedId <= 0L || id != expectedId) return
                try {
                    if (!isDownloadSuccessful(downloadManager, expectedId) ||
                        !destinationFile.exists() ||
                        destinationFile.length() <= 0L
                    ) {
                        Log.w(TAG, "Update download did not complete successfully")
                        showDownloadFailedNotification()
                        return
                    }
                    if (!isVerifiedUpdateApk(destinationFile)) {
                        Log.e(TAG, "Downloaded APK failed package/signer verification; discarding")
                        runCatching { destinationFile.delete() }
                        showDownloadFailedNotification()
                        return
                    }
                    /* DownloadManager can only write external storage,
                       where another app with legacy/all-files access
                       could swap the verified APK before the install
                       notification is tapped. Move it into private
                       app storage and re-verify the copy there: a swap
                       before/during the copy fails that re-check, and
                       afterwards only this app's UID can write the
                       file the notification points at. */
                    val privateFile = moveVerifiedApkToPrivateStorage(destinationFile)
                    if (privateFile == null) {
                        Log.e(TAG, "Could not stage verified APK in private storage; discarding")
                        showDownloadFailedNotification()
                        return
                    }
                    if (hasInstallPermission()) {
                        showInstallNotification(updateInfo, privateFile)
                        if (isAppForeground()) installApk(privateFile)
                    } else {
                        showInstallPermissionNotification()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to launch installer/notification: ${e.message}")
                } finally {
                    try {
                        context.unregisterReceiver(this)
                    } catch (_: Exception) {}
                    receiverRegistered.set(false)
                    if (activeDownloadReceiver === this) {
                        activeDownloadReceiver = null
                    }
                }
            }
        }

        activeDownloadReceiver?.let { prev ->
            try {
                context.unregisterReceiver(prev)
            } catch (_: Exception) {}
        }
        activeDownloadReceiver = onComplete

        try {
            androidx.core.content.ContextCompat.registerReceiver(
                context,
                onComplete,
                IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered.set(true)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to register download receiver: ${e.message}")
            receiverRegistered.set(false)
        }

        val downloadId = try {
            downloadManager.enqueue(request)
        } catch (e: Exception) {
            Log.e(TAG, "Unable to enqueue update download: ${e.message}")
            /* Failure path: the receiver will never fire, release it now.*/
            if (receiverRegistered.getAndSet(false)) {
                try {
                    context.unregisterReceiver(onComplete)
                } catch (_: Exception) {}
            }
            if (activeDownloadReceiver === onComplete) {
                activeDownloadReceiver = null
            }
            openDownloadPage(updateInfo.downloadUrl)
            return
        }
        downloadIdRef.set(downloadId)
    }

    /* The download URL comes from the GitHub API response; only the
       project's own release assets over https may be downloaded. */
    private fun isTrustedUpdateDownloadUrl(url: String): Boolean {
        return try {
            val uri = Uri.parse(url)
            uri.scheme?.lowercase() == "https" &&
                uri.host?.lowercase() == "github.com" &&
                uri.path?.startsWith("/ayashiiiyo/kuro/releases/download/") == true
        } catch (_: Exception) {
            false
        }
    }

    /* Asset names become a file name in the downloads directory; reject
       anything that could traverse out of it. */
    private fun isSafeApkFileName(name: String): Boolean =
        name.length in 5..128 &&
            name.endsWith(".apk", ignoreCase = true) &&
            name.none { it == '/' || it == '\\' || it < ' ' } &&
            !name.contains("..")

    /* Copies the verified download into filesDir/updates (private to
       this app), re-verifies package/signer/versionCode on the copy,
       and deletes the external original. Returns the private file, or
       null after discarding both copies on any failure. The dedicated
       dir is cleared first so a superseded pending APK cannot linger. */
    private fun moveVerifiedApkToPrivateStorage(source: File): File? {
        val dir = File(context.filesDir, PRIVATE_UPDATE_DIR)
        val staged = File(dir, source.name + ".part")
        val target = File(dir, source.name)
        return try {
            if (source.length() > MAX_UPDATE_APK_BYTES) return null
            if (!dir.exists() && !dir.mkdirs()) return null
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            var copied = 0L
            source.inputStream().use { input ->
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
                    }
                }
            }
            if (copied <= 0L || !staged.renameTo(target)) {
                runCatching { staged.delete() }
                return null
            }
            if (!isVerifiedUpdateApk(target)) {
                Log.e(TAG, "Staged APK failed package/signer verification; discarding")
                runCatching { target.delete() }
                return null
            }
            target
        } catch (e: Exception) {
            Log.e(TAG, "Staging update APK failed: ${e.message}")
            runCatching { staged.delete() }
            runCatching { target.delete() }
            null
        } finally {
            /* The external copy must not remain as a swappable twin,
               whether staging succeeded or not. */
            runCatching { source.delete() }
        }
    }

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

    private fun isDownloadSuccessful(downloadManager: DownloadManager, downloadId: Long): Boolean {
        return try {
            downloadManager.query(DownloadManager.Query().setFilterById(downloadId))?.use { cursor ->
                cursor.moveToFirst() &&
                    cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) ==
                    DownloadManager.STATUS_SUCCESSFUL
            } ?: false
        } catch (e: Exception) {
            Log.e(TAG, "Unable to query download status: ${e.message}")
            false
        }
    }

    private fun openDownloadPage(url: String) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Unable to open download page: ${e.message}")
        }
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
           private storage (see moveVerifiedApkToPrivateStorage). */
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
