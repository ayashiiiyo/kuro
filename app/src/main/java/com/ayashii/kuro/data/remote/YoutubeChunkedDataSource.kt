package com.ayashii.kuro.data.remote

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import androidx.media3.datasource.TransferListener
import java.io.IOException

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
    /* Batch 2: a short chunk is not proof of EOF. Remember the total
       document size (Content-Range) and the body length the response
       headers actually promise for the open chunk. NOTE: for a
       bounded request DataSource.open() returns the requested
       length, not the actual body length, so headers are the only
       source of truth here. A short chunk stitches the next chunk;
       only zero progress / premature 416 surfaces as an IOException
       instead of a fake clean end-of-track. */
    private var documentSize = C.LENGTH_UNSET.toLong()
    private var chunkPromisedLength = C.LENGTH_UNSET.toLong()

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
        documentSize = C.LENGTH_UNSET.toLong()
        chunkPromisedLength = C.LENGTH_UNSET.toLong()

        openNextChunk()
        if (reachedEnd) {
            bytesLeftInRequest = 0L
            return 0L
        }

        /* Report the real remaining length (from Content-Range) so the extractor*/
        /* still knows the stream size, exactly like a single open-ended request.*/
        val total = documentSizeFromHeaders()
        val remainingFromTotal = if (total != C.LENGTH_UNSET.toLong() && total >= dataSpec.position) {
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
                val madeProgress = chunkBytesRead > 0L
                closeChunk()
                val atDocumentEnd = documentSize != C.LENGTH_UNSET.toLong() &&
                    nextPosition >= documentSize
                if (atDocumentEnd) {
                    reachedEnd = true
                    return C.RESULT_END_OF_INPUT
                }
                if (!madeProgress) {
                    /* Zero-progress chunk before the known/unknown
                       end: stitching would loop forever. Error out
                       so Media3 retry / error recovery runs. With
                       no document size and no bytes at all this is
                       also not a legitimate track end. */
                    throw IOException(
                        "Empty stream chunk at $nextPosition" +
                            " (documentSize=$documentSize)"
                    )
                }
                /* Short subset or cleanly truncated body with
                   progress: resume with the next chunk exactly at
                   nextPosition instead of faking end-of-track. */
                continue
            }
            if (read == 0) {
                throw IOException("Zero-byte stream read at $nextPosition")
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
        documentSize = C.LENGTH_UNSET.toLong()
        chunkPromisedLength = C.LENGTH_UNSET.toLong()
        upstream.close()
    }

    private fun openNextChunk() {
        val spec = baseSpec ?: return
        val len = if (bytesLeftInRequest == C.LENGTH_UNSET.toLong()) {
            chunkLength
        } else {
            minOf(chunkLength, bytesLeftInRequest)
        }
        if (len <= 0L) {
            reachedEnd = true
            return
        }
        val chunkSpec = spec.buildUpon()
            .setPosition(nextPosition)
            .setLength(len)
            .build()
        try {
            /* Return value deliberately unused: bounded requests
               report the requested length, not the actual body. */
            upstream.open(chunkSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode == 416) {
                /* A 416 response may carry Content-Range: bytes
                   */total; learn the total from it so even the
                   first chunk after a seek can be discriminated. */
                val totalFrom416 = documentSizeFrom416Headers(e.responseHeaders)
                if (totalFrom416 != C.LENGTH_UNSET.toLong()) {
                    documentSize = totalFrom416
                }
                if (documentSize != C.LENGTH_UNSET.toLong() &&
                    nextPosition < documentSize
                ) {
                    throw IOException(
                        "416 before end of stream at $nextPosition" +
                            " of $documentSize",
                        e
                    )
                }
                if (nextPosition == 0L &&
                    documentSize == C.LENGTH_UNSET.toLong()
                ) {
                    /* 416 at byte 0 with no total is an empty/broken
                       resource, not a legitimate track end. */
                    throw IOException("416 at start of stream", e)
                }
                /* At/after the known end, or no total known at all
                   (cannot be told apart from a seek past EOF):
                   clean end, documented tradeoff. */
                reachedEnd = true
                return
            }
            throw e
        }
        val headers = try {
            upstream.responseHeaders
        } catch (_: Throwable) {
            emptyMap()
        }
        val contentRange = headerValue(headers, "Content-Range")
        val total = HttpUtil.getDocumentSize(contentRange)
        if (total != C.LENGTH_UNSET.toLong()) documentSize = total
        /* Stitching bytes at the wrong offset would poison the
           write-through cache; a Content-Range that does not start
           where we asked is an error, never data. */
        val rangeStart = contentRangeStart(contentRange)
        if (rangeStart != C.LENGTH_UNSET.toLong() &&
            rangeStart != nextPosition
        ) {
            upstream.close()
            throw IOException(
                "Content-Range start $rangeStart != requested $nextPosition"
            )
        }
        val bodyLength = HttpUtil.getContentLength(
            headerValue(headers, "Content-Length"),
            contentRange
        )
        val responseCode = (upstream as? HttpDataSource)?.responseCode ?: -1
        chunkPromisedLength = when {
            bodyLength == C.LENGTH_UNSET.toLong() ->
                C.LENGTH_UNSET.toLong()
            responseCode == 200 -> {
                /* Range ignored: bodyLength is the whole document;
                   upstream skips to the requested position, so the
                   chunk promises only the remaining tail. */
                if (documentSize == C.LENGTH_UNSET.toLong()) {
                    documentSize = bodyLength
                }
                (bodyLength - nextPosition).coerceAtLeast(0L)
            }
            else -> bodyLength
        }
        chunkOpen = true
        chunkBytesLeft = if (chunkPromisedLength == C.LENGTH_UNSET.toLong()) {
            len
        } else {
            minOf(len, chunkPromisedLength)
        }
        chunkBytesRead = 0L
        if (chunkBytesLeft <= 0L) {
            closeChunk()
            if (documentSize != C.LENGTH_UNSET.toLong() &&
                nextPosition < documentSize
            ) {
                throw IOException(
                    "Empty stream chunk at $nextPosition of $documentSize"
                )
            }
            reachedEnd = true
        }
    }

    private fun headerValue(
        headers: Map<String, List<String>>,
        name: String
    ): String? = headers.entries
        .firstOrNull { it.key.equals(name, ignoreCase = true) }
        ?.value
        ?.firstOrNull()

    private fun contentRangeStart(contentRange: String?): Long {
        if (contentRange.isNullOrBlank()) return C.LENGTH_UNSET.toLong()
        val match = CONTENT_RANGE_START.find(contentRange)
            ?: return C.LENGTH_UNSET.toLong()
        return match.groupValues[1].toLongOrNull()
            ?: C.LENGTH_UNSET.toLong()
    }

    private fun documentSizeFrom416Headers(
        headers: Map<String, List<String>>
    ): Long {
        val value = headerValue(headers, "Content-Range")
            ?: return C.LENGTH_UNSET.toLong()
        val match = CONTENT_RANGE_TOTAL_ONLY.find(value)
            ?: return HttpUtil.getDocumentSize(value)
        return match.groupValues[1].toLongOrNull()
            ?: C.LENGTH_UNSET.toLong()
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
        private val CONTENT_RANGE_START =
            Regex("bytes\s+(\d+)-\d+/", RegexOption.IGNORE_CASE)
        private val CONTENT_RANGE_TOTAL_ONLY =
            Regex("bytes\s+\*/(\d+)", RegexOption.IGNORE_CASE)
    }
}
