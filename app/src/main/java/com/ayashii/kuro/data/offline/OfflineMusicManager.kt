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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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

    /* Batch downloads (e.g. a 25-track mix) share this gate so at most two
       tracks resolve + transfer at once instead of 25 competing with
       playback for CPU and bandwidth (efficiency audit #6). Single-track
       downloads bypass the gate entirely, so their behaviour is unchanged.
       Queued batch tracks keep their progress entry while waiting, which is
       also what the batch UI watches to know the batch is still running. */
    private val batchDownloadSemaphore = Semaphore(permits = 2)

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
            }
        }
    )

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
                if (body.contentLength() > MAX_THUMBNAIL_BYTES) return@runCatching null
                /* Stream to disk instead of loading the whole image into RAM,
                   counting bytes so an endless/oversized artwork body cannot
                   fill storage (finding 12). A 512px thumbnail is far below
                   the cap. */
                var bytesWritten = 0L
                var oversized = false
                body.byteStream().use { input ->
                    tempFile.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buf)
                            if (read == -1) break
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

    fun downloadTrack(
        track: Track,
        subQuality: AudioSubQuality = SettingsManager.getInstance().downloadSubQuality.value
    ) {
        startDownload(track, subQuality, gate = null)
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

    private fun startDownload(track: Track, subQuality: AudioSubQuality, gate: Semaphore?) {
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
            /* acquire() is cancellable: a job cancelled while queued behind
               the batch gate never starts resolving or transferring, and its
               progress entry is dropped by the catch below. The permit is
               released in the finally that wraps the whole download body, so
               every return@launch path frees it. */
            try {
                gate?.acquire()
            } catch (e: CancellationException) {
                clearProgress(track.id)
                throw e
            }
            try {
            var outputTarget: DownloadTarget? = null
            var completed = false
            try {
                val repo = MusicRepository.getInstance(context)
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
                    val safeId = sanitizeIdForFilename(track.id)
                    val safeName = "${track.artist} - ${track.title}"
                        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                        .trim()
                        .take(64)
                        .trim()
                        .ifBlank { safeId }
                    /* The track id suffix keeps two different tracks with the*/
                    /* same artist/title from colliding in a user-picked SAF*/
                    /* folder, where a name clash must never be resolved by*/
                    /* deleting the document that was already there.*/
                    val fileName = "$safeName [${safeId.take(32)}].$ext"

                    val body = resp.body ?: run {
                        failDownload(track.id, "Empty response body")
                        return@launch
                    }
                    val contentLength = body.contentLength()
                    /* Size cap (finding 12): 64 KiB/s is twice the highest
                       offered bitrate (256 kbps), with a 16 MB floor for
                       short tracks and a 1 GB absolute ceiling so a bogus
                       duration cannot raise the cap without bound. Unknown
                       duration gets 256 MB (~2.2 h at 256 kbps). */
                    val maxAudioBytes = if (track.durationSeconds > 0) {
                        minOf(
                            MAX_AUDIO_BYTES,
                            maxOf(16L * 1024 * 1024, track.durationSeconds * 64L * 1024)
                        )
                    } else {
                        256L * 1024 * 1024
                    }
                    if (contentLength > maxAudioBytes) {
                        failDownload(track.id, "Download exceeds the size limit for this track")
                        return@launch
                    }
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
                    /* Flush point: when this is the last active download
                       (queued batch tracks still hold progress entries, so
                       they count as active), persist the index now rather
                       than after the coalescing window, so a finished
                       download is never lost to process death. Mid-batch
                       completions coalesce into one later write. */
                    val isLastActiveDownload =
                        _downloadProgress.value.keys.all { it == track.id }
                    saveIndex(updated, immediate = isLastActiveDownload)
                }
                if (!previousUri.isNullOrBlank() && previousUri != finalUri) {
                    deleteTargetUri(previousUri)
                }
                completed = true
                _downloadErrors.update { it - track.id }
            } catch (e: CancellationException) {
                /* Not a failure: the finally below discards the staged file
                   and clears progress, then cancellation propagates. */
                throw e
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
        scope.launch {
            indexMutex.withLock {
                val entry = _offlineTracks.value.firstOrNull { it.track.id == trackId }
                if (entry != null) {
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
                    val updated = _offlineTracks.value.filterNot { it.track.id == trackId }
                    _offlineTracks.value = updated
                    /* Flush point: the file is already deleted, so the index
                       must not keep pointing at it across process death. */
                    saveIndex(updated, immediate = true)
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
                /* A unique staging name means a leftover ".part" document is*/
                /* never deleted on suspicion: it is not recorded in the index,*/
                /* so Kuro cannot prove it created it, and it may be a file the*/
                /* user placed in this folder themselves.*/
                val stagingName = "$displayFileName.${System.nanoTime()}.part"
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
                        /* Only a document whose URI is recorded in the index*/
                        /* for this very track may be deleted to free its name.*/
                        /* Anything else already in the folder -- a file the*/
                        /* user put there, or another track's download -- is*/
                        /* left untouched and this download publishes under an*/
                        /* alternate name instead.*/
                        val children = listChildDocuments(treeUri)
                        val publishName = when {
                            children == null -> {
                                /* Child listing is unavailable, so absence of a*/
                                /* same-named document cannot be proven and a*/
                                /* rename could overwrite it. Publish under a*/
                                /* unique name; the recorded previous file is*/
                                /* still removed after the index update.*/
                                val base = displayFileName.removeSuffix(".$ext")
                                "$base ${System.currentTimeMillis()}.$ext"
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

    /* Lists the direct children of the picked tree root as display name to*/
    /* document URI. Returns null when the provider cannot list children, so*/
    /* callers can tell "no such document" apart from "cannot verify" and*/
    /* avoid a rename that might overwrite a file Kuro does not own.*/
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
            )?.use { cursor ->
                val children = ArrayList<Pair<String, Uri>>()
                while (cursor.moveToNext()) {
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
        val recorded = _offlineTracks.value
            .firstOrNull { it.track.id == trackId }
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
        val publish: () -> String,
        val discard: () -> Unit
    )

    private fun sanitizeIdForFilename(rawId: String): String {
        val cleaned = rawId.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)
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
        val raw = prefs.getString(KEY_INDEX, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            val list = ArrayList<OfflineTrack>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val tObj = obj.optJSONObject("track") ?: continue
                val trackId = tObj.optString("id")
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
        } catch (_: Exception) {
            /* Corrupt index (finding 13): quarantine the raw value under a
               backup key before any later saveIndex() overwrites it, so the
               downloaded-file index stays recoverable. Only the first
               corrupt copy is kept. */
            runCatching {
                if (!prefs.contains(KEY_INDEX_BACKUP)) {
                    prefs.edit().putString(KEY_INDEX_BACKUP, raw).apply()
                }
            }
        }
    }

    private fun saveIndex(list: List<OfflineTrack>, immediate: Boolean = false) {
        val snapshot = ArrayList(list)
        if (immediate) {
            /* Callers are already on an IO thread under indexMutex, so write
               synchronously exactly as before; this also supersedes any
               coalesced snapshot still waiting out its window. */
            indexWriter.writeNowSync(snapshot, commit = false)
        } else {
            indexWriter.schedule(snapshot)
        }
    }

    private fun serializeIndex(list: List<OfflineTrack>): String {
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
        return arr.toString()
    }

    companion object {
        private const val PREF_NAME = "kuro_offline_music"
        private const val KEY_INDEX = "offline_index"
        private const val KEY_INDEX_BACKUP = "offline_index_corrupt_backup"
        private const val MAX_THUMBNAIL_BYTES = 5L * 1024 * 1024
        private const val MAX_AUDIO_BYTES = 1024L * 1024 * 1024
        private const val MAX_PUBLISH_NAME_ATTEMPTS = 100

        @Volatile
        private var INSTANCE: OfflineMusicManager? = null

        fun getInstance(context: Context): OfflineMusicManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: OfflineMusicManager(context.applicationContext).also { INSTANCE = it }
            }
        }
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
    private val persist: (raw: String, commit: Boolean) -> Unit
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
    fun writeNowSync(snapshot: T, commit: Boolean) {
        val gen: Long
        synchronized(lock) {
            generation++
            gen = generation
            pending = null
            job?.cancel()
            job = null
        }
        writeIfCurrent(snapshot, gen, commit)
    }

    /* Persist the pending snapshot now, if any, on the caller's thread. */
    fun flushPendingSync() {
        val snapshot: T
        val gen: Long
        synchronized(lock) {
            snapshot = pending ?: return
            gen = generation
            pending = null
            job?.cancel()
            job = null
        }
        writeIfCurrent(snapshot, gen, commit = false)
    }

    private fun writeIfCurrent(snapshot: T, gen: Long, commit: Boolean) {
        val raw = runCatching { serialize(snapshot) }.getOrNull() ?: return
        synchronized(lock) {
            if (gen != generation) return
            /* persist() under the lock keeps check-and-write atomic against
               a concurrent superseding write; apply() is a memory update
               plus a queued disk write, and commit() only happens on the
               rare flush paths. */
            runCatching { persist(raw, commit) }
        }
    }

    companion object {
        private const val COALESCE_DELAY_MS = 500L
    }
}
