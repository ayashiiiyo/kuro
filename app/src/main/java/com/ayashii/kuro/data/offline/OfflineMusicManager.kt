package com.ayashii.kuro.data.offline

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.remote.HttpClientProvider
import com.ayashii.kuro.data.remote.MusicRepository
import com.ayashii.kuro.data.settings.AudioSubQuality
import com.ayashii.kuro.data.settings.SettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream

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

    private val _offlineTracks = MutableStateFlow<List<OfflineTrack>>(emptyList())
    val offlineTracks: StateFlow<List<OfflineTrack>> = _offlineTracks.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, Float>> = _downloadProgress.asStateFlow()

    /* Last failure reason per track id. An entry appears as soon as a download*/
    /* fails (missing stream URL, HTTP error code, unwritable target, transport*/
    /* exception) and disappears when that track is downloaded again or when a*/
    /* retry succeeds, so the UI can surface a concrete message instead of a*/
    /* silently vanishing progress row.*/
    private val _downloadErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val downloadErrors: StateFlow<Map<String, String>> = _downloadErrors.asStateFlow()

    init {
        scope.launch {
            indexMutex.withLock {
                loadIndex()
            }
        }
    }

    fun isDownloaded(trackId: String): Boolean {
        return getLocalAudioUri(trackId) != null
    }

    fun getLocalAudioInfo(trackId: String): Pair<String, String>? {
        val entry = _offlineTracks.value.firstOrNull { it.track.id == trackId } ?: return null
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
        val entry = _offlineTracks.value.firstOrNull { it.track.id == trackId }
        val stored = entry?.localThumbnailUri
        if (!stored.isNullOrBlank()) {
            val file = File(stored.removePrefix("file://"))
            if (file.exists() && file.length() > 0L) return stored
        }
        val fallbackFile = File(File(context.filesDir, "offline_thumbs"), "$trackId.jpg")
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
        return runCatching {
            val safeId = sanitizeIdForFilename(track.id)
            val thumbDir = File(context.filesDir, "offline_thumbs").apply { mkdirs() }
            val thumbFile = File(thumbDir, "$safeId.jpg")
            val tempFile = File(thumbDir, "$safeId.jpg.tmp")
            val req = Request.Builder()
                .url(remoteUrl)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
                )
                .build()
            HttpClientProvider.client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                val body = resp.body ?: return@runCatching null
                /* Stream to disk instead of loading the whole image into RAM.*/
                val bytesWritten = body.byteStream().use { input ->
                    tempFile.outputStream().use { out -> input.copyTo(out) }
                }
                if (bytesWritten <= 0L) {
                    tempFile.delete()
                    return@runCatching null
                }
                if (thumbFile.exists()) thumbFile.delete()
                if (!tempFile.renameTo(thumbFile)) {
                    tempFile.copyTo(thumbFile, overwrite = true)
                    tempFile.delete()
                }
                Uri.fromFile(thumbFile).toString()
            }
        }.getOrNull()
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

    fun downloadTrack(
        track: Track,
        subQuality: AudioSubQuality = SettingsManager.getInstance().downloadSubQuality.value
    ) {
        var alreadyRunning = false
        _downloadProgress.update { current ->
            if (current.containsKey(track.id)) {
                alreadyRunning = true
                current
            } else {
                current + (track.id to 0.02f)
            }
        }
        if (alreadyRunning) return
        _downloadErrors.update { it - track.id }

        scope.launch {
            var outputTarget: DownloadTarget? = null
            var completed = false
            try {
                val repo = MusicRepository.getInstance()
                val streamUrl = repo.getAudioStreamUrl(
                    url = track.url,
                    quality = subQuality.parent,
                    subQualityOverride = subQuality
                )
                if (streamUrl.isNullOrBlank()) {
                    failDownload(track.id, "Stream URL unavailable for this track")
                    return@launch
                }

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

                HttpClientProvider.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        failDownload(track.id, "Server returned HTTP ${resp.code}")
                        return@launch
                    }
                    val contentTypeHeader = resp.header("Content-Type")?.substringBefore(";")?.trim()?.lowercase()
                    if (!contentTypeHeader.isNullOrBlank() && contentTypeHeader.startsWith("audio/")) {
                        resolvedMimeType = contentTypeHeader
                    }
                    val isWebm = resolvedMimeType.contains("webm") || resolvedMimeType.contains("opus")
                    val ext = if (isWebm) "webm" else "m4a"
                    val safeName = "${track.artist} - ${track.title}"
                        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        .trim()
                        .take(80)
                        .ifBlank { track.id }
                    val fileName = "$safeName.$ext"

                    val body = resp.body ?: run {
                        failDownload(track.id, "Empty response body")
                        return@launch
                    }
                    val contentLength = body.contentLength()
                    val target = openOutputTarget(customTreeUri, fileName, resolvedMimeType, track.id, ext)
                    if (target == null) {
                        failDownload(track.id, "Could not create the download file (storage or folder permission)")
                        return@launch
                    }
                    outputTarget = target
                    target.stream.use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(16 * 1024)
                            var read: Int
                            var lastEmittedProgress = 0.02f
                            var lastEmitTimeMs = android.os.SystemClock.elapsedRealtime()
                            while (input.read(buf).also { read = it } != -1) {
                                out.write(buf, 0, read)
                                totalBytes += read
                                if (contentLength > 0) {
                                    val pct = (totalBytes.toFloat() / contentLength.toFloat()).coerceIn(0.05f, 0.96f)
                                    val nowMs = android.os.SystemClock.elapsedRealtime()
                                    if (pct - lastEmittedProgress >= 0.02f || nowMs - lastEmitTimeMs >= 200L) {
                                        lastEmittedProgress = pct
                                        lastEmitTimeMs = nowMs
                                        updateProgress(track.id, pct)
                                    }
                                }
                            }
                            out.flush()
                        }
                    }
                    if (contentLength > 0L && totalBytes < contentLength) {
                        throw java.io.IOException("Incomplete download ($totalBytes of $contentLength bytes)")
                    }
                }
                if (totalBytes <= 0L) {
                    failDownload(track.id, "Server sent no audio data")
                    return@launch
                }
                val publishedUri = outputTarget?.publish()
                if (publishedUri.isNullOrBlank()) {
                    failDownload(track.id, "Downloaded file could not be stored")
                    return@launch
                }
                val finalUri = publishedUri
                val localThumbUri = downloadLocalThumbnail(track)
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
                indexMutex.withLock {
                    previousUri = _offlineTracks.value.firstOrNull { it.track.id == track.id }?.localUri
                    val updated = _offlineTracks.value.filterNot { it.track.id == track.id }.toMutableList().apply {
                        add(0, offlineItem)
                    }
                    _offlineTracks.value = updated
                    saveIndex(updated)
                }
                if (!previousUri.isNullOrBlank() && previousUri != finalUri) {
                    deleteTargetUri(previousUri)
                }
                completed = true
                _downloadErrors.update { it - track.id }
            } catch (e: Exception) {
                Log.e("OfflineMusicManager", "Download failed for ${track.title}: ${e.message}", e)
                failDownload(track.id, e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
            } finally {
                if (!completed) {
                    /* Drop the staged .part blob so a failed attempt leaves no*/
                    /* truncated file behind under either name.*/
                    outputTarget?.discard()
                }
                clearProgress(track.id)
            }
        }
    }

    fun deleteOfflineTrack(trackId: String) {
        scope.launch {
            indexMutex.withLock {
                val entry = _offlineTracks.value.firstOrNull { it.track.id == trackId }
                if (entry != null) {
                    deleteTargetUri(entry.localUri)
                    deleteTargetUri(entry.localThumbnailUri)
                    runCatching {
                        File(File(context.filesDir, "offline_thumbs"), "$trackId.jpg").delete()
                    }
                    val updated = _offlineTracks.value.filterNot { it.track.id == trackId }
                    _offlineTracks.value = updated
                    saveIndex(updated)
                }
            }
            _downloadErrors.update { it - trackId }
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
                val stagingName = "$displayFileName.part"
                findChildDocument(treeUri, stagingName)?.let { stale ->
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, stale) }
                }
                val stagingDocUri = DocumentsContract.createDocument(
                    context.contentResolver,
                    parentDocUri,
                    mimeType,
                    stagingName
                ) ?: return@runCatching null
                val stream = context.contentResolver.openOutputStream(stagingDocUri)
                if (stream == null) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, stagingDocUri) }
                    return@runCatching null
                }
                DownloadTarget(
                    stream = stream,
                    publish = {
                        val existing = findChildDocument(treeUri, displayFileName)
                        val ownedByOtherTrack = existing != null &&
                            _offlineTracks.value.any { it.track.id != trackId && it.localUri == existing.toString() }
                        /* Never delete a document another offline entry points*/
                        /* at, so in that case publish under the uniquely named*/
                        /* staged file instead of colliding with it.*/
                        val publishName = if (existing != null && ownedByOtherTrack) {
                            stagingName
                        } else {
                            if (existing != null) {
                                runCatching {
                                    DocumentsContract.deleteDocument(context.contentResolver, existing)
                                }
                            }
                            displayFileName
                        }
                        /* A provider may rename to "name (1).ext" when the old*/
                        /* row is still pending deletion; deleting first keeps*/
                        /* that duplicate from being created at all.*/
                        val renamed = runCatching {
                            DocumentsContract.renameDocument(
                                context.contentResolver,
                                stagingDocUri,
                                publishName
                            )
                        }.getOrNull()
                        (renamed ?: stagingDocUri).toString()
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
        }

        val safeId = sanitizeIdForFilename(trackId)
        val dir = File(context.filesDir, "offline_music").apply { mkdirs() }
        val partFile = File(dir, "$safeId.$ext.part")
        val finalFile = File(dir, "$safeId.$ext")
        if (partFile.exists() && partFile.length() > 0L) {
            Log.i("OfflineMusicManager", "Dropping stale partial file for $trackId before retry")
        }
        if (!partFile.delete() && partFile.exists()) return null
        val stream = runCatching { partFile.outputStream() }.getOrNull() ?: return null
        return DownloadTarget(
            stream = stream,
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

    /* Looks up a direct child of the picked tree root by display name. SAF*/
    /* providers are allowed to answer with several rows or none, and a provider*/
    /* that does not implement child listing throws, so every failure degrades to*/
    /* "no such document" rather than aborting the download.*/
    private fun findChildDocument(treeUri: Uri, displayName: String): Uri? {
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
            )?.use { cursor ->
                var found: Uri? = null
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) != displayName) continue
                    val docId = cursor.getString(0) ?: continue
                    found = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                    break
                }
                found
            }
        }.getOrNull()
    }

    private class DownloadTarget(
        val stream: OutputStream,
        val publish: () -> String,
        val discard: () -> Unit
    )

    private fun sanitizeIdForFilename(rawId: String): String {
        val cleaned = rawId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)
        return cleaned.ifBlank { "track_${System.currentTimeMillis()}" }
    }

    private fun failDownload(trackId: String, message: String) {
        _downloadErrors.update { it + (trackId to message) }
        clearProgress(trackId)
    }

    private fun updateProgress(trackId: String, value: Float) {
        _downloadProgress.update { it + (trackId to value) }
    }

    private fun clearProgress(trackId: String) {
        _downloadProgress.update { it - trackId }
    }

    private fun loadIndex() {
        runCatching {
            val raw = prefs.getString(KEY_INDEX, "[]") ?: "[]"
            val arr = JSONArray(raw)
            val list = ArrayList<OfflineTrack>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tObj = obj.optJSONObject("track") ?: continue
                val trackId = tObj.optString("id")
                val storedThumb = obj.optString("localThumbnailUri", "").takeIf { it.isNotBlank() }
                val verifiedThumb = storedThumb?.takeIf { File(it.removePrefix("file://")).exists() }
                    ?: File(File(context.filesDir, "offline_thumbs"), "$trackId.jpg")
                        .takeIf { it.exists() && it.length() > 0L }
                        ?.let { Uri.fromFile(it).toString() }
                val rawThumb = tObj.optString("thumbnailUrl")
                list.add(
                    OfflineTrack(
                        track = Track(
                            id = trackId,
                            url = tObj.optString("url"),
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
            _offlineTracks.value = list
        }
    }

    private fun saveIndex(list: List<OfflineTrack>) {
        runCatching {
            val arr = JSONArray()
            for (item in list) {
                arr.put(JSONObject().apply {
                    put("track", JSONObject().apply {
                        put("id", item.track.id)
                        put("url", item.track.url)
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
            prefs.edit().putString(KEY_INDEX, arr.toString()).apply()
        }
    }

    companion object {
        private const val PREF_NAME = "kuro_offline_music"
        private const val KEY_INDEX = "offline_index"

        @Volatile
        private var INSTANCE: OfflineMusicManager? = null

        fun getInstance(context: Context): OfflineMusicManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: OfflineMusicManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
