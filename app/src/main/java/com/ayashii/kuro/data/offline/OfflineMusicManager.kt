package com.ayashii.kuro.data.offline

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.DocumentsContract
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ayashii.kuro.MainActivity
import com.ayashii.kuro.R
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.quarantineCorruptValue
import com.ayashii.kuro.data.remote.HttpClientProvider
import com.ayashii.kuro.data.remote.MusicRepository
import com.ayashii.kuro.data.remote.TrustedHosts
import com.ayashii.kuro.data.remote.hasStrictHttpsShape
import com.ayashii.kuro.data.safeGetString
import com.ayashii.kuro.data.scrubQuarantinedValues
import com.ayashii.kuro.data.settings.AudioSubQuality
import com.ayashii.kuro.data.settings.SettingsManager
import com.ayashii.kuro.widget.sanitizedPersistedTrackUrl
import com.ayashii.kuro.widget.scrubGoogleVideoUrlsForBackup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit

data class OfflineTrack(
    val track: Track,
    val localUri: String,
    val qualityBadge: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val downloadedAtMs: Long,
    val localThumbnailUri: String? = null
)

class OfflineMusicManager private constructor(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val indexMutex = Mutex()

    /* Batch downloads (e.g. a 25-track mix) share this gate so at most two
       tracks resolve + transfer at once instead of 25 competing with
       playback for CPU and bandwidth (efficiency audit #6). Single-track
       downloads bypass the gate entirely, so their behaviour is unchanged.
       Queued batch tracks keep their progress entry while waiting, which is
       also what the batch UI watches to know the batch is still running. */
    private val batchDownloadSemaphore = Semaphore(permits = 2)

    /* Serializes the SAF publish step (list children -> choose name ->
       rename staged document). Without it, two concurrent downloads could
       both list the folder before either publishes, pick the same display
       name, and a provider that overwrites on renameDocument would let
       one download replace the other (primitive F-e6a7677562). The lock
       is only held for the list+rename, never during transfer. */
    private val safPublishLock = Any()

    /* Batch 4 staging registry: every in-flight staged target
       (SAF document URI, internal .part path, thumbnail .tmp
       path) is registered before its bytes land and unregistered
       only when the download settles. Orphan cleanup and
       retained-grant pruning consult it, so neither can delete a
       staging file or release a folder grant out from under a
       live download. stagingLock also serializes SAF staging
       creation against cleanup's delete phase, closing the
       create-then-register window. */
    private val stagingLock = Any()
    private val activeStagingTargets = HashSet<String>()
    private val cleanedStagingTrees = HashSet<String>()
    private var cleanedInternalStaging = false

    private fun registerStagingTarget(key: String) {
        synchronized(stagingLock) { activeStagingTargets.add(key) }
    }

    private fun unregisterStagingTarget(key: String) {
        synchronized(stagingLock) { activeStagingTargets.remove(key) }
    }

    /* Run-2 findings 15/42 + thumbnail primitive F-1a43aaf63e: derived
       download clients that (a) re-validate every redirect hop as a
       network interceptor -- strict https (port 443, no userinfo) on the
       relevant allowlist, so an allowlisted stream/artwork host cannot
       bounce the download to an arbitrary, private, loopback or
       cleartext URL whose body then lands in app storage or the user's
       SAF folder -- and (b) carry an overall callTimeout, so a slow-drip
       server sending bytes just inside the read timeout cannot hold a
       batch permit (or delay index recording) indefinitely. Derived
       clients share the base pool/dispatcher and inherit the credential
       abort; building one per download is cheap. */
    private fun downloadClient(
        callTimeoutSeconds: Long,
        isAllowedHop: (HttpUrl) -> Boolean
    ): OkHttpClient = HttpClientProvider.client.newBuilder()
        .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        .addNetworkInterceptor(Interceptor { chain ->
            val url = chain.request().url
            if (!url.hasStrictHttpsShape() || !isAllowedHop(url)) {
                /* Host only: stream URLs are signed. */
                throw IOException("Blocked download redirect to non-allowlisted host: ${url.host}")
            }
            chain.proceed(chain.request())
        })
        .build()

    /* Audio hops: the existing stream allowlist (googlevideo.com /
       youtube.com, see TrustedHosts.isStreamUrl). Real signed stream
       URLs are https on *.googlevideo.com:443 without userinfo, and
       googlevideo-to-googlevideo redirects stay inside the list. */
    private fun audioDownloadClient(maxAudioBytes: Long): OkHttpClient {
        /* Deadline scaled to the size cap at 32 KiB/s (the 256 kbps top
           bitrate; since the cap itself is twice the realtime byte
           count, this allows roughly twice the track duration, so a
           connection at half realtime speed still finishes), clamped to
           [3 min, 30 min] so the permit is always released in bounded
           time even for unknown-duration tracks. */
        val scaledSeconds = maxAudioBytes / (32L * 1024L)
        val timeoutSeconds = scaledSeconds.coerceIn(
            MIN_AUDIO_CALL_TIMEOUT_SECONDS,
            MAX_AUDIO_CALL_TIMEOUT_SECONDS
        )
        return downloadClient(timeoutSeconds) { url ->
            TrustedHosts.isStreamUrl(url.toString())
        }
    }

    /* Thumbnail hops: same artwork hosts ArtworkUrls already allows for
       the image loader (googleusercontent.com / ytimg.com / ggpht.com),
       with a short deadline -- a 512px thumbnail is a few hundred KB. */
    private fun thumbnailDownloadClient(): OkHttpClient =
        downloadClient(THUMBNAIL_CALL_TIMEOUT_SECONDS) { url ->
            ArtworkUrls.isAllowedRemoteArtworkHost(url.host)
        }

    /* Offline-index writes are coalesced: a burst of completions serializes
       only the latest snapshot (efficiency audit #13). Flush points that
       must not lose the index (last active download finishing, a delete)
       write immediately instead; see saveIndex. */
    private val indexWriter = CoalescedSnapshotWriter<List<OfflineTrack>>(
        scope = scope,
        serialize = ::serializeIndex,
        persist = { raw, commit ->
            if (commit) {
                prefs.edit().putString(KEY_INDEX, raw).commit()
            } else {
                prefs.edit().putString(KEY_INDEX, raw).apply()
                true
            }
        }
    )

    private val _offlineTracks = MutableStateFlow<List<OfflineTrack>>(emptyList())
    val offlineTracks: StateFlow<List<OfflineTrack>> = _offlineTracks.asStateFlow()

    /* id -> entry index over _offlineTracks, rebuilt at every
       assignment point (setOfflineTracks) so per-track lookups --
       playback resolving the local file, thumbnail lookup, publish
       name checks -- are O(1) instead of a linear scan of a library
       that may hold thousands of downloads. First entry wins on a
       duplicate id, matching the old firstOrNull scans. */
    @Volatile
    private var offlineTracksById: Map<String, OfflineTrack> = emptyMap()

    private fun setOfflineTracks(list: List<OfflineTrack>) {
        val byId = HashMap<String, OfflineTrack>(list.size)
        for (item in list) {
            if (!byId.containsKey(item.track.id)) {
                byId[item.track.id] = item
            }
        }
        offlineTracksById = byId
        _offlineTracks.value = list
    }

    private fun offlineTrackById(trackId: String): OfflineTrack? =
        offlineTracksById[trackId]

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    /* Last failure reason per track id. An entry appears as soon as a download*/
    /* fails (missing stream URL, HTTP error code, unwritable target, transport*/
    /* exception) and disappears when that track is downloaded again or when a*/
    /* retry succeeds, so the UI can surface a concrete message instead of a*/
    /* silently vanishing progress row.*/
    private val _downloadErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val downloadErrors: StateFlow<Map<String, String>> = _downloadErrors.asStateFlow()

    /* Batch 3 claim/epoch guards. A download claim and a delete each take
       a fresh per-track token under claimLock; only the newest token may
       record a download or remove an entry, so a delete tapped during a
       download is not undone when that download settles, and a delayed
       delete cannot remove a newer re-download. progressOwners records
       which claim owns the progress entry, so a settling job can never
       clear (or resurrect) a newer claim's entry. Tokens are pruned when
       their owner settles, so the maps stay bounded by in-flight work. */
    private val claimLock = Any()
    private var nextTrackToken = 0L
    private val trackEpochs = HashMap<String, Long>()
    private val progressOwners = HashMap<String, Long>()

    private fun bumpTrackEpochLocked(trackId: String): Long {
        val token = ++nextTrackToken
        trackEpochs[trackId] = token
        return token
    }

    private fun isTrackEpochCurrent(trackId: String, token: Long): Boolean =
        synchronized(claimLock) { trackEpochs[trackId] == token }

    private fun releaseTrackEpoch(trackId: String, token: Long) {
        synchronized(claimLock) {
            if (trackEpochs[trackId] == token) trackEpochs.remove(trackId)
        }
    }

    /* True once the on-disk index has been read (or quarantined). Every
       index mutation ensures this under indexMutex first: a download
       finishing or a delete landing before the initial load must never
       overwrite the stored library with the still-empty in-memory list. */
    private var indexLoaded = false

    private fun ensureIndexLoadedLocked() {
        if (!indexLoaded) loadIndex()
    }

    /* Batch 4: delete staging orphans a killed process left
       behind -- internal .part / thumbnail .tmp files and SAF
       documents matching Kuro's unique staging name
       ("<name>.<ext>.<nanoTime>.part") in the current and
       retained download trees. Only provably-Kuro staging names
       are touched in the user's folder, never a user file that
       merely ends in .part; recorded documents (a publish whose
       rename failed is recorded under its staging name) and
       active staging targets are always kept. Each tree is
       swept once per process: orphans are created by process
       death, so the next process's sweep is the one that
       matters, and a batch of downloads must not re-list the
       folder per track. Callers ensure the index is loaded
       first, so the recorded set is real. */
    private fun cleanupOrphanStaging() {
        synchronized(stagingLock) {
            if (!cleanedInternalStaging) {
                cleanedInternalStaging = true
                val recorded = _offlineTracks.value.mapTo(HashSet()) { it.localUri }
                val internalDirs = listOf(
                    File(context.filesDir, "offline_music") to ".part",
                    File(context.filesDir, "offline_thumbs") to ".jpg.tmp"
                )
                for ((dir, suffix) in internalDirs) {
                    dir.listFiles()?.forEach { file ->
                        if (file.isFile &&
                            file.name.endsWith(suffix) &&
                            file.absolutePath !in activeStagingTargets &&
                            Uri.fromFile(file).toString() !in recorded
                        ) {
                            runCatching { file.delete() }
                        }
                    }
                }
            }
        }
        val settings = runCatching { SettingsManager.getInstance() }.getOrNull()
            ?: return
        val trees = (listOfNotNull(settings.downloadTreeUri.value) +
            settings.retainedDownloadTreeUris()).distinct()
        for (tree in trees) {
            val firstSweep = synchronized(stagingLock) {
                cleanedStagingTrees.add(tree)
            }
            if (!firstSweep) continue
            val treeUri = runCatching { Uri.parse(tree) }.getOrNull()
            val children = treeUri?.let { listChildDocuments(it) }
            if (children == null) {
                /* Listing unavailable (provider down, folder over
                   the row cap): retry on a later download
                   instead of marking the tree swept. */
                synchronized(stagingLock) { cleanedStagingTrees.remove(tree) }
                continue
            }
            synchronized(stagingLock) {
                val recorded = _offlineTracks.value.mapTo(HashSet()) { it.localUri }
                for ((name, uri) in children) {
                    if (STAGING_NAME_PATTERN.matches(name) &&
                        uri.toString() !in activeStagingTargets &&
                        uri.toString() !in recorded
                    ) {
                        runCatching {
                            DocumentsContract.deleteDocument(
                                context.contentResolver,
                                uri
                            )
                        }
                    }
                }
            }
        }
    }

    /* Batch 4: release a retained folder grant only once the
       loaded index (and any active staging) provably references
       nothing under that tree. Until then the grant keeps the
       old folder's downloads readable and deletable after the
       user picks a new folder or resets to internal storage. */
    private fun pruneRetainedTreeGrants() {
        val settings = runCatching { SettingsManager.getInstance() }.getOrNull()
            ?: return
        val currentTree = settings.downloadTreeUri.value
        for (tree in settings.retainedDownloadTreeUris()) {
            if (tree == currentTree) continue
            if (isTreeReferenced(tree)) continue
            runCatching {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(tree),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            settings.forgetRetainedDownloadTreeUri(tree)
        }
    }

    private fun isTreeReferenced(tree: String): Boolean {
        val treeUri = runCatching { Uri.parse(tree) }.getOrNull() ?: return true
        val treeDocId = runCatching {
            DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrNull()
        val candidates = _offlineTracks.value.map { it.localUri } +
            synchronized(stagingLock) { activeStagingTargets.toList() }
        for (recorded in candidates) {
            if (!recorded.startsWith("content://")) continue
            if (recorded == tree || recorded.startsWith("$tree/")) return true
            val recordedUri = runCatching { Uri.parse(recorded) }.getOrNull()
                ?: return true
            if (recordedUri.authority != treeUri.authority) continue
            /* A document URI built from a tree carries that tree's
               document id: a different tree id proves this entry
               lives in another folder of the same provider. */
            val recordedTreeDocId = if (DocumentsContract.isTreeUri(recordedUri)) {
                runCatching {
                    DocumentsContract.getTreeDocumentId(recordedUri)
                }.getOrNull()
            } else {
                null
            }
            if (recordedTreeDocId != null && treeDocId != null) {
                if (recordedTreeDocId == treeDocId) return true
                continue
            }
            val docId = runCatching {
                DocumentsContract.getDocumentId(recordedUri)
            }.getOrNull() ?: return true
            if (treeDocId != null &&
                (docId == treeDocId || docId.startsWith("$treeDocId/"))
            ) {
                return true
            }
            /* Path-style ids ("primary:Music/...") make the prefix
               check definitive, so a non-match is another folder.
               Opaque ids prove nothing either way: keep the grant
               rather than orphan a download we cannot place. */
            val pathStyleIds = treeDocId?.contains(':') == true &&
                docId.contains(':')
            if (!pathStyleIds) return true
        }
        return false
    }

    /* Batch 4 download foreground service: a user-started
       download (batch included) runs under a dataSync FGS so
       screen-off / swipe-away / Doze do not kill it with the
       cached process. Started on claim, stopped when the last
       download settles; both under claimLock so a settling
       download can never stop the service a just-claimed
       download started. A refused start (background-start
       restriction) leaves the download running unprotected, as
       before, instead of failing it. */
    private fun startDownloadForegroundServiceLocked() {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, DownloadForegroundService::class.java)
            )
        }.onFailure {
            Log.w(
                "OfflineMusicManager",
                "Download foreground start refused: ${it.javaClass.simpleName}"
            )
        }
    }

    private fun stopDownloadForegroundServiceIfIdleLocked() {
        if (_downloadProgress.value.isEmpty()) {
            runCatching {
                context.stopService(
                    Intent(context, DownloadForegroundService::class.java)
                )
            }
        }
    }

    init {
        scope.launch {
            indexMutex.withLock {
                scrubExistingIndexBackup()
                ensureIndexLoadedLocked()
            }
            cleanupOrphanStaging()
            pruneRetainedTreeGrants()
        }
    }

    fun isDownloaded(trackId: String): Boolean {
        return getLocalAudioUri(trackId) != null
    }

    fun getLocalAudioInfo(trackId: String): Pair<String, String>? {
        val entry = offlineTrackById(trackId) ?: return null
        val uriStr = entry.localUri
        /* Fast path: check existence via the filesystem first; only open an*/
        /* AssetFileDescriptor for content URIs where no cheaper check exists.*/
        val exists = if (uriStr.startsWith("content://")) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(Uri.parse(uriStr), "r")?.use { true } ?: false
            }.getOrDefault(false)
        } else {
            val path = uriStr.removePrefix("file://")
            File(path).exists()
        }
        return if (exists) Pair(uriStr, entry.mimeType) else null
    }

    fun getLocalAudioUri(trackId: String): String? {
        return getLocalAudioInfo(trackId)?.first
    }

    fun getLocalThumbnailUri(trackId: String): String? {
        val entry = offlineTrackById(trackId)
        val stored = entry?.localThumbnailUri
        if (!stored.isNullOrBlank()) {
            val file = File(stored.removePrefix("file://"))
            if (file.exists() && file.length() > 0L) return stored
        }
        val fallbackFile = File(
            File(context.filesDir, "offline_thumbs"),
            "${sanitizeIdForFilename(trackId)}.jpg"
        )
        return if (fallbackFile.exists() && fallbackFile.length() > 0L) {
            Uri.fromFile(fallbackFile).toString()
        } else {
            null
        }
    }

    private fun resolveStreamUserAgent(streamUrl: String): String {
        /* NOTE: keep this UA mapping in sync with the stream interceptor in*/
        /* PlaybackService.onCreate (same client/versions for googlevideo URLs).*/
        return when {
            streamUrl.contains("c=IOS") ->
                "com.google.ios.youtube/19.29.1 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X;)"
            streamUrl.contains("c=ANDROID_VR") ->
                "com.google.android.apps.youtube.vr.oculus/1.56.21 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
            streamUrl.contains("c=ANDROID_MUSIC") ->
                "com.google.android.apps.youtube.music/7.21.50 (Linux; U; Android 14) gzip"
            streamUrl.contains("c=ANDROID") ->
                "com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip"
            else ->
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        }
    }

    private fun downloadLocalThumbnail(track: Track): String? {
        val remoteUrl = track.thumbnailUrlForDisplay(512)
        if (remoteUrl.isBlank()) return null
        if (remoteUrl.startsWith("file://") || remoteUrl.startsWith("content://")) return remoteUrl
        /* Primitive F-1a43aaf63e + finding 15: only strict-https artwork
           hosts may be fetched, redirects are re-checked per hop by
           thumbnailDownloadClient, and the whole call has a short
           deadline. thumbnailUrlForDisplay already sanitizes via
           ArtworkUrls; this is the same check at the fetch site so the
           guarantee does not depend on the caller. */
        val parsedThumbUrl = remoteUrl.toHttpUrlOrNull() ?: return null
        if (!parsedThumbUrl.hasStrictHttpsShape() ||
            !ArtworkUrls.isAllowedRemoteArtworkHost(parsedThumbUrl.host)
        ) {
            return null
        }
        val safeId = sanitizeIdForFilename(track.id)
        val thumbDir = File(context.filesDir, "offline_thumbs").apply { mkdirs() }
        val thumbFile = File(thumbDir, "$safeId.jpg")
        val tempFile = File(thumbDir, "$safeId.jpg.tmp")
        registerStagingTarget(tempFile.absolutePath)
        return runCatching {
            val req = Request.Builder()
                .url(remoteUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
                )
                .build()
            thumbnailDownloadClient().newCall(req).execute().use { resp ->
                if (resp.code != 200) return@runCatching null
                val thumbContentType = resp.header("Content-Type")
                    ?.substringBefore(";")?.trim()?.lowercase()
                if (!thumbContentType.isNullOrBlank() &&
                    !thumbContentType.startsWith("image/")
                ) {
                    return@runCatching null
                }
                val body = resp.body ?: return@runCatching null
                if (body.contentLength() > MAX_THUMBNAIL_BYTES) return@runCatching null
                /* Stream to disk instead of loading the whole image into RAM,
                   counting bytes so an endless/oversized artwork body cannot
                   fill storage (finding 12). A 512px thumbnail is far below
                   the cap. */
                var bytesWritten = 0L
                var oversized = false
                val header = ByteArray(12)
                var headerBytes = 0
                body.byteStream().use { input ->
                    tempFile.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
                            if (headerBytes < header.size) {
                                val take = minOf(read, header.size - headerBytes)
                                System.arraycopy(buf, 0, header, headerBytes, take)
                                headerBytes += take
                            }
                            bytesWritten += read
                            if (bytesWritten > MAX_THUMBNAIL_BYTES) {
                                oversized = true
                                break
                            }
                            out.write(buf, 0, read)
                        }
                    }
                }
                if (oversized) {
                    tempFile.delete()
                    return@runCatching null
                }
                /* A cleanly truncated chunked body or an HTML error page
                   must not replace a good thumbnail: require the declared
                   length (when present) and a real image signature. */
                if (bytesWritten <= 0L ||
                    (body.contentLength() > 0L && bytesWritten != body.contentLength()) ||
                    !isImageHeader(header, headerBytes)
                ) {
                    tempFile.delete()
                    return@runCatching null
                }
                if (!tempFile.renameTo(thumbFile)) {
                    tempFile.copyTo(thumbFile, overwrite = true)
                    tempFile.delete()
                }
                Uri.fromFile(thumbFile).toString()
            }
        }.getOrNull().also {
            unregisterStagingTarget(tempFile.absolutePath)
        }
    }

    private fun isImageHeader(header: ByteArray, length: Int): Boolean {
        if (length < 3) return false
        val b = { i: Int -> header[i].toInt() and 0xFF }
        return when {
            /* JPEG */
            b(0) == 0xFF && b(1) == 0xD8 && b(2) == 0xFF -> true
            /* PNG */
            length >= 8 && b(0) == 0x89 && b(1) == 0x50 && b(2) == 0x4E &&
                b(3) == 0x47 -> true
            /* GIF */
            b(0) == 0x47 && b(1) == 0x49 && b(2) == 0x46 -> true
            /* WebP: RIFF....WEBP */
            length >= 12 && b(0) == 0x52 && b(1) == 0x49 && b(2) == 0x46 &&
                b(3) == 0x46 && b(8) == 0x57 && b(9) == 0x45 &&
                b(10) == 0x42 && b(11) == 0x50 -> true
            else -> false
        }
    }

    /* Container signature of a downloaded audio body, or null when the
       bytes are neither WebM/Matroska (EBML) nor MP4/M4A (ftyp/styp box)
       -- e.g. an HTML/JSON error page served with HTTP 200. The mime is
       derived from the bytes, not trusted from headers or the URL, so a
       fallback stream in the other container is recorded correctly
       instead of under a mislabelled extension. */
    private fun audioMimeFromHeader(header: ByteArray, length: Int): String? {
        if (length < 8) return null
        val b = { i: Int -> header[i].toInt() and 0xFF }
        if (b(0) == 0x1A && b(1) == 0x45 && b(2) == 0xDF && b(3) == 0xA3) {
            return "audio/webm"
        }
        val boxType = String(header, 4, 4, Charsets.US_ASCII)
        if (boxType in MP4_BOX_TYPES) return "audio/mp4"
        return null
    }

    private fun deleteTargetUri(uriStr: String?) {
        if (uriStr.isNullOrBlank()) return
        runCatching {
            if (uriStr.startsWith("content://")) {
                DocumentsContract.deleteDocument(context.contentResolver, Uri.parse(uriStr))
            } else {
                File(uriStr.removePrefix("file://")).delete()
            }
        }
    }

    /* Deletes a thumbnail only when it is a file inside the app-private*/
    /* offline_thumbs folder, i.e. one Kuro downloaded itself. Any other*/
    /* stored URI (a user document, a remote URL) is left alone.*/
    private fun deleteOwnThumbnail(uriStr: String?) {
        if (uriStr.isNullOrBlank() || !uriStr.startsWith("file://")) return
        runCatching {
            val thumbDir = File(context.filesDir, "offline_thumbs").canonicalFile
            val thumbFile = File(uriStr.removePrefix("file://")).canonicalFile
            if (thumbFile.parentFile == thumbDir) {
                thumbFile.delete()
            }
        }
    }

    /* Non-null wrapper so a null withTimeoutOrNull result unambiguously
       means "deadline hit", distinct from a resolution that completed
       with no URL. */
    private class StreamResolution(val url: String?)

    /* Reviewer B L6 (run-2): overall deadline for the resolution phase,
       which runs inside the batch permit. getAudioStreamUrl is blocking
       extractor work (StreamInfo.getInfo -> KuroDownloader.execute) that
       never checks coroutine cancellation, so a plain
       withTimeout { getAudioStreamUrl(...) } would NOT release the
       permit at the deadline: withTimeout cancels its child and then
       waits for that child, which stays blocked in the socket read.
       Instead the resolution runs as a child of the manager scope --
       not of the download job -- and only the await is timed: the
       await is cancellable, so at the deadline this returns null, the
       download fails, and the permit is released on schedule.
       Limits, deliberately accepted: cancelling the deferred cannot
       interrupt the blocking extractor thread (it only prevents a
       not-yet-started resolution and takes effect at the next
       suspension point), so an abandoned resolution keeps its IO
       thread and connection until the extractor returns. That orphan
       lifetime is bounded per HTTP call by KuroDownloader's
       callTimeout, but an extractor flow making several sequential
       calls can outlive the deadline by a multiple of it; its result
       is discarded here (a stream-URL cache entry it writes on the
       way out is harmless). Repeated timeouts can therefore leave a
       few orphans running concurrently -- bounded by the batch rate
       (a new one at most once per deadline per permit) and each
       self-terminating via callTimeout -- which is the price of
       freeing the permit; the alternative, holding the permit until
       the blocking call truly ends, is the unbounded stall this
       fixes. The same path covers the download job itself being
       cancelled while awaiting. */
    private suspend fun resolveStreamUrlWithDeadline(
        track: Track,
        subQuality: AudioSubQuality
    ): StreamResolution? {
        val resolution = scope.async {
            StreamResolution(
                MusicRepository.getInstance(context).getAudioStreamUrl(
                    url = track.url,
                    quality = subQuality.parent,
                    subQualityOverride = subQuality
                )
            )
        }
        return try {
            val resolved = withTimeoutOrNull(STREAM_RESOLUTION_TIMEOUT_MS) {
                resolution.await()
            }
            if (resolved == null) {
                /* Deadline: abandon (see limits above) instead of
                   waiting for the blocking extractor. */
                resolution.cancel()
            }
            resolved
        } catch (e: CancellationException) {
            resolution.cancel()
            throw e
        }
    }

    fun downloadTrack(
        track: Track,
        subQuality: AudioSubQuality = SettingsManager.getInstance().downloadSubQuality.value
    ) {
        /* Efisiensi batch 1: single download ikut gate maks 2 yang
           sama dengan batch; tap banyak track tidak lagi paralel
           tak terbatas melawan playback. */
        startDownload(track, subQuality, gate = batchDownloadSemaphore)
    }

    /* Batch entry point: every track is claimed up front (progress entry, so
       the UI sees the whole batch as pending) but resolve + transfer run
       under [batchDownloadSemaphore], at most two at a time. */
    fun downloadTracks(
        tracks: List<Track>,
        subQuality: AudioSubQuality = SettingsManager.getInstance().downloadSubQuality.value
    ) {
        tracks.forEach { track -> startDownload(track, subQuality, gate = batchDownloadSemaphore) }
    }

    /* Run-3 #10: the index load guard admits ~4,600 entries
       (MAX_INDEX_JSON_NODES at ~27 nodes per entry), so new entries
       stop well below that instead of letting saveIndex write an
       index loadIndex would quarantine wholesale on next start.
       Re-downloading an already-recorded track never grows the
       index and stays allowed at the cap; existing entries are
       never evicted to make room. The refusal goes through the
       existing download-error channel -- no new UI. */
    private fun offlineIndexFullFor(trackId: String): Boolean {
        return _offlineTracks.value.size >= MAX_OFFLINE_TRACKS &&
            offlineTrackById(trackId) == null
    }

    private fun startDownload(track: Track, subQuality: AudioSubQuality, gate: Semaphore?) {
        if (offlineIndexFullFor(track.id)) {
            recordDownloadError(
                track.id,
                "Offline library is full ($MAX_OFFLINE_TRACKS downloads); " +
                    "delete some downloads first"
            )
            return
        }
        /* Atomic claim under claimLock. The previous shape set a flag
           inside StateFlow.update's lambda, which CAS retries may invoke
           more than once: a failed attempt could set alreadyRunning and
           the successful retry then returned without launching, leaking
           the progress entry forever (every later download of the track
           was refused as already running until restart). */
        val claimToken: Long
        synchronized(claimLock) {
            if (_downloadProgress.value.containsKey(track.id)) return
            claimToken = bumpTrackEpochLocked(track.id)
            progressOwners[track.id] = claimToken
            _downloadProgress.value = _downloadProgress.value + (track.id to 0.02f)
            startDownloadForegroundServiceLocked()
        }
        _downloadErrors.update { it - track.id }

        scope.launch {
            /* acquire() is cancellable: a job cancelled while queued behind
               the batch gate never starts resolving or transferring, and its
               progress entry is dropped by the catch below. The permit is
               released in the finally that wraps the whole download body, so
               every return@launch path frees it. */
            try {
                gate?.acquire()
            } catch (e: CancellationException) {
                clearProgress(track.id, claimToken)
                synchronized(claimLock) {
                    stopDownloadForegroundServiceIfIdleLocked()
                }
                releaseTrackEpoch(track.id, claimToken)
                throw e
            }
            try {
            var outputTarget: DownloadTarget? = null
            var completed = false
            try {
                /* Load-guard: never mutate (or judge the cap against) an
                   index that has not been read from disk yet. Inside the
                   try so a load failure still clears the claim below. */
                indexMutex.withLock { ensureIndexLoadedLocked() }
                /* Batch 4: sweep staging orphans (once per tree
                   per process) and release retained folder grants
                   the index no longer references, now that the
                   index is known to be loaded. */
                cleanupOrphanStaging()
                pruneRetainedTreeGrants()
                /* Run-3 #10: queued batch tracks were all claimed while
                   the index still had room; re-check after the gate so
                   tracks past the cap fail before transferring instead
                   of after publishing. The recording check below is
                   the final guard against concurrent completions. */
                if (offlineIndexFullFor(track.id)) {
                    failDownload(
                        track.id,
                        claimToken,
                        "Offline library is full ($MAX_OFFLINE_TRACKS downloads); " +
                            "delete some downloads first"
                    )
                    return@launch
                }
                /* Reviewer B L6 (run-2): resolution runs under an
                   overall deadline so a slow-drip extractor flow cannot
                   hold a batch permit indefinitely; see
                   resolveStreamUrlWithDeadline for the cancellation
                   limits of the blocking extractor. */
                val resolution = resolveStreamUrlWithDeadline(track, subQuality)
                if (resolution == null) {
                    failDownload(
                        track.id,
                        claimToken,
                        "Timed out resolving the stream URL for this track"
                    )
                    return@launch
                }
                val streamUrl = resolution.url
                if (streamUrl.isNullOrBlank()) {
                    failDownload(track.id, claimToken, "Stream URL unavailable for this track")
                    return@launch
                }
                /* Run-2 finding 42: the resolved URL must be strict https
                   (port 443, no userinfo) on the stream allowlist before
                   any request; audioDownloadClient re-checks every
                   redirect hop against the same rules. getAudioStreamUrl
                   already filters by isStreamUrl, which does not cover
                   port/userinfo. */
                val parsedStreamUrl = streamUrl.toHttpUrlOrNull()
                if (parsedStreamUrl == null ||
                    !parsedStreamUrl.hasStrictHttpsShape() ||
                    !TrustedHosts.isStreamUrl(streamUrl)
                ) {
                    failDownload(track.id, claimToken, "Stream URL unavailable for this track")
                    return@launch
                }
                /* Size cap (finding 12): 64 KiB/s is twice the highest
                   offered bitrate (256 kbps), with a 16 MB floor for
                   short tracks and a 1 GB absolute ceiling so a bogus
                   duration cannot raise the cap without bound. Unknown
                   duration gets 256 MB (~2.2 h at 256 kbps). Computed
                   before the request because the overall call deadline
                   (finding 15) is scaled from it. */
                val maxAudioBytes = if (track.durationSeconds > 0) {
                    minOf(
                        MAX_AUDIO_BYTES,
                        maxOf(16L * 1024 * 1024, track.durationSeconds * 64L * 1024)
                    )
                } else {
                    256L * 1024 * 1024
                }

                /* Plausibility floor for bodies without a trustworthy
                   length (chunked, clean early EOF): even the lowest
                   offered bitrate is 48 kbps = 6 KiB/s, so 4 KiB/s of
                   the known duration is a conservative minimum a real
                   complete file always clears. Duration is clamped so
                   bogus metadata cannot raise the floor without bound. */
                val minAudioBytes = maxOf(
                    MIN_AUDIO_BYTES,
                    track.durationSeconds.coerceIn(0L, MAX_MIN_BYTES_DURATION_SECONDS) *
                        MIN_AUDIO_BYTES_PER_SECOND
                )

                val req = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", resolveStreamUserAgent(streamUrl))
                    .build()

                val customTreeUri = SettingsManager.getInstance().downloadTreeUri.value
                var totalBytes = 0L
                var resolvedMimeType = if (subQuality.preferOpus || streamUrl.contains("audio%2Fwebm") || streamUrl.contains("itag=251")) {
                    "audio/webm"
                } else {
                    "audio/mp4"
                }

                audioDownloadClient(maxAudioBytes).newCall(req).execute().use { resp ->
                    /* No Range is sent, so anything but a plain 200 is not
                       the whole file: a 206 here is a subset a proxy chose
                       to send, and 204/205 carry no audio at all. The old
                       isSuccessful check published such bodies as complete
                       downloads. */
                    if (resp.code != 200) {
                        failDownload(track.id, claimToken, "Server returned HTTP ${resp.code}")
                        return@launch
                    }
                    /* An HTML/JSON error page or captive-portal body with
                       HTTP 200 must never be published as audio. Container
                       types and octet-stream stay allowed; the magic check
                       below decides what the bytes actually are. */
                    val contentTypeHeader = resp.header("Content-Type")?.substringBefore(";")?.trim()?.lowercase()
                    if (!contentTypeHeader.isNullOrBlank() &&
                        !contentTypeHeader.startsWith("audio/") &&
                        contentTypeHeader != "video/mp4" &&
                        contentTypeHeader != "video/webm" &&
                        contentTypeHeader != "application/octet-stream" &&
                        contentTypeHeader != "binary/octet-stream"
                    ) {
                        failDownload(track.id, claimToken, "Server sent non-audio data")
                        return@launch
                    }
                    val body = resp.body ?: run {
                        failDownload(track.id, claimToken, "Empty response body")
                        return@launch
                    }
                    val contentLength = body.contentLength()
                    if (contentLength > maxAudioBytes) {
                        failDownload(track.id, claimToken, "Download exceeds the size limit for this track")
                        return@launch
                    }
                    if (contentLength in 1L until minAudioBytes) {
                        failDownload(track.id, claimToken, "Incomplete download ($contentLength bytes)")
                        return@launch
                    }
                    body.byteStream().use { input ->
                        /* Peek the container signature before creating any
                           file: non-audio bytes fail here with nothing staged,
                           and the recorded mime/extension come from the bytes
                           themselves, not from headers or URL guesses. */
                        val header = ByteArray(16)
                        var headerBytes = 0
                        while (headerBytes < header.size) {
                            val read = input.read(header, headerBytes, header.size - headerBytes)
                            if (read == -1) break
                            headerBytes += read
                        }
                        val headerMime = audioMimeFromHeader(header, headerBytes)
                        if (headerMime == null) {
                            failDownload(track.id, claimToken, "Server sent non-audio data")
                            return@launch
                        }
                        resolvedMimeType = headerMime
                        val ext = if (headerMime == "audio/webm") "webm" else "m4a"
                        val safeId = sanitizeIdForFilename(track.id)
                        /* Primitive F-e6a7677562: the FULL sanitized id goes
                           in the display name, not a 32-char prefix. Two ids
                           sharing that prefix (plus the same artist/title)
                           previously produced the identical SAF name, so
                           concurrent downloads could overwrite each other on
                           providers that replace on renameDocument.
                           sanitizeIdForFilename already appends a hash when
                           sanitizing/truncation changed the id, so distinct
                           ids always yield distinct names; real YouTube ids
                           (11 chars) are unaffected. The artist/title part
                           shrinks when a crafted long id would otherwise
                           push the name toward filesystem limits. */
                        val nameBudget = (150 - safeId.length - ext.length - 4)
                            .coerceIn(16, 64)
                        /* Run-3 #33: sanitizeDisplayName also strips
                           control/newline and bidi formatting characters
                           from the remote artist/title, so the SAF display
                           name cannot render misleadingly (spoofed-looking
                           extension, hidden/reordered text) in a file
                           manager. Normal Unicode -- RTL letters, combining
                           marks, ZWJ/ZWNJ, emoji -- is preserved. */
                        val safeName = sanitizeDisplayName(
                            "${track.artist} - ${track.title}",
                            nameBudget
                        ).ifBlank { safeId }
                        /* The track id suffix keeps two different tracks with the*/
                        /* same artist/title from colliding in a user-picked SAF*/
                        /* folder, where a name clash must never be resolved by*/
                        /* deleting the document that was already there.*/
                        val fileName = "$safeName [$safeId].$ext"
                        val target = openOutputTarget(customTreeUri, fileName, resolvedMimeType, track.id, ext)
                        if (target == null) {
                            failDownload(track.id, claimToken, "Could not create the download file (storage or folder permission)")
                            return@launch
                        }
                        outputTarget = target
                        /* 64 KiB buffers both ways: fewer, larger writes
                           (a SAF document stream is an IPC per write) and
                           fewer read syscalls. The BufferedOutputStream
                           is closed -- flushing any tail bytes -- by use
                           before publish() below renames the staged file,
                           so nothing is published half-flushed. */
                        BufferedOutputStream(target.stream, 64 * 1024).use { out ->
                            out.write(header, 0, headerBytes)
                            totalBytes = headerBytes.toLong()
                            val buf = ByteArray(64 * 1024)
                            var read: Int
                            /* Backdated so the first chunk emits
                               immediately; later emissions are spaced
                               by PROGRESS_EMIT_INTERVAL_MS. */
                            var lastEmitTimeMs = android.os.SystemClock.elapsedRealtime() -
                                PROGRESS_EMIT_INTERVAL_MS
                            while (input.read(buf).also { read = it } != -1) {
                                /* Blocking reads cannot be interrupted, but a
                                   cancelled job stops at the next chunk
                                   instead of transferring the whole track. */
                                currentCoroutineContext().ensureActive()
                                totalBytes += read
                                if (totalBytes > maxAudioBytes) {
                                    /* Staged .part file is discarded by the
                                       finally block; nothing is published. */
                                    throw java.io.IOException(
                                        "Download exceeds the size limit for this track"
                                    )
                                }
                                out.write(buf, 0, read)
                                if (contentLength > 0) {
                                    val nowMs = android.os.SystemClock.elapsedRealtime()
                                    if (nowMs - lastEmitTimeMs >= PROGRESS_EMIT_INTERVAL_MS) {
                                        lastEmitTimeMs = nowMs
                                        val pct = (totalBytes.toFloat() / contentLength.toFloat())
                                            .coerceIn(0.05f, 0.96f)
                                        updateProgress(track.id, claimToken, pct)
                                    }
                                }
                            }
                            out.flush()
                        }
                    }
                    /* Exact length when the server declared one; the
                       plausibility floor below covers chunked bodies
                       that end cleanly but early. */
                    if (contentLength > 0L && totalBytes != contentLength) {
                        throw java.io.IOException("Incomplete download ($totalBytes of $contentLength bytes)")
                    }
                }
                if (totalBytes < minAudioBytes) {
                    failDownload(track.id, claimToken, "Incomplete download ($totalBytes bytes)")
                    return@launch
                }
                /* Thumbnail first, publish last: the window where a
                   published audio file exists without a durable index
                   entry (process death = orphan in the user's folder)
                   shrinks to publish -> index commit below, instead of
                   spanning a thumbnail fetch of up to 30 s. */
                val localThumbUri = downloadLocalThumbnail(track)
                val publishedUri = outputTarget?.publish()
                if (publishedUri.isNullOrBlank()) {
                    if (offlineTrackById(track.id) == null) {
                        deleteOwnThumbnail(localThumbUri)
                    }
                    failDownload(track.id, claimToken, "Downloaded file could not be stored")
                    return@launch
                }
                val finalUri = publishedUri
                val offlineTrackModel = if (!localThumbUri.isNullOrBlank()) {
                    track.copy(thumbnailUrl = localThumbUri)
                } else {
                    track
                }
                val offlineItem = OfflineTrack(
                    track = offlineTrackModel,
                    localUri = finalUri,
                    qualityBadge = subQuality.badge,
                    mimeType = resolvedMimeType,
                    fileSizeBytes = totalBytes,
                    downloadedAtMs = System.currentTimeMillis(),
                    localThumbnailUri = localThumbUri
                )
                var previousUri: String? = null
                var recorded = false
                var recordFailure: String? = null
                indexMutex.withLock {
                    ensureIndexLoadedLocked()
                    /* Delete-vs-download race: a delete (or a newer claim)
                       after this download started bumped the epoch, so
                       this completion must not resurrect the track. The
                       published file is rolled back below, silently --
                       the user's delete already said what they want. */
                    if (!isTrackEpochCurrent(track.id, claimToken)) {
                        return@withLock
                    }
                    val existingEntry = offlineTrackById(track.id)
                    previousUri = existingEntry?.localUri
                    /* Run-3 #10 final guard: concurrent completions may
                       have filled the index since the pre-transfer
                       check. A new entry past the cap is not recorded
                       (and no existing entry is evicted); the
                       just-published file is removed below so it does
                       not linger unrecorded. Replacing an existing
                       entry is always recorded. */
                    if (existingEntry == null &&
                        _offlineTracks.value.size >= MAX_OFFLINE_TRACKS
                    ) {
                        recordFailure =
                            "Offline library is full ($MAX_OFFLINE_TRACKS downloads); " +
                                "delete some downloads first"
                        return@withLock
                    }
                    val updated = _offlineTracks.value.filterNot { it.track.id == track.id }.toMutableList().apply {
                        add(0, offlineItem)
                    }
                    /* Durable before success: the index is committed
                       synchronously (not apply(), not coalesced) and
                       only then shown in memory. Process death after
                       this point finds the entry on disk; a failed
                       commit leaves memory and disk on the previous
                       index and the published file is rolled back
                       below instead of orphaned. Mid-batch completions
                       pay the same commit -- a finished download is
                       never lost to process death, at the cost of one
                       index rewrite per completion. */
                    if (!saveIndex(updated, immediate = true)) {
                        recordFailure = "Could not save the download index"
                        return@withLock
                    }
                    recorded = true
                    setOfflineTracks(updated)
                }
                if (!recorded) {
                    /* Roll back the just-published file rather than
                       leaving an unrecorded download behind. The
                       thumbnail goes too unless a surviving entry still
                       uses it. completed = true keeps the finally block
                       from also discarding the staged target, whose
                       publish already consumed it. A null recordFailure
                       is the silent delete-wins path. */
                    deleteTargetUri(finalUri)
                    if (offlineTrackById(track.id) == null) {
                        deleteOwnThumbnail(localThumbUri)
                    }
                    completed = true
                    val failure = recordFailure
                    if (failure != null) {
                        failDownload(track.id, claimToken, failure)
                    } else {
                        _downloadErrors.update { it - track.id }
                    }
                    return@launch
                }
                if (!previousUri.isNullOrBlank() && previousUri != finalUri) {
                    deleteTargetUri(previousUri)
                }
                /* Final value, emitted unconditionally -- the 500 ms
                   throttle above must never swallow the 100% state.
                   The finally below then clears the entry, which is
                   how the UI has always seen completion. */
                updateProgress(track.id, claimToken, 1f)
                completed = true
                _downloadErrors.update { it - track.id }
            } catch (e: CancellationException) {
                /* Not a failure: the finally below discards the staged file
                   and clears progress, then cancellation propagates. */
                throw e
            } catch (e: Exception) {
                Log.e("OfflineMusicManager", "Download failed for ${track.title}: ${e.message}", e)
                failDownload(track.id, claimToken, e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
            } finally {
                if (!completed) {
                    /* Drop the staged .part blob so a failed attempt leaves no*/
                    /* truncated file behind under either name.*/
                    outputTarget?.discard()
                }
                /* The staging target stayed registered through
                   publish + index recording, so orphan cleanup and
                   grant pruning could not touch it mid-settle;
                   now the recorded index (or the discard above)
                   speaks for it. */
                outputTarget?.let { unregisterStagingTarget(it.stagingKey) }
                clearProgress(track.id, claimToken)
                synchronized(claimLock) {
                    stopDownloadForegroundServiceIfIdleLocked()
                }
                releaseTrackEpoch(track.id, claimToken)
                /* Flush point: the last download to settle (success, failure
                   or cancellation) persists any coalesced index snapshot
                   now, so mid-batch completions are durable once the batch
                   is done even if the remaining tracks failed. */
                if (_downloadProgress.value.isEmpty()) {
                    indexWriter.flushPendingSync()
                }
            }
            } finally {
                gate?.release()
            }
        }
    }

    fun deleteOfflineTrack(trackId: String) {
        /* Bump the epoch synchronously, before queueing the removal: a
           download already in flight for this track loses the right to
           record itself the moment the user taps delete, however long
           the removal below waits for indexMutex. The in-flight job
           keeps its progress entry until it settles (its published file
           is rolled back then), so no second download of the same track
           can start concurrently with it. */
        val deleteToken = synchronized(claimLock) { bumpTrackEpochLocked(trackId) }
        scope.launch {
            var superseded = false
            indexMutex.withLock {
                ensureIndexLoadedLocked()
                if (!isTrackEpochCurrent(trackId, deleteToken)) {
                    /* A newer download claim or delete owns this track
                       now; removing the entry here could delete that
                       newer download. If the newer download later fails,
                       the old entry survives and can be deleted again --
                       the safe side of the race. */
                    superseded = true
                    return@withLock
                }
                val entry = offlineTrackById(trackId)
                if (entry != null) {
                    val updated = _offlineTracks.value.filterNot { it.track.id == trackId }
                    /* Index first, committed synchronously, files second:
                       process death after the commit cannot resurrect an
                       entry pointing at a deleted file. A failed commit
                       keeps entry and files untouched, so the track
                       still shows as downloaded and delete can retry. */
                    if (!saveIndex(updated, immediate = true)) {
                        Log.e(
                            "OfflineMusicManager",
                            "Could not save the download index while deleting $trackId"
                        )
                        return@withLock
                    }
                    setOfflineTracks(updated)
                    /* localUri is the document this download published and*/
                    /* recorded, so it is Kuro's to remove, including files*/
                    /* recorded by older versions under a plain display name.*/
                    deleteTargetUri(entry.localUri)
                    /* A stored thumbnail URI is not always a file Kuro*/
                    /* created: a track whose artwork already was a local*/
                    /* content/file URI keeps that URI, and deleting the*/
                    /* download must not delete the user's own document.*/
                    /* Only thumbnails inside the app-private thumb folder*/
                    /* are removed.*/
                    deleteOwnThumbnail(entry.localThumbnailUri)
                    runCatching {
                        File(
                            File(context.filesDir, "offline_thumbs"),
                            "${sanitizeIdForFilename(trackId)}.jpg"
                        ).delete()
                    }
                }
            }
            /* Deleting the last download under a retained tree
               makes its grant releasable. */
            pruneRetainedTreeGrants()
            releaseTrackEpoch(trackId, deleteToken)
            if (!superseded) {
                _downloadErrors.update { it - trackId }
            }
        }
    }

    /* Resolves where the audio bytes land for one download. The bytes are always*/
    /* staged first (a sibling SAF document named "<file>.part" or a local*/
    /* "<id>.<ext>.part" file) and only published under the final display name*/
    /* after the whole body arrived. That keeps a failed attempt from leaving a*/
    /* truncated file under the real name, and it keeps SAF providers from*/
    /* auto-renaming an existing file into "name (1).ext" duplicates.*/
    /* NOTE: this pass deliberately does not send Range requests. Resuming is*/
    /* only safe when the partial bytes provably come from the same itag, and*/
    /* the container extension is only known from the response headers, so a*/
    /* stale partial from a different quality would corrupt the audio. Partial*/
    /* files are therefore detected and dropped, never appended to.*/
    private fun openOutputTarget(
        customTreeUriStr: String?,
        displayFileName: String,
        mimeType: String,
        trackId: String,
        ext: String
    ): DownloadTarget? {
        if (!customTreeUriStr.isNullOrBlank()) {
            val created = runCatching {
                val treeUri = Uri.parse(customTreeUriStr)
                val parentDocUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri,
                    DocumentsContract.getTreeDocumentId(treeUri)
                )
                /* A unique staging name of a provable shape
                   ("<name>.<ext>.<nanoTime>.part"): orphan cleanup
                   sweeps exactly that shape when a killed process
                   left it behind, and never a user file that merely
                   ends in .part. Creation + registration run under
                   stagingLock so cleanup cannot observe the new
                   document before it is registered active. */
                val stagingName = "$displayFileName.${System.nanoTime()}.part"
                var createdStagingUri: Uri? = null
                synchronized(stagingLock) {
                    createdStagingUri = DocumentsContract.createDocument(
                        context.contentResolver,
                        parentDocUri,
                        mimeType,
                        stagingName
                    )
                    createdStagingUri?.let {
                        activeStagingTargets.add(it.toString())
                    }
                }
                val stagingDocUri = createdStagingUri
                    ?: return@runCatching null
                val stream = context.contentResolver.openOutputStream(stagingDocUri)
                if (stream == null) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, stagingDocUri) }
                    unregisterStagingTarget(stagingDocUri.toString())
                    return@runCatching null
                }
                DownloadTarget(
                    stream = stream,
                    stagingKey = stagingDocUri.toString(),
                    publish = {
                        /* Primitive F-e6a7677562: list -> choose -> rename
                           runs under safPublishLock so a concurrent Kuro
                           download cannot observe the same pre-publish
                           folder state and pick the same name. Combined
                           with the full-id display name, two downloads
                           can no longer target one document. (SAF has no
                           atomic no-replace rename, so an external actor
                           creating the exact chosen name between listing
                           and rename remains a provider-dependent
                           residual; Kuro-vs-Kuro is closed.)
                           Only a document whose URI is recorded in the
                           index for this very track may be deleted to free
                           its name. Anything else already in the folder --
                           a file the user put there, or another track's
                           download -- is left untouched and this download
                           publishes under an alternate name instead. */
                        synchronized(safPublishLock) {
                            val children = listChildDocuments(treeUri)
                            val publishName = when {
                                children == null -> {
                                    /* Child listing is unavailable, so absence of a*/
                                    /* same-named document cannot be proven and a*/
                                    /* rename could overwrite it. Publish under a*/
                                    /* unique name; the recorded previous file is*/
                                    /* still removed after the index update.
                                       nanoTime, not millis: two downloads in
                                       the same millisecond must not collide. */
                                    val base = displayFileName.removeSuffix(".$ext")
                                    "$base ${System.nanoTime()}.$ext"
                                }
                                else -> choosePublishName(children, displayFileName, ext, trackId)
                            }
                            val renamed = runCatching {
                                DocumentsContract.renameDocument(
                                    context.contentResolver,
                                    stagingDocUri,
                                    publishName
                                )
                            }.getOrNull()
                            (renamed ?: stagingDocUri).toString()
                        }
                    },
                    discard = {
                        runCatching { stream.close() }
                        runCatching {
                            DocumentsContract.deleteDocument(context.contentResolver, stagingDocUri)
                        }
                    }
                )
            }.getOrNull()
            if (created != null) return created
            /* Batch 4: the user picked this folder. Silently
               falling back to internal storage when it cannot be
               written (grant revoked, folder deleted, provider
               down) split the library across two places with no
               signal; the download now fails with the existing
               storage/folder-permission error instead, and the
               user can re-pick or reset the folder. */
            return null
        }

        val safeId = sanitizeIdForFilename(trackId)
        val dir = File(context.filesDir, "offline_music").apply { mkdirs() }
        val partFile = File(dir, "$safeId.$ext.part")
        val finalFile = File(dir, "$safeId.$ext")
        registerStagingTarget(partFile.absolutePath)
        if (partFile.exists() && partFile.length() > 0L) {
            Log.i("OfflineMusicManager", "Dropping stale partial file for $trackId before retry")
        }
        if (!partFile.delete() && partFile.exists()) {
            unregisterStagingTarget(partFile.absolutePath)
            return null
        }
        val stream = runCatching { partFile.outputStream() }.getOrNull()
            ?: run {
                unregisterStagingTarget(partFile.absolutePath)
                return null
            }
        return DownloadTarget(
            stream = stream,
            stagingKey = partFile.absolutePath,
            publish = {
                /* renameTo resolves to rename(2) on Android, which replaces the*/
                /* destination atomically, so an existing valid file is only*/
                /* swapped out once the new bytes are already complete on disk.*/
                val moved = partFile.renameTo(finalFile)
                if (!moved) {
                    val copied = runCatching {
                        partFile.copyTo(finalFile, overwrite = true)
                    }.isSuccess
                    partFile.delete()
                    if (copied) Uri.fromFile(finalFile).toString() else ""
                } else {
                    Uri.fromFile(finalFile).toString()
                }
            },
            discard = {
                runCatching { stream.close() }
                partFile.delete()
            }
        )
    }

    /* Lists the direct children of the picked tree root as display name to*/
    /* document URI. Returns null when the provider cannot list children, so*/
    /* callers can tell "no such document" apart from "cannot verify" and*/
    /* avoid a rename that might overwrite a file Kuro does not own.*/
    /* Run-3 #11: this runs under safPublishLock, so the cursor walk is
       row-capped and stops as soon as the cap is passed instead of
       materializing a huge or endless provider cursor. Over-cap is
       reported exactly like an unavailable listing (null), so publish
       falls back to a unique name and never deletes anything. The cap
       sits well above MAX_OFFLINE_TRACKS so a folder holding a full
       offline library still lists normally. */
    private fun listChildDocuments(treeUri: Uri): List<Pair<String, Uri>>? {
        return runCatching {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use<Cursor, List<Pair<String, Uri>>?> { cursor ->
                val children = ArrayList<Pair<String, Uri>>()
                var rowsExamined = 0
                while (cursor.moveToNext()) {
                    if (++rowsExamined > MAX_SAF_CHILD_ROWS) return@use null
                    val displayName = cursor.getString(1) ?: continue
                    val docId = cursor.getString(0) ?: continue
                    children.add(
                        displayName to DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    )
                }
                children
            }
        }.getOrNull()
    }

    /* Picks the name a staged download is published under. A name already*/
    /* taken by a document recorded for this track is freed by deleting that*/
    /* document (a re-download replacing its own file). A name taken by*/
    /* anything else is never freed by deletion; "name (2).ext", "name*/
    /* (3).ext", ... are tried instead, reusing an alternate name when it*/
    /* already belongs to this track so re-downloads stay on one file.*/
    private fun choosePublishName(
        children: List<Pair<String, Uri>>,
        displayFileName: String,
        ext: String,
        trackId: String
    ): String {
        val base = displayFileName.removeSuffix(".$ext")
        for (attempt in 1..MAX_PUBLISH_NAME_ATTEMPTS) {
            val candidate = if (attempt == 1) displayFileName else "$base ($attempt).$ext"
            val takenBy = children.filter { it.first == candidate }.map { it.second }
            if (takenBy.isEmpty()) return candidate
            if (takenBy.all { isRecordedForTrack(it, trackId) }) {
                takenBy.forEach { own ->
                    runCatching {
                        DocumentsContract.deleteDocument(context.contentResolver, own)
                    }
                }
                return candidate
            }
        }
        /* Every reasonable name is taken by files Kuro does not own. Keep*/
        /* the unique staged name rather than deleting anything.*/
        return "$displayFileName.${System.nanoTime()}.part"
    }

    /* True only when [documentUri] is the exact document recorded in the*/
    /* index for [trackId]. Document ids are compared as well as whole URIs*/
    /* so a download is still recognised after the same folder is picked*/
    /* again under a different tree grant. Downloads recorded by older*/
    /* versions under a plain "Artist - Title.ext" name match here too,*/
    /* because the recorded URI is what identifies them, not the name.*/
    private fun isRecordedForTrack(documentUri: Uri, trackId: String): Boolean {
        val recorded = offlineTrackById(trackId)
            ?.localUri
            ?: return false
        if (recorded == documentUri.toString()) return true
        if (!recorded.startsWith("content://")) return false
        return runCatching {
            val recordedUri = Uri.parse(recorded)
            recordedUri.authority == documentUri.authority &&
                DocumentsContract.getDocumentId(recordedUri) ==
                DocumentsContract.getDocumentId(documentUri)
        }.getOrDefault(false)
    }

    private class DownloadTarget(
        val stream: OutputStream,
        /* Registry key of the staged file/document; the download
           unregisters it when it settles (see stagingLock). */
        val stagingKey: String,
        val publish: () -> String,
        val discard: () -> Unit
    )

    /* Run-3 #33: the artist/title part of the SAF display filename.
       Path separators keep the historical "_" replacement; ISO control
       characters (including newline/carriage return/tab and the C1
       range), line/paragraph separators, and Unicode bidi formatting
       characters (embeddings/overrides U+202A-U+202E, isolates
       U+2066-U+2069, LRM/RLM U+200E/U+200F, ALM U+061C) are stripped,
       so a remote title cannot make the downloaded file render under a
       misleading name in the user's folder. Everything else is kept
       verbatim -- RTL letters, combining marks, ZWJ/ZWNJ (meaningful
       in Indic/Persian text and emoji sequences), and valid surrogate
       pairs -- while lone surrogates, which cannot render or encode
       cleanly, are dropped. Truncation never leaves a split surrogate
       pair at the cut. */
    private fun sanitizeDisplayName(raw: String, maxLength: Int): String {
        val out = StringBuilder(raw.length)
        var index = 0
        while (index < raw.length) {
            val ch = raw[index]
            when {
                ch.isHighSurrogate() -> {
                    if (index + 1 < raw.length && raw[index + 1].isLowSurrogate()) {
                        out.append(ch)
                        out.append(raw[index + 1])
                        index += 2
                    } else {
                        index++
                    }
                }
                ch.isLowSurrogate() -> index++
                ch in "\\/:*?\"<>|" -> {
                    out.append('_')
                    index++
                }
                ch.isISOControl() ||
                    ch.code in 0x202A..0x202E ||
                    ch.code in 0x2066..0x2069 ||
                    ch.code == 0x200E || ch.code == 0x200F ||
                    ch.code == 0x061C ||
                    ch.code == 0x2028 || ch.code == 0x2029 -> index++
                else -> {
                    out.append(ch)
                    index++
                }
            }
        }
        val truncated = out.toString().trim().take(maxLength).trim()
        return if (truncated.isNotEmpty() && truncated.last().isHighSurrogate()) {
            truncated.dropLast(1).trim()
        } else {
            truncated
        }
    }

    private fun sanitizeIdForFilename(rawId: String): String {
        val cleaned = rawId.replace(UNSAFE_FILENAME_CHARS, "_").take(80)
            .ifBlank { "track_${System.currentTimeMillis()}" }
        if (cleaned == rawId) return cleaned
        /* Sanitising/truncation changed the id (finding 34): without a
           distinguishing suffix, a crafted id like "abc.def" would map to
           the same file as the legitimate "abc_def" and a download could
           overwrite that track's audio/thumbnail. Append a SHA-256 prefix
           of the full original id; legitimate YouTube ids are unchanged,
           so existing download filenames keep working. */
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(rawId.toByteArray(Charsets.UTF_8))
        val suffix = digest.take(8).joinToString("") { "%02x".format(it) }
        return "${cleaned}_$suffix"
    }

    /* Bounded error history: a long session of failing batch
       downloads must not grow this map without limit. The newest
       MAX_DOWNLOAD_ERRORS failures are kept (a repeat failure
       refreshes its entry to newest); the UI only ever reads the
       entry for the track it is showing. */
    private fun recordDownloadError(trackId: String, message: String) {
        _downloadErrors.update { current ->
            val next = LinkedHashMap(current)
            next.remove(trackId)
            next[trackId] = message
            while (next.size > MAX_DOWNLOAD_ERRORS) {
                next.remove(next.keys.first())
            }
            next
        }
    }

    private fun failDownload(trackId: String, claimToken: Long, message: String) {
        recordDownloadError(trackId, message)
        clearProgress(trackId, claimToken)
    }

    /* Owner-checked: a settling job must never overwrite or clear the
       progress entry of a newer claim for the same track (possible after
       failDownload cleared the entry early and the user retried at once). */
    private fun updateProgress(trackId: String, claimToken: Long, value: Float) {
        synchronized(claimLock) {
            if (progressOwners[trackId] == claimToken) {
                _downloadProgress.value = _downloadProgress.value + (trackId to value)
            }
        }
    }

    private fun clearProgress(trackId: String, claimToken: Long) {
        synchronized(claimLock) {
            if (progressOwners[trackId] == claimToken) {
                progressOwners.remove(trackId)
                _downloadProgress.value = _downloadProgress.value - trackId
            }
        }
    }

    private fun loadIndex() {
        var raw: String? = null
        try {
            /* Safe getter + read inside the try: a poisoned key type
               used to throw here, leaving indexLoaded false forever
               so every download/delete mutation re-threw at
               ensureIndexLoadedLocked. */
            val rawValue = prefs.safeGetString(KEY_INDEX, "[]") ?: "[]"
            raw = rawValue
            /* Reviewer B L7 (run-2): the stored index is local, but a
               corrupt or crafted value (bad restore, hand-edited
               prefs) must not crash or exhaust memory at startup.
               org.json's parser recurses per nesting level, so a
               deeply nested index overflows the stack -- and
               StackOverflowError is an Error the catch below would
               miss -- while a flat flood of tiny values materializes
               as millions of DOM nodes. JsonGuard rejects over-deep
               nesting before parsing and JsonGuard's node scan bounds
               node count; an over-budget index takes the same
               corrupt-index path as a parse failure. Legitimate
               indexes are depth 3 with ~27 nodes per track (see
               MAX_INDEX_JSON_NODES). */
            if (JsonGuard.exceeds(rawValue, JsonGuard.MAX_JSON_DEPTH, MAX_INDEX_JSON_NODES)) {
                throw IllegalArgumentException("Offline index exceeds JSON budget")
            }
            val arr = JSONArray(rawValue)
            val list = ArrayList<OfflineTrack>(arr.length())
            val seenTrackIds = HashSet<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tObj = obj.optJSONObject("track") ?: continue
                val trackId = tObj.optString("id")
                /* Duplicate/blank ids from disk crash the keyed
                   downloads LazyColumn on every visit; first copy
                   wins (matching offlineTracksById), and an entry
                   with no local file is unusable. "null" is JSON
                   null coerced by optString, never a real id. */
                if (trackId.isBlank() || trackId == "null" ||
                    trackId.length > MAX_STORED_TRACK_ID_LENGTH ||
                    obj.optString("localUri").isBlank() ||
                    !seenTrackIds.add(trackId)
                ) {
                    continue
                }
                val storedThumb = obj.optString("localThumbnailUri", "").takeIf { it.isNotBlank() }
                val verifiedThumb = storedThumb?.takeIf { File(it.removePrefix("file://")).exists() }
                    ?: File(
                        File(context.filesDir, "offline_thumbs"),
                        "${sanitizeIdForFilename(trackId)}.jpg"
                    )
                        .takeIf { it.exists() && it.length() > 0L }
                        ?.let { Uri.fromFile(it).toString() }
                val rawThumb = tObj.optString("thumbnailUrl")
                list.add(
                    OfflineTrack(
                        track = Track(
                            id = trackId,
                            /* Reviewer B3 L2: a legacy signed googlevideo
                               URL stored by an older build is replaced by
                               the watch URL (or empty) on load, so it is
                               neither used nor re-persisted on save. The
                               downloaded file itself (localUri) is
                               untouched. */
                            url = sanitizedPersistedTrackUrl(
                                tObj.optString("url"), trackId
                            ),
                            title = tObj.optString("title"),
                            artist = tObj.optString("artist"),
                            thumbnailUrl = verifiedThumb ?: rawThumb,
                            durationSeconds = tObj.optLong("durationSeconds", 0L)
                        ),
                        localUri = obj.optString("localUri"),
                        qualityBadge = obj.optString("qualityBadge"),
                        mimeType = obj.optString("mimeType", "audio/mp4"),
                        fileSizeBytes = obj.optLong("fileSizeBytes", 0L),
                        downloadedAtMs = obj.optLong("downloadedAtMs", 0L),
                        localThumbnailUri = verifiedThumb
                    )
                )
            }
            setOfflineTracks(list)
        } catch (_: Exception) {
            raw?.let { quarantineCorruptIndex(it) }
        } catch (_: StackOverflowError) {
            /* Defense in depth (reviewer B L7): JsonGuard should
               already have rejected anything deep enough to overflow
               org.json's recursive parser, but if it ever happens the
               index is quarantined like any other corrupt value
               instead of crashing startup. */
            raw?.let { quarantineCorruptIndex(it) }
        } finally {
            /* Always: a load that failed any other way must not leave
               indexLoaded false and wedge every later mutation at
               ensureIndexLoadedLocked. The corrupt raw stays on disk
               (quarantined above) until a real mutation, which now
               builds on the empty in-memory index, replaces it. */
            indexLoaded = true
        }
    }

    /* Corrupt index (finding 13): quarantine the raw value under a
       backup key before any later saveIndex() overwrites it, so the
       downloaded-file index stays recoverable. The shared helper
       keeps two bounded slots, so a second, different corruption is
       not silently overwritten either.
       Reviewer B4 L2: the backup is permanent, so a legacy signed
       googlevideo URL inside the raw index is scrubbed out first
       (structure preserved for recovery); a backup written verbatim
       by an older build is scrubbed in place the next time this runs.
       Reviewer B5: that next quarantine may never come, so
       scrubExistingIndexBackup below also scrubs any pre-existing
       backup proactively at init. */
    private fun quarantineCorruptIndex(raw: String) {
        prefs.quarantineCorruptValue(
            KEY_INDEX_BACKUP, raw,
            scrub = ::scrubGoogleVideoUrlsForBackup, commit = true
        )
    }

    /* Reviewer B5: a backup written verbatim by an older build must
       not keep a signed googlevideo URL until some future corrupt
       index happens to quarantine again. Scrub the existing backup
       once at init, before loadIndex, under the same indexMutex
       the quarantine path runs under. Cheap: an absent backup is
       one getString, a present one is one scan, and prefs are
       written only when the value actually changed. */
    private fun scrubExistingIndexBackup() {
        prefs.scrubQuarantinedValues(
            KEY_INDEX_BACKUP,
            scrub = ::scrubGoogleVideoUrlsForBackup, commit = true
        )
    }

    /* Returns false when the snapshot could not be persisted, so
       critical callers (record/delete) can roll back instead of
       reporting success the disk does not agree with. */
    private fun saveIndex(list: List<OfflineTrack>, immediate: Boolean = false): Boolean {
        /* Never persist a snapshot taken before the disk index was
           read; callers ensure the load under indexMutex first, and
           this keeps a future caller from reintroducing the
           overwrite-the-library race. */
        if (!indexLoaded) return false
        val snapshot = ArrayList(list)
        return if (immediate) {
            /* Callers are already on an IO thread under indexMutex.
               commit = true: the old apply() here meant process death
               right after a reported success could lose the entry and
               orphan the published file (or resurrect a deleted one).
               This also supersedes any coalesced snapshot still
               waiting out its window. */
            indexWriter.writeNowSync(snapshot, commit = true)
        } else {
            indexWriter.schedule(snapshot)
            true
        }
    }

    private fun serializeIndex(list: List<OfflineTrack>): String {
        /* Run-3 #10 last-resort guard: never persist an index the
           load guard would quarantine. Throwing makes the coalesced
           writer skip this snapshot and keep the previous on-disk
           index; the recording cap keeps this unreachable in normal
           use, and a legacy index between the cap and this bound
           still serializes (and shrinks via deletes). */
        require(list.size <= MAX_SERIALIZABLE_OFFLINE_TRACKS) {
            "Offline index exceeds the loadable size budget"
        }
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().apply {
                put("track", JSONObject().apply {
                    put("id", item.track.id)
                    /* Reviewer B3 L2: never write a signed
                       googlevideo URL back to the index, even if an
                       in-memory track still carries one. */
                    put(
                        "url",
                        sanitizedPersistedTrackUrl(item.track.url, item.track.id)
                    )
                    put("title", item.track.title)
                    put("artist", item.track.artist)
                    put("thumbnailUrl", item.track.thumbnailUrl)
                    put("durationSeconds", item.track.durationSeconds)
                })
                put("localUri", item.localUri)
                put("qualityBadge", item.qualityBadge)
                put("mimeType", item.mimeType)
                put("fileSizeBytes", item.fileSizeBytes)
                put("downloadedAtMs", item.downloadedAtMs)
                if (!item.localThumbnailUri.isNullOrBlank()) {
                    put("localThumbnailUri", item.localThumbnailUri)
                }
            })
        }
        return arr.toString()
    }

    companion object {
        private const val PREF_NAME = "kuro_offline_music"
        private const val KEY_INDEX = "offline_index"
        private const val KEY_INDEX_BACKUP = "offline_index_corrupt_backup"
        /* Stored track id cap on load, mirroring PlaylistManager. */
        private const val MAX_STORED_TRACK_ID_LENGTH = 256
        private const val MAX_THUMBNAIL_BYTES = 5L * 1024 * 1024
        /* Plausibility floor for a complete audio body (see
           minAudioBytes in startDownload). */
        private const val MIN_AUDIO_BYTES = 8L * 1024
        private const val MIN_AUDIO_BYTES_PER_SECOND = 4L * 1024
        private const val MAX_MIN_BYTES_DURATION_SECONDS = 4L * 60 * 60
        private const val MAX_AUDIO_BYTES = 1024L * 1024 * 1024
        private const val MAX_PUBLISH_NAME_ATTEMPTS = 100
        /* Run-3 #10 download-count cap (see offlineIndexFullFor):
           4,000 entries at ~27 JSON nodes each is ~108,000 nodes,
           safely under the 125,000-node load budget below, with
           headroom for a future index field. */
        private const val MAX_OFFLINE_TRACKS = 4_000
        /* 4,600 entries x ~27 nodes + root array stays under
           MAX_INDEX_JSON_NODES; see serializeIndex. */
        private const val MAX_SERIALIZABLE_OFFLINE_TRACKS = 4_600
        /* Run-3 #11 SAF child-listing row cap (see
           listChildDocuments): above a full offline library in one
           folder, far below a cursor that could hang/OOM publish. */
        private const val MAX_SAF_CHILD_ROWS = 10_000
        /* Run-2 finding 15 overall download deadlines (see
           audioDownloadClient/thumbnailDownloadClient). */
        private const val MIN_AUDIO_CALL_TIMEOUT_SECONDS = 180L
        private const val MAX_AUDIO_CALL_TIMEOUT_SECONDS = 1_800L
        private const val THUMBNAIL_CALL_TIMEOUT_SECONDS = 30L
        /* Reviewer B L6 (run-2) overall stream-resolution deadline
           (see resolveStreamUrlWithDeadline). Resolution is normally a
           few InnerTube calls finishing in seconds; 90 s is generous
           for slow networks (and above KuroDownloader's 60 s per-call
           deadline, so one slow call usually fails on its own first)
           while keeping a batch permit's worst-case hold bounded. */
        private const val STREAM_RESOLUTION_TIMEOUT_MS = 90_000L
        /* Reviewer B L7 (run-2) offline-index JsonGuard node budget
           (see loadIndex): half the old structural-token budget
           (nodes run at roughly half the token count); at ~27 nodes
           per downloaded track this admits roughly 4,600 tracks. */
        private const val MAX_INDEX_JSON_NODES = 125_000
        /* Progress emissions during a transfer are spaced by this
           interval (the first chunk and the final 100% always emit),
           so a fast download does not churn the progress StateFlow
           and every collector recomposing from it. */
        private const val PROGRESS_EMIT_INTERVAL_MS = 500L
        /* Newest download failures retained; see recordDownloadError. */
        private const val MAX_DOWNLOAD_ERRORS = 100
        /* Hoisted: sanitizeIdForFilename runs per download, delete
           and index entry and must not recompile the pattern. */
        private val UNSAFE_FILENAME_CHARS = Regex("[^A-Za-z0-9_-]")
        /* Kuro's unique SAF staging name (see openOutputTarget):
           "<display name>.<ext>.<nanoTime>.part". Only names of
           exactly this shape are swept as orphans from the user's
           folder. */
        private val STAGING_NAME_PATTERN =
            Regex(""".+\.(?:webm|m4a)\.\d+\.part""")
        /* MP4-family leading box types (see audioMimeFromHeader). */
        private val MP4_BOX_TYPES = setOf("ftyp", "styp", "free", "skip", "mdat", "moov", "wide")

        @Volatile
        private var INSTANCE: OfflineMusicManager? = null

        fun getInstance(context: Context): OfflineMusicManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: OfflineMusicManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

/* Batch 4: foreground service shielding user-started offline
   downloads from Doze/LMK while the screen is off or the task is
   swiped away. Deliberately minimal -- no WorkManager redesign:
   OfflineMusicManager starts it on the first download claim and
   stops it when the last download settles, and this service only
   owns the ongoing notification. dataSync is the declared type
   (manifest + FOREGROUND_SERVICE_DATA_SYNC); Android 15 caps
   dataSync foreground time, after which the system stops this
   service and downloads continue unprotected rather than
   failing. Not exported: only Kuro starts it. */
class DownloadForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Downloads",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)
            ?.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val activeDownloads = runCatching {
            OfflineMusicManager.getInstance(this).downloadProgress.value.size
        }.getOrDefault(0)
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            this.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                if (activeDownloads > 1) {
                    "$activeDownloads downloads in progress"
                } else {
                    "Downloading offline music"
                }
            )
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    2,
                    openAppIntent,
                    PendingIntent.FLAG_IMMUTABLE or
                        PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        /* Pay the startForegroundService debt first, even when
           there turns out to be nothing to shield: stopSelf()
           alone does not discharge it. */
        runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            )
        }
        if (activeDownloads == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        /* Not sticky: if the process is killed the downloads are
           gone too; a sticky restart would only resurrect an
           empty notification. */
        return START_NOT_STICKY
    }

    companion object {
        private const val CHANNEL_ID = "kuro_download_channel"
        private const val NOTIFICATION_ID = 1002
    }
}

/* Coalescing snapshot writer (efficiency audit #13): bursts of mutations to
   one collection serialize and persist only the latest snapshot, once per
   [COALESCE_DELAY_MS] window measured from the first pending mutation, so
   staleness is bounded by the window instead of growing with the burst.
   Ordinary writes use apply(); commit is reserved for flush points the
   caller marks (logout / security clears).
   A generation counter guards ordering: writeNow/cancelPending bump it, so a
   delayed writer holding an older snapshot can never overwrite a newer
   immediate write (e.g. resurrect rows a logout clear just removed). */
private class CoalescedSnapshotWriter<T>(
    private val scope: CoroutineScope,
    private val serialize: (T) -> String,
    private val persist: (raw: String, commit: Boolean) -> Boolean
) {
    private val lock = Any()
    private var pending: T? = null
    private var job: Job? = null
    private var generation = 0L

    fun schedule(snapshot: T) {
        synchronized(lock) {
            pending = snapshot
            if (job?.isActive == true) return
            val gen = generation
            job = scope.launch {
                delay(COALESCE_DELAY_MS)
                val latest: T
                synchronized(lock) {
                    if (gen != generation) return@launch
                    latest = pending ?: return@launch
                    pending = null
                    job = null
                }
                writeIfCurrent(latest, gen, commit = false)
            }
        }
    }

    /* Immediate write on the caller's thread (callers are on IO), superseding
       any pending coalesced snapshot. */
    fun writeNowSync(snapshot: T, commit: Boolean): Boolean {
        val gen: Long
        synchronized(lock) {
            generation++
            gen = generation
            pending = null
            job?.cancel()
            job = null
        }
        return writeIfCurrent(snapshot, gen, commit)
    }

    /* Persist the pending snapshot now, if any, on the caller's thread.
       Committed: this is the last-download-settled flush point, whose
       whole purpose is surviving process death. */
    fun flushPendingSync(): Boolean {
        val snapshot: T
        val gen: Long
        synchronized(lock) {
            snapshot = pending ?: return true
            gen = generation
            pending = null
            job?.cancel()
            job = null
        }
        return writeIfCurrent(snapshot, gen, commit = true)
    }

    private fun writeIfCurrent(snapshot: T, gen: Long, commit: Boolean): Boolean {
        val raw = runCatching { serialize(snapshot) }.getOrNull() ?: return false
        synchronized(lock) {
            if (gen != generation) return false
            /* persist() under the lock keeps check-and-write atomic against
               a concurrent superseding write; apply() is a memory update
               plus a queued disk write, and commit() only happens on the
               rare flush paths. */
            return runCatching { persist(raw, commit) }.getOrDefault(false)
        }
    }

    companion object {
        private const val COALESCE_DELAY_MS = 500L
    }
}
