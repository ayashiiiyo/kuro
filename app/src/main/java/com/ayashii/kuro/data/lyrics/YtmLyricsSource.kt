package com.ayashii.kuro.data.lyrics

import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.remote.HttpClientProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private const val YTM_CALL_TIMEOUT_SECONDS = 15L
    private const val MAX_JSON_DEPTH = 128
    /* Finding 39: node budget before JSONObject(raw). InnerTube /next
       is the largest legitimate payload here (queue + menus for tens
       of tracks), hence a generous budget; it still rejects the
       ~2.6M-empty-object body an 8 MB cap alone would admit. */
    private const val MAX_JSON_NODES = 200_000
    /* Finding 38: real VISITOR_DATA is a short opaque token. */
    private const val MAX_VISITOR_DATA_LENGTH = 2_048
    private const val MAX_BROWSE_ID_LENGTH = 256
    /* Walk budgets so a crafted DOM cannot make the targeted/fallback
       scans quadratic (collect-per-matching-object). */
    private const val MAX_WALK_VISITED_OBJECTS = 200_000
    private const val MAX_COLLECT_VISITED_NODES = 20_000

    /* Primitive F-2a7bd83d67: never let OkHttp follow redirects with
       the visitor id / videoId payload; hops go through
       executeSameHostHttpsRedirects (https, music.youtube.com only).
       Run-3 #32: the shared derived client also carries a 15 s total
       callTimeout, so a slow-drip /next, /browse or sw.js_data body
       cannot pin an IO thread past caller track-skip/budget timeouts. */
    private val httpClient by lazy {
        HttpClientProvider.derivedApiClient(YTM_CALL_TIMEOUT_SECONDS)
    }

    private val VISITOR_DATA_REGEX = Regex("\"VISITOR_DATA\"\\s*:\\s*\"([^\"]+)\"")
    private val VISITOR_DATA_FALLBACK_REGEX =
        Regex("\"visitorData\"\\s*:\\s*\"([^\"]+)\"")

    /* A failed sw.js_data fetch cools down for ~10 minutes instead of
       being retried on every track; requests meanwhile proceed
       without visitorData exactly as they did on a failed fetch.
       Single-flight: concurrent callers share one fetch. A success
       is cached process-wide as before and clears the cooldown. */
    private const val VISITOR_DATA_FAILURE_COOLDOWN_MS = 10 * 60 * 1000L
    private val visitorDataMutex = Mutex()

    @Volatile
    private var visitorDataFailureAtMs = 0L

    @Volatile
    private var cachedVisitorData: String? = null

    suspend fun fetchUnsyncedLyrics(
        videoId: String,
        title: String,
        artist: String
    ): YtmLyricsOutcome = withContext(Dispatchers.IO) {
        /* A blank id proves nothing about lyrics existing, so it
           must not feed the negative cache. */
        if (videoId.isBlank()) return@withContext YtmLyricsOutcome.Unavailable
        try {
            val browseId = when (val resolved = resolveLyricsBrowseId(videoId)) {
                is BrowseIdResult.Found -> resolved.browseId
                BrowseIdResult.NotFound ->
                    return@withContext YtmLyricsOutcome.NotFound
                BrowseIdResult.Unavailable ->
                    return@withContext YtmLyricsOutcome.Unavailable
            }
            val plainText = when (val fetched = fetchPlainLyricsText(browseId)) {
                is LyricsTextResult.Found -> fetched.text
                LyricsTextResult.NotFound ->
                    return@withContext YtmLyricsOutcome.NotFound
                LyricsTextResult.Unavailable ->
                    return@withContext YtmLyricsOutcome.Unavailable
            }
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

    private sealed interface BrowseIdResult {
        data class Found(val browseId: String) : BrowseIdResult
        object NotFound : BrowseIdResult
        object Unavailable : BrowseIdResult
    }

    private sealed interface LyricsTextResult {
        data class Found(val text: String) : LyricsTextResult
        object NotFound : LyricsTextResult
        object Unavailable : LyricsTextResult
    }

    /* POST /next for the playing videoId, then locate the lyrics
       menu entry of that exact video. Only targeted rules count
       (responsive list item whose watchEndpoint matches, or an
       object carrying the videoId whose subtree contains no other
       videoId): there is deliberately no whole-tree fallback, so
       the lyrics browseId of another queue track can never be
       taken for this one. A valid /next answer without a targeted
       entry is NotFound; a transport/HTTP/malformed failure is
       Unavailable and must never be negative-cached as "no
       lyrics" (Batch 3: a 429 used to hide existing lyrics for
       7 days). */
    private suspend fun resolveLyricsBrowseId(videoId: String): BrowseIdResult {
        val root = when (val posted = postYtmJson("next", buildPayload(videoId = videoId))) {
            is PostResult.Value -> posted.root
            PostResult.NotFound -> return BrowseIdResult.NotFound
            PostResult.Unavailable -> return BrowseIdResult.Unavailable
        }

        var targeted: String? = null
        walkJsonObjects(root) { obj ->
            if (targeted != null) return@walkJsonObjects
            val responsiveRenderer = obj.optJSONObject("musicResponsiveListItemRenderer")
            if (responsiveRenderer != null) {
                val navVideoId = responsiveRenderer.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId", "")
                    .orEmpty()
                if (navVideoId == videoId &&
                    !subtreeHasOtherVideoId(responsiveRenderer, videoId)
                ) {
                    val ids = mutableListOf<String>()
                    collectMplytBrowseIds(responsiveRenderer, ids)
                    if (ids.isNotEmpty()) targeted = ids.first()
                }
            }
            if (targeted == null && obj.optString("videoId", "") == videoId &&
                !subtreeHasOtherVideoId(obj, videoId)
            ) {
                val ids = mutableListOf<String>()
                collectMplytBrowseIds(obj, ids)
                if (ids.isNotEmpty()) targeted = ids.first()
            }
        }

        val found = targeted
        return if (found != null) {
            BrowseIdResult.Found(found)
        } else {
            BrowseIdResult.NotFound
        }
    }

    /* True when [node]'s subtree mentions a videoId other than
       [videoId]: such a container (e.g. a queue holding many
       tracks, one of which is the requested one) must not donate
       its first MPLYt browseId, because it may belong to another
       track in the same subtree. Bounded like the other walks. */
    private fun subtreeHasOtherVideoId(
        node: Any?,
        videoId: String,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0)
    ): Boolean {
        if (depth > MAX_JSON_DEPTH) return false
        if (++visited[0] > MAX_COLLECT_VISITED_NODES) return true
        return when (node) {
            is JSONObject -> {
                val ownVideoId = node.optString("videoId", "")
                if (ownVideoId.isNotEmpty() && ownVideoId != videoId) {
                    true
                } else {
                    val keys = node.keys()
                    var found = false
                    while (!found && keys.hasNext()) {
                        found = subtreeHasOtherVideoId(
                            node.opt(keys.next()), videoId, depth + 1, visited
                        )
                    }
                    found
                }
            }
            is JSONArray -> {
                var found = false
                var i = 0
                while (!found && i < node.length()) {
                    found = subtreeHasOtherVideoId(
                        node.opt(i), videoId, depth + 1, visited
                    )
                    i++
                }
                found
            }
            else -> false
        }
    }

    /* POST /browse with the MPLYt browseId and pull the plain text
       out of the musicDescriptionShelfRenderer (text.runs[*].text,
       defensively stringified). A valid answer without a usable
       shelf is NotFound; transport/HTTP/malformed failure is
       Unavailable. */
    private suspend fun fetchPlainLyricsText(browseId: String): LyricsTextResult {
        val root = when (val posted = postYtmJson("browse", buildPayload(browseId = browseId))) {
            is PostResult.Value -> posted.root
            PostResult.NotFound -> return LyricsTextResult.NotFound
            PostResult.Unavailable -> return LyricsTextResult.Unavailable
        }
        var text: String? = null
        walkJsonObjects(root) { obj ->
            if (text != null) return@walkJsonObjects
            val shelf = obj.optJSONObject("musicDescriptionShelfRenderer") ?: return@walkJsonObjects
            val extracted = extractShelfText(shelf)
            if (!extracted.isNullOrBlank()) {
                text = extracted
            }
        }
        val found = text?.trim()?.takeIf { it.isNotEmpty() }
        return if (found != null) {
            LyricsTextResult.Found(found)
        } else {
            LyricsTextResult.NotFound
        }
    }

    private fun extractShelfText(shelf: JSONObject): String? {
        val textNode = shelf.opt("text") ?: return null
        val sb = StringBuilder()
        when (textNode) {
            is JSONObject -> {
                val runs = textNode.optJSONArray("runs")
                if (runs != null) {
                    for (i in 0 until minOf(runs.length(), 10_000)) {
                        if (sb.length >= 512 * 1024) break
                        val runText = runs.optJSONObject(i)?.optString("text", "") ?: ""
                        sb.append(runText.take(512 * 1024 - sb.length))
                    }
                } else {
                    sb.append(textNode.optString("text", "").take(512 * 1024))
                }
            }
            is String -> sb.append(textNode.take(512 * 1024))
        }
        val result = sb.toString().trim()
        return result.ifEmpty { null }
    }

    private fun collectMplytBrowseIds(
        node: Any?,
        out: MutableList<String>,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0)
    ) {
        if (depth > MAX_JSON_DEPTH || out.size >= 64) return
        if (++visited[0] > MAX_COLLECT_VISITED_NODES) return
        when (node) {
            is JSONObject -> {
                val browseId = node.optString("browseId", "")
                if (browseId.length <= MAX_BROWSE_ID_LENGTH &&
                    browseId.startsWith(MPLYT_PREFIX) && !out.contains(browseId)
                ) {
                    out.add(browseId)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    collectMplytBrowseIds(node.opt(keys.next()), out, depth + 1, visited)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    collectMplytBrowseIds(node.opt(i), out, depth + 1, visited)
                }
            }
        }
    }

    private fun walkJsonObjects(
        node: Any?,
        depth: Int = 0,
        visited: IntArray = intArrayOf(0),
        visit: (JSONObject) -> Unit
    ) {
        if (depth > MAX_JSON_DEPTH) return
        if (++visited[0] > MAX_WALK_VISITED_OBJECTS) return
        when (node) {
            is JSONObject -> {
                visit(node)
                val keys = node.keys()
                while (keys.hasNext()) {
                    walkJsonObjects(node.opt(keys.next()), depth + 1, visited, visit)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    walkJsonObjects(node.opt(i), depth + 1, visited, visit)
                }
            }
        }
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

    /* Finding 38: header-safe, bounded visitorData only. Printable
       ASCII without whitespace/control characters is exactly what an
       X-Goog-Visitor-Id header value may contain; anything else is
       rejected instead of being cached and breaking every later
       request (OkHttp throws on illegal header values). */
    private fun isValidVisitorData(value: String?): Boolean =
        !value.isNullOrEmpty() && value.length <= MAX_VISITOR_DATA_LENGTH &&
            value.all { it.code in 0x21..0x7E && it != '"' && it != '\\' }

    private fun invalidateVisitorDataIfMatches(value: String) {
        if (value.isNotEmpty() && cachedVisitorData == value) {
            cachedVisitorData = null
        }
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
                    if (isValidVisitorData(visitorData)) {
                        put("visitorData", visitorData)
                    }
                })
            })
            if (!videoId.isNullOrBlank()) put("videoId", videoId)
            if (!browseId.isNullOrBlank()) put("browseId", browseId)
        }
    }

    private sealed interface PostResult {
        data class Value(val root: JSONObject) : PostResult
        object NotFound : PostResult
        object Unavailable : PostResult
    }

    /* Only HTTP 404 is NotFound. Every other failure — 429, 5xx,
       401/403, a redirect off-host, a blank/malformed/oversized
       body, a transport exception — is Unavailable, because none
       of them proves the track has no lyrics. */
    private suspend fun postYtmJson(path: String, payload: JSONObject): PostResult {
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
            if (isValidVisitorData(visitorData)) {
                reqBuilder.header("X-Goog-Visitor-Id", visitorData)
            }
            executeSameHostHttpsRedirects(httpClient, reqBuilder.build()).use { resp ->
                when {
                    resp.code == 404 -> PostResult.NotFound
                    !resp.isSuccessful -> {
                        /* A rejected visitor id must not poison the
                           rest of the process (finding 38): drop it
                           so the next attempt refetches sw.js_data. */
                        if (resp.code == 400 || resp.code == 401 || resp.code == 403) {
                            invalidateVisitorDataIfMatches(visitorData)
                        }
                        PostResult.Unavailable
                    }
                    else -> {
                        val raw = readBodyCapped(resp.body)
                        if (raw.isBlank() ||
                            JsonGuard.exceeds(raw, MAX_JSON_DEPTH, MAX_JSON_NODES)
                        ) {
                            PostResult.Unavailable
                        } else {
                            try {
                                PostResult.Value(JSONObject(raw))
                            } catch (_: Exception) {
                                PostResult.Unavailable
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            PostResult.Unavailable
        } catch (_: Exception) {
            PostResult.Unavailable
        }
    }

    /* Failure cooldown uses an age range, not a bare <: a failure
       stamped while the clock was ahead must not suppress retries
       until wall-clock catches up after a rollback. */
    private suspend fun ensureVisitorData(): String? {
        cachedVisitorData?.takeIf { isValidVisitorData(it) }?.let { return it }
        if ((System.currentTimeMillis() - visitorDataFailureAtMs) in
            0 until VISITOR_DATA_FAILURE_COOLDOWN_MS
        ) {
            return null
        }
        return visitorDataMutex.withLock {
            /* Re-check under the lock: a concurrent caller may have
               fetched (or failed) while this one waited. */
            cachedVisitorData?.takeIf { isValidVisitorData(it) }
                ?.let { return@withLock it }
            if ((System.currentTimeMillis() - visitorDataFailureAtMs) in
                0 until VISITOR_DATA_FAILURE_COOLDOWN_MS
            ) {
                return@withLock null
            }
            cachedVisitorData = null
            val fetched = try {
                val req = Request.Builder()
                    .url("$YTM_ORIGIN/sw.js_data")
                    .header("User-Agent", YTM_USER_AGENT)
                    .header("Referer", "$YTM_ORIGIN/")
                    .build()
                executeSameHostHttpsRedirects(httpClient, req).use { resp ->
                    if (!resp.isSuccessful) {
                        null
                    } else {
                        val raw = readBodyCapped(resp.body)
                        VISITOR_DATA_REGEX.find(raw)?.groupValues?.getOrNull(1)
                            ?: VISITOR_DATA_FALLBACK_REGEX.find(raw)
                                ?.groupValues?.getOrNull(1)
                    }
                }
            } catch (e: CancellationException) {
                /* Caller timeout / track skip proves nothing about
                   sw.js_data, so it does not start the cooldown; a
                   waiting caller retries under the lock. */
                throw e
            } catch (_: Exception) {
                null
            }
            /* Finding 38: validate before caching; an invalid value
               is treated as absent (requests proceed without
               visitorData), never retained, and cools down like any
               other failure. */
            if (isValidVisitorData(fetched)) {
                cachedVisitorData = fetched
                visitorDataFailureAtMs = 0L
                fetched
            } else {
                visitorDataFailureAtMs = System.currentTimeMillis()
                null
            }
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
        val lower = line.lowercase(java.util.Locale.ROOT)
        return lower.startsWith("writer") ||
            lower.startsWith("written by") ||
            lower.startsWith("lyrics provided") ||
            lower.startsWith("source:") ||
            LrcParser.isJunkOrCreditLine(line)
    }
}
