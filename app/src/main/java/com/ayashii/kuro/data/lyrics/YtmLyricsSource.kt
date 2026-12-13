package com.ayashii.kuro.data.lyrics

import com.ayashii.kuro.data.remote.HttpClientProvider
import com.ayashii.kuro.data.remote.executeCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

sealed interface YtmLyricsOutcome {
    data class Found(val data: LyricsData) : YtmLyricsOutcome
    object NotFound : YtmLyricsOutcome
    object Unavailable : YtmLyricsOutcome
}

/* Self-contained YouTube Music internal lyrics source (unsynced plain text).
   Layer 3 of the hybrid fallback chain: Liriqo (synced) -> LRCLIB (synced/plain)
   -> YTM internal (plain). Best-effort only: every failure resolves to a
   terminal outcome, no exception ever escapes into the caller's pipeline.
   Deliberately duplicates the minimal innertube client constants instead of
   reaching into MusicRepository's private members.*/
object YtmLyricsSource {

    private const val YTM_ORIGIN = "https://music.youtube.com"
    private const val YTM_CLIENT_NAME = "WEB_REMIX"
    private const val YTM_CLIENT_VERSION = "1.20260401.01.00"
    private const val YTM_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
    private const val MPLYT_PREFIX = "MPLYt"
    /* Body/depth bounds (finding 11, primitive 10): /next payloads are the
       largest legitimate responses here, hence 8 MB; real Innertube JSON
       nests a few dozen levels, far below the depth cap. */
    private const val MAX_RESPONSE_BYTES = 8L * 1024L * 1024L
    private const val MAX_JSON_DEPTH = 128

    private val VISITOR_DATA_REGEX = Regex("\"VISITOR_DATA\"\\s*:\\s*\"([^\"]+)\"")

    @Volatile
    private var cachedVisitorData: String? = null

    suspend fun fetchUnsyncedLyrics(
        videoId: String,
        title: String,
        artist: String
    ): YtmLyricsOutcome = withContext(Dispatchers.IO) {
        if (videoId.isBlank()) return@withContext YtmLyricsOutcome.NotFound
        try {
            val browseId = resolveLyricsBrowseId(videoId)
                ?: return@withContext YtmLyricsOutcome.NotFound
            val plainText = fetchPlainLyricsText(browseId)
                ?: return@withContext YtmLyricsOutcome.NotFound
            val rawLines = plainText.lineSequence()
                .map { it.trim().take(LrcParser.MAX_LYRIC_TEXT_LENGTH) }
                .filter { it.isNotEmpty() && !isNonLyricFooter(it) }
                .take(LrcParser.MAX_LYRIC_LINES)
                .toList()
            if (rawLines.isEmpty()) return@withContext YtmLyricsOutcome.NotFound
            YtmLyricsOutcome.Found(
                LyricsData(
                    trackId = videoId,
                    title = title,
                    artist = artist,
                    lines = rawLines.map { LyricLine(timeMs = 0L, text = it) },
                    isSynced = false
                )
            )
        } catch (e: CancellationException) {
            /* Provider timeout / track skip must stop the calls. */
            throw e
        } catch (_: StackOverflowError) {
            /* Deeply nested server JSON must not crash the app (primitive 10). */
            YtmLyricsOutcome.Unavailable
        } catch (_: Exception) {
            YtmLyricsOutcome.Unavailable
        }
    }

    /* POST /next for the playing videoId, then locate the lyrics menu entry of
       that exact video. The MPLYt browseId is looked up with two targeted rules
       (queue renderer carrying the videoId, or responsive list item whose
       watchEndpoint matches) before falling back to a defensive whole-tree walk,
       so lyrics menus of OTHER queue tracks are never preferred over the
       requested one.*/
    private suspend fun resolveLyricsBrowseId(videoId: String): String? {
        val root = postYtmJson("next", buildPayload(videoId = videoId)) ?: return null

        var targeted: String? = null
        val fallbackIds = mutableListOf<String>()

        walkJsonObjects(root) { obj ->
            val responsiveRenderer = obj.optJSONObject("musicResponsiveListItemRenderer")
            if (responsiveRenderer != null) {
                val navVideoId = responsiveRenderer.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId", "")
                    .orEmpty()
                val ids = mutableListOf<String>()
                collectMplytBrowseIds(responsiveRenderer, ids)
                for (id in ids) {
                    if (fallbackIds.size < 64 && !fallbackIds.contains(id)) fallbackIds.add(id)
                }
                if (navVideoId == videoId && targeted == null && ids.isNotEmpty()) {
                    targeted = ids.first()
                }
            }
            if (obj.optString("videoId", "") == videoId) {
                val ids = mutableListOf<String>()
                collectMplytBrowseIds(obj, ids)
                for (id in ids) {
                    if (fallbackIds.size < 64 && !fallbackIds.contains(id)) fallbackIds.add(id)
                }
                if (targeted == null && ids.isNotEmpty()) {
                    targeted = ids.first()
                }
            }
        }

        targeted?.let { return it }
        return fallbackIds.firstOrNull()
    }

    /* POST /browse with the MPLYt browseId and pull the plain text out of the
       musicDescriptionShelfRenderer (text.runs[*].text, defensively stringified).*/
    private suspend fun fetchPlainLyricsText(browseId: String): String? {
        val root = postYtmJson("browse", buildPayload(browseId = browseId)) ?: return null
        var text: String? = null
        walkJsonObjects(root) { obj ->
            if (text != null) return@walkJsonObjects
            val shelf = obj.optJSONObject("musicDescriptionShelfRenderer") ?: return@walkJsonObjects
            val extracted = extractShelfText(shelf)
            if (!extracted.isNullOrBlank()) {
                text = extracted
            }
        }
        return text?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun extractShelfText(shelf: JSONObject): String? {
        val textNode = shelf.opt("text") ?: return null
        val sb = StringBuilder()
        when (textNode) {
            is JSONObject -> {
                val runs = textNode.optJSONArray("runs")
                if (runs != null) {
                    for (i in 0 until runs.length()) {
                        if (sb.length >= 512 * 1024) break
                        sb.append(runs.optJSONObject(i)?.optString("text", "") ?: "")
                    }
                } else {
                    sb.append(textNode.optString("text", ""))
                }
            }
            is String -> sb.append(textNode)
        }
        val result = sb.toString().trim()
        return result.ifEmpty { null }
    }

    private fun collectMplytBrowseIds(node: Any?, out: MutableList<String>, depth: Int = 0) {
        if (depth > MAX_JSON_DEPTH || out.size >= 64) return
        when (node) {
            is JSONObject -> {
                val browseId = node.optString("browseId", "")
                if (browseId.startsWith(MPLYT_PREFIX) && !out.contains(browseId)) {
                    out.add(browseId)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectMplytBrowseIds(node.opt(keys.next()), out, depth + 1)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectMplytBrowseIds(node.opt(i), out, depth + 1)
                }
            }
        }
    }

    private fun walkJsonObjects(node: Any?, depth: Int = 0, visit: (JSONObject) -> Unit) {
        if (depth > MAX_JSON_DEPTH) return
        when (node) {
            is JSONObject -> {
                visit(node)
                val keys = node.keys()
                while (keys.hasNext()) {
                    walkJsonObjects(node.opt(keys.next()), depth + 1, visit)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    walkJsonObjects(node.opt(i), depth + 1, visit)
                }
            }
        }
    }

    /* org.json parses recursively, so reject over-nested bodies before
       handing them to JSONObject (primitive 10). String contents and
       escapes are skipped so brackets inside lyric text don't count. */
    private fun jsonDepthExceeds(text: String, maxDepth: Int): Boolean {
        var depth = 0
        var inString = false
        var escaped = false
        for (c in text) {
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> if (++depth > maxDepth) return true
                    '}', ']' -> if (depth > 0) depth--
                }
            }
        }
        return false
    }

    private fun readBodyCapped(body: okhttp3.ResponseBody?): String {
        if (body == null) return ""
        if (body.contentLength() > MAX_RESPONSE_BYTES) {
            throw IOException("YTM response exceeds $MAX_RESPONSE_BYTES bytes")
        }
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("YTM response exceeds $MAX_RESPONSE_BYTES bytes")
                }
                out.write(buf, 0, read)
            }
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return String(out.toByteArray(), charset)
    }

    private suspend fun buildPayload(videoId: String? = null, browseId: String? = null): JSONObject {
        val visitorData = ensureVisitorData()
        val (hlCode, glCode) = resolveHlGl()
        return JSONObject().apply {
            put("context", JSONObject().apply {
                put("client", JSONObject().apply {
                    put("clientName", YTM_CLIENT_NAME)
                    put("clientVersion", YTM_CLIENT_VERSION)
                    put("hl", hlCode)
                    put("gl", glCode)
                    if (!visitorData.isNullOrBlank()) {
                        put("visitorData", visitorData)
                    }
                })
            })
            if (!videoId.isNullOrBlank()) put("videoId", videoId)
            if (!browseId.isNullOrBlank()) put("browseId", browseId)
        }
    }

    private suspend fun postYtmJson(path: String, payload: JSONObject): JSONObject? {
        return try {
            val visitorData = payload.optJSONObject("context")
                ?.optJSONObject("client")
                ?.optString("visitorData", "")
                .orEmpty()
            val reqBuilder = Request.Builder()
                .url("$YTM_ORIGIN/youtubei/v1/$path")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", YTM_ORIGIN)
                .header("Referer", "$YTM_ORIGIN/")
                .header("X-Origin", YTM_ORIGIN)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
            if (visitorData.isNotBlank()) {
                reqBuilder.header("X-Goog-Visitor-Id", visitorData)
            }
            HttpClientProvider.client.newCall(reqBuilder.build()).executeCancellable().use { resp ->
                if (!resp.isSuccessful) {
                    null
                } else {
                    val raw = readBodyCapped(resp.body)
                    if (jsonDepthExceeds(raw, MAX_JSON_DEPTH)) null else JSONObject(raw)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun ensureVisitorData(): String? {
        cachedVisitorData?.let { return it }
        return try {
            val req = Request.Builder()
                .url("$YTM_ORIGIN/sw.js_data")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Referer", "$YTM_ORIGIN/")
                .build()
            HttpClientProvider.baseClient.newCall(req).executeCancellable().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = readBodyCapped(resp.body)
                val match = VISITOR_DATA_REGEX.find(raw)?.groupValues?.getOrNull(1)
                    ?: Regex("\"visitorData\"\\s*:\\s*\"([^\"]+)\"").find(raw)?.groupValues?.getOrNull(1)
                if (!match.isNullOrBlank()) {
                    cachedVisitorData = match
                }
                cachedVisitorData
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveHlGl(): Pair<String, String> {
        return try {
            com.ayashii.kuro.data.settings.SettingsManager.getInstance().getEffectiveHlAndGl()
        } catch (_: Throwable) {
            Pair("en", "US")
        }
    }

    private fun isNonLyricFooter(line: String): Boolean {
        val lower = line.lowercase()
        return lower.startsWith("writer") ||
            lower.startsWith("written by") ||
            lower.startsWith("lyrics provided") ||
            lower.startsWith("source:") ||
            LrcParser.isJunkOrCreditLine(line)
    }
}
