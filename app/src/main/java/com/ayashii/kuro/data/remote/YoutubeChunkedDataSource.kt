package com.ayashii.kuro.data.remote

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import androidx.media3.datasource.TransferListener

/**
 * googlevideo throttles open-ended requests (`Range: bytes=N-`) after an initial
 * burst, which is why a track buffers slowly until you seek (a seek opens a fresh
 * connection, which gets a new burst). Bounded range requests are not throttled,
 * so this wrapper turns every open-ended read into a sequence of fixed-size chunks
 * and stitches them back together so the player above never notices.
 *
 * Non-googlevideo URIs (local files, other hosts) pass straight through.
 */
@UnstableApi
class YoutubeChunkedDataSource(
    private val upstream: DataSource,
    private val chunkLength: Long = DEFAULT_CHUNK_LENGTH
) : DataSource {

    private var chunked = false
    private var baseSpec: DataSpec? = null
    private var openedUri: Uri? = null
    private var nextPosition = 0L
    private var bytesLeftInRequest = C.LENGTH_UNSET.toLong()
    private var chunkBytesLeft = 0L
    private var chunkBytesRead = 0L
    private var chunkOpen = false
    private var reachedEnd = false

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        openedUri = dataSpec.uri
        chunked = shouldChunk(dataSpec.uri)
        if (!chunked) return upstream.open(dataSpec)

        baseSpec = dataSpec
        nextPosition = dataSpec.position
        bytesLeftInRequest = dataSpec.length
        reachedEnd = false
        chunkOpen = false

        openNextChunk()
        if (reachedEnd) {
            bytesLeftInRequest = 0L
            return 0L
        }

        /* Report the real remaining length (from Content-Range) so the extractor*/
        /* still knows the stream size, exactly like a single open-ended request.*/
        val total = documentSizeFromHeaders()
        val remainingFromTotal = if (total != C.LENGTH_UNSET.toLong() && total > dataSpec.position) {
            total - dataSpec.position
        } else {
            C.LENGTH_UNSET.toLong()
        }
        val reported = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() && remainingFromTotal != C.LENGTH_UNSET.toLong() ->
                minOf(dataSpec.length, remainingFromTotal)
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            else -> remainingFromTotal
        }
        bytesLeftInRequest = reported
        return reported
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!chunked) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        while (true) {
            if (reachedEnd) return C.RESULT_END_OF_INPUT
            if (bytesLeftInRequest == 0L) return C.RESULT_END_OF_INPUT
            if (!chunkOpen) {
                openNextChunk()
                continue
            }
            val toRead = minOf(length.toLong(), chunkBytesLeft).toInt()
            val read = upstream.read(buffer, offset, toRead)
            if (read == C.RESULT_END_OF_INPUT) {
                /* Server ended the chunk before we got everything we asked for:*/
                /* that is the real end of the file.*/
                val fileEnded = chunkBytesLeft > 0L || chunkBytesRead == 0L
                closeChunk()
                if (fileEnded) {
                    reachedEnd = true
                    return C.RESULT_END_OF_INPUT
                }
                continue
            }
            nextPosition += read
            chunkBytesLeft -= read
            chunkBytesRead += read
            if (bytesLeftInRequest != C.LENGTH_UNSET.toLong()) bytesLeftInRequest -= read
            if (chunkBytesLeft <= 0L) closeChunk()
            return read
        }
    }

    override fun getUri(): Uri? = if (chunkOpen) upstream.uri else openedUri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        chunkOpen = false
        baseSpec = null
        upstream.close()
    }

    private fun openNextChunk() {
        val spec = baseSpec ?: return
        val len = if (bytesLeftInRequest == C.LENGTH_UNSET.toLong()) {
            chunkLength
        } else {
            minOf(chunkLength, bytesLeftInRequest)
        }
        val chunkSpec = spec.buildUpon()
            .setPosition(nextPosition)
            .setLength(len)
            .build()
        try {
            upstream.open(chunkSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            /* 416 = we asked for a range starting at/after EOF: stream is finished.*/
            if (e.responseCode == 416) {
                reachedEnd = true
                return
            }
            throw e
        }
        chunkOpen = true
        chunkBytesLeft = len
        chunkBytesRead = 0L
    }

    private fun closeChunk() {
        if (chunkOpen) {
            upstream.close()
            chunkOpen = false
        }
    }

    private fun documentSizeFromHeaders(): Long {
        val headers = try { upstream.responseHeaders } catch (_: Throwable) { return C.LENGTH_UNSET.toLong() }
        val value = headers.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
        return HttpUtil.getDocumentSize(value)
    }

    private fun shouldChunk(uri: Uri): Boolean {
        val host = uri.host.orEmpty()
        val path = uri.path.orEmpty()
        return host.contains("googlevideo.com") && path.contains("videoplayback")
    }

    companion object {
        /* Same size yt-dlp uses for its documented throttling bypass.*/
        const val DEFAULT_CHUNK_LENGTH = 10L * 1024L * 1024L
    }
}
