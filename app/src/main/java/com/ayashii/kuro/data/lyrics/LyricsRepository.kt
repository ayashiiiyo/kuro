package com.ayashii.kuro.data.lyrics

import android.content.Context
import android.util.Log
import android.util.LruCache
import com.ayashii.kuro.data.remote.executeCancellable
import com.ayashii.kuro.data.settings.LyricsLanguage
import com.ayashii.kuro.data.settings.SettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URLEncoder

class LyricsRepository(private val context: Context) {

    private val httpClient = com.ayashii.kuro.data.remote.HttpClientProvider.client

    private val memCache = LruCache<String, LyricsData>(100)
    private val negativeCache = LruCache<String, Long>(200)
    private val NEGATIVE_CACHE_TTL = 7 * 24 * 60 * 60 * 1000L
    /* LRCLIB asks third-party clients to send an honest, app-identifying UA.*/
    private val LRCLIB_USER_AGENT = "Kuro/4.0.2 (github.com/ayashiiiyo/kuro)"
    /* Guard against OOM from corrupt/oversized cache files on readText().*/
    private val MAX_DISK_CACHE_FILE_BYTES = 10L * 1024L * 1024L
    /* Hard cap on lyrics/translation response bodies (finding 11). Real
       payloads (even multi-provider word-timed Liriqo) are far below this;
       counting decompressed bytes also bounds gzip amplification. */
    private val MAX_RESPONSE_BYTES = 4L * 1024L * 1024L
    private val MAX_DISK_CACHE_TOTAL_BYTES = 20L * 1024L * 1024L
    /* Efficiency #5: per-provider budget. The shared HTTP client allows
       15 s connect/read, so a sequential 3-provider chain could stall
       lyrics for ~45 s+; each provider now gets 7 s (its internal
       query variants share the budget) and the two synced providers
       run in parallel. Timeouts cancel the underlying OkHttp call via
       executeCancellable, not just the coroutine. */
    private val PROVIDER_TIMEOUT_MS = 7_000L
    private val TRANSLATION_TIMEOUT_MS = 8_000L
    private val appContext = context.applicationContext
    /* Single supervised IO scope owned by this repository (job handle kept above).*/
    private val cleanupScope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO + SupervisorJob())
    /* v9: v8 language caches may hold English translations stored under
       the requested target language (the DeepL oneshot endpoint ignored
       uppercase target codes and answered in English), so they must not
       be served again. */
    private val diskCacheDir = File(appContext.cacheDir, "lyrics_cache_v9").apply {
        mkdirs()
    }

    /* Reads a response body with a hard byte cap instead of body.string(),
       which buffers unboundedly. Throws IOException past the cap so each
       caller's existing error handling decides the outcome. */
    private fun readBodyCapped(body: ResponseBody?): String? {
        if (body == null) return null
        if (body.contentLength() > MAX_RESPONSE_BYTES) {
            throw IOException("Lyrics response exceeds $MAX_RESPONSE_BYTES bytes")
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
                    throw IOException("Lyrics response exceeds $MAX_RESPONSE_BYTES bytes")
                }
                out.write(buf, 0, read)
            }
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return String(out.toByteArray(), charset)
    }

    /* Cache filename from an untrusted trackId (finding 33): strip anything
       outside [A-Za-z0-9_-] so "../" can never escape lyrics_cache_v8, and
       verify canonical containment as a second line of defence. When
       sanitising changed the stem, a hash suffix keeps a crafted id from
       colliding with (and poisoning) a legitimate id's cache file.
       Legitimate YouTube ids pass through unchanged. */
    private fun lyricsCacheFile(stem: String, extension: String): File {
        val safeStem = stem.replace(Regex("[^A-Za-z0-9_-]"), "_").take(80)
            .ifBlank { "unknown" }
        val uniqueStem = if (safeStem == stem) safeStem else {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(stem.toByteArray(Charsets.UTF_8))
            safeStem + "_" + digest.take(8).joinToString("") { "%02x".format(it) }
        }
        val file = File(diskCacheDir, "$uniqueStem.$extension")
        return if (file.canonicalFile.parentFile == diskCacheDir.canonicalFile) file
            else File(diskCacheDir, "unknown.$extension")
    }

    /* Refuses to write a cache file larger than the read cap (finding 11),
       so a crafted payload cannot fill storage via the lyrics cache. */
    private fun writeLyricsCache(file: File, data: LyricsData) {
        val serialized = serializeLyricsJson(data)
        if (serialized.toByteArray(Charsets.UTF_8).size <= MAX_DISK_CACHE_FILE_BYTES) {
            file.writeText(serialized)
        }
    }

    init {
        /* Retain the scope/job handle so background cleanup is observable and*/
        /* cancellable, instead of an anonymous fire-and-forget scope.*/
        cleanupScope.launch {
            try {
                for (v in 4..8) {
                    val oldCache = File(appContext.cacheDir, "lyrics_cache_v$v")
                    if (oldCache.exists()) oldCache.deleteRecursively()
                }
            } catch (_: Exception) {}
        }
    }

    private sealed class LyricsFetchResult {
        data class Success(val data: LyricsData) : LyricsFetchResult()
        object Empty : LyricsFetchResult()
        object Error : LyricsFetchResult()
    }

    private fun resolveTargetLang(): LyricsLanguage {
        return try {
            SettingsManager.getInstance().lyricsLanguage.value
        } catch (_: Throwable) {
            LyricsLanguage.INDONESIAN
        }
    }

    suspend fun getLyrics(
        trackId: String,
        title: String,
        artist: String,
        durationSeconds: Long = 0L,
        autoTranslate: Boolean = true
    ): LyricsData? = withContext(Dispatchers.IO) {
        val targetLang = resolveTargetLang()
        val cacheKey = "${trackId}_${targetLang.deeplCode}"

        synchronized(negativeCache) {
            val emptyAt = negativeCache.get(trackId)
            if (emptyAt != null && System.currentTimeMillis() - emptyAt < NEGATIVE_CACHE_TTL) {
                return@withContext null
            }
        }

        synchronized(memCache) {
            if (autoTranslate) {
                memCache.get(cacheKey)?.let { return@withContext it }
            } else {
                memCache.get(trackId)?.let { return@withContext it }
            }
        }

        val langDiskFile = lyricsCacheFile("${trackId}_${targetLang.deeplCode}", "json")
        val baseDiskFile = lyricsCacheFile(trackId, "json")

        if (autoTranslate && langDiskFile.exists()) {
            try {
                if (langDiskFile.length() > MAX_DISK_CACHE_FILE_BYTES) {
                    /* Corrupted/oversized cache entry: drop it instead of OOMing on read.*/
                    langDiskFile.delete()
                } else {
                    val cached = parseLyricsJson(langDiskFile.readText())
                    if (cached != null && cached.lines.any { !it.translation.isNullOrBlank() }) {
                        synchronized(memCache) {
                            memCache.put(cacheKey, cached)
                        }
                        return@withContext cached
                    } else {
                        langDiskFile.delete()
                    }
                }
            } catch (e: Exception) {
                Log.d("LyricsRepository", "Disk cache read error: ${e.message}")
            }
        }

        if (baseDiskFile.exists()) {
            try {
                if (baseDiskFile.length() > MAX_DISK_CACHE_FILE_BYTES) {
                    baseDiskFile.delete()
                } else {
                    val cached = parseLyricsJson(baseDiskFile.readText())
                    if (cached != null) {
                        if (!autoTranslate) {
                            synchronized(memCache) { memCache.put(trackId, cached) }
                            return@withContext cached
                        }
                        val translatedLines = translateLines(cached.lines, targetLang)
                        val localized = cached.copy(lines = translatedLines)
                        val hasTranslation = translatedLines.any { !it.translation.isNullOrBlank() }
                        synchronized(memCache) {
                            memCache.put(trackId, cached)
                            if (hasTranslation) {
                                memCache.put(cacheKey, localized)
                            }
                        }
                        if (hasTranslation) {
                            try {
                                writeLyricsCache(langDiskFile, localized)
                            } catch (_: Exception) {}
                        }
                        return@withContext localized
                    } else {
                        baseDiskFile.delete()
                    }
                }
            } catch (e: Exception) {
                Log.d("LyricsRepository", "Base disk cache read error: ${e.message}")
            }
        }

        val emptyMarker = lyricsCacheFile(trackId, "empty")
        if (emptyMarker.exists() && System.currentTimeMillis() - emptyMarker.lastModified() < NEGATIVE_CACHE_TTL) {
            synchronized(negativeCache) { negativeCache.put(trackId, emptyMarker.lastModified()) }
            return@withContext null
        }

        val cleanTitle = cleanSearchTerm(title)
        val cleanArtist = cleanSearchTerm(artist)

        var lyrics: LyricsData? = null
        var lastLrclibResult: LyricsFetchResult? = null
        var lastYoutubeResult: YtmLyricsOutcome? = null

        /* Efficiency #5: the two synced providers run in parallel,
           each capped at PROVIDER_TIMEOUT_MS, but results are still
           consumed in quality order — Liriqo first, LRCLIB second —
           so a faster LRCLIB answer never downgrades a Liriqo hit.
           The loser is cancelled (its OkHttp call included) as soon
           as the higher-quality provider succeeds. YTM internal
           stays a sequential last resort: it is unsynced and costs
           two InnerTube POSTs, so firing it on every track would
           waste quota for a result that is usually discarded.
           A timeout maps to Error, never Empty, so it cannot poison
           the 7-day negative cache. */
        val liriqoResult = coroutineScope {
            val liriqoDeferred = async(Dispatchers.IO) {
                withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                    fetchFromLiriqo(trackId, title, artist, cleanTitle, cleanArtist, durationSeconds)
                } ?: LyricsFetchResult.Error
            }
            val lrclibDeferred = async(Dispatchers.IO) {
                withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                    fetchFromLrclib(trackId, cleanTitle, cleanArtist, title, artist, durationSeconds)
                } ?: LyricsFetchResult.Error
            }
            val liriqo = liriqoDeferred.await()
            val liriqoLyrics = (liriqo as? LyricsFetchResult.Success)?.let { success ->
                val sanitizedLines = LrcParser.sanitizeLines(success.data.lines)
                if (isValidLyricsLines(sanitizedLines)) {
                    success.data.copy(lines = sanitizedLines)
                } else {
                    null
                }
            }
            if (liriqoLyrics != null) {
                lyrics = liriqoLyrics
                lrclibDeferred.cancel()
            } else {
                val lrclibResult = lrclibDeferred.await()
                lastLrclibResult = lrclibResult
                if (lrclibResult is LyricsFetchResult.Success) {
                    val sanitizedLines = LrcParser.sanitizeLines(lrclibResult.data.lines)
                    if (isValidLyricsLines(sanitizedLines)) {
                        lyrics = lrclibResult.data.copy(lines = sanitizedLines)
                    }
                }
            }
            liriqo
        }

        if (lyrics == null) {
            val ytResult = withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                fetchFromYoutubeInternal(trackId, title, artist)
            } ?: YtmLyricsOutcome.Unavailable
            lastYoutubeResult = ytResult
            if (ytResult is YtmLyricsOutcome.Found) {
                lyrics = ytResult.data
            }
        }

        if (lyrics != null) {
            try {
                pruneDiskCacheIfNeeded()
                writeLyricsCache(baseDiskFile, lyrics)
                if (emptyMarker.exists()) emptyMarker.delete()
            } catch (_: Exception) {}

            val rawLyrics = lyrics
            var translatedReady = false
            if (autoTranslate && lyrics.lines.isNotEmpty()) {
                val translatedLines = translateLines(lyrics.lines, targetLang)
                lyrics = lyrics.copy(lines = translatedLines)
                translatedReady = translatedLines.any { !it.translation.isNullOrBlank() }
                if (translatedReady) {
                    try {
                        writeLyricsCache(langDiskFile, lyrics)
                    } catch (_: Exception) {}
                }
            }

            synchronized(memCache) {
                memCache.put(trackId, rawLyrics)
                if (autoTranslate && translatedReady) {
                    memCache.put(cacheKey, lyrics)
                }
            }
        } else {
            /* Only a verified-empty response across ALL layers (Liriqo, LRCLIB and*/
            /* YouTube internal) may be negative-cached. A Success whose lines were*/
            /* rejected by isValidLyricsLines() may still contain real lyrics (over-*/
            /* aggressive filtering) — do not cache it as empty for 7 days. A network*/
            /* error on any layer also blocks the negative cache so the next playback*/
            /* retries the full chain.*/
            val liriqoVerifiedEmpty = liriqoResult is LyricsFetchResult.Empty
            val hadNetworkError = liriqoResult is LyricsFetchResult.Error ||
                lastLrclibResult is LyricsFetchResult.Error ||
                lastYoutubeResult is YtmLyricsOutcome.Unavailable
            val allLayersVerifiedEmpty = liriqoVerifiedEmpty &&
                (lastLrclibResult == null || lastLrclibResult is LyricsFetchResult.Empty) &&
                (lastYoutubeResult == null || lastYoutubeResult is YtmLyricsOutcome.NotFound)

            if (!hadNetworkError && allLayersVerifiedEmpty) {
                synchronized(negativeCache) { negativeCache.put(trackId, System.currentTimeMillis()) }
                try {
                    if (!emptyMarker.createNewFile()) {
                        emptyMarker.setLastModified(System.currentTimeMillis())
                    }
                } catch (_: Exception) {}
            }
        }

        lyrics
    }

    private fun pruneDiskCacheIfNeeded() {
        try {
            val files = diskCacheDir.listFiles() ?: return
            var totalBytes = files.sumOf { it.length() }
            var remaining = files.size
            if (remaining > 500 || totalBytes > MAX_DISK_CACHE_TOTAL_BYTES) {
                for (file in files.sortedBy { it.lastModified() }) {
                    if (remaining <= 400 && totalBytes <= MAX_DISK_CACHE_TOTAL_BYTES) break
                    val length = file.length()
                    if (file.delete()) {
                        remaining--
                        totalBytes -= length
                    }
                }
            }
        } catch (_: Exception) {}
    }

    private fun cleanSearchTerm(term: String): String {
        return term
            .replace(Regex("""\((?:official|audio|video|lyric|lyrics|remastered|remaster|hd|4k|hq|visualizer|mv).*?\)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\[(?:official|audio|video|lyric|lyrics|remastered|remaster|hd|4k|hq|visualizer|mv).*?\]""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""feat\..*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""ft\..*""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private suspend fun fetchFromLiriqo(
        trackId: String,
        title: String,
        artist: String,
        cleanTitle: String,
        cleanArtist: String,
        durationSeconds: Long
    ): LyricsFetchResult = withContext(Dispatchers.IO) {
        val durationMs = if (durationSeconds > 0) durationSeconds * 1000L else 0L

        var sawError = false
        if (trackId.isNotBlank() && trackId.length in 10..12) {
            val url = "https://api.liriqo-alfarrizi.my.id/v1/lyrics?v=${URLEncoder.encode(trackId, "UTF-8")}"
            val res = queryLiriqoApi(url, trackId, title, artist, durationMs)
            if (res is LyricsFetchResult.Success) return@withContext res
            if (res is LyricsFetchResult.Error) sawError = true
        }

        val directUrl = buildLiriqoSearchUrl(title, artist, durationSeconds)
        val directRes = queryLiriqoApi(directUrl, trackId, title, artist, durationMs)
        if (directRes is LyricsFetchResult.Success) return@withContext directRes
        if (directRes is LyricsFetchResult.Error) sawError = true

        if (cleanTitle != title || cleanArtist != artist) {
            val cleanUrl = buildLiriqoSearchUrl(cleanTitle, cleanArtist, durationSeconds)
            val cleanRes = queryLiriqoApi(cleanUrl, trackId, title, artist, durationMs)
            if (cleanRes is LyricsFetchResult.Success) return@withContext cleanRes
            if (cleanRes is LyricsFetchResult.Error) sawError = true
        }

        if (sawError) {
            LyricsFetchResult.Error
        } else {
            LyricsFetchResult.Empty
        }
    }

    private fun buildLiriqoSearchUrl(t: String, a: String, dSec: Long): String {
        val sb = StringBuilder("https://api.liriqo-alfarrizi.my.id/v1/lyrics?title=")
            .append(URLEncoder.encode(t, "UTF-8"))
            .append("&artist=")
            .append(URLEncoder.encode(a, "UTF-8"))
        if (dSec > 0) {
            sb.append("&duration=").append(dSec)
        }
        return sb.toString()
    }

    private suspend fun queryLiriqoApi(
        url: String,
        trackId: String,
        title: String,
        artist: String,
        durationMs: Long
    ): LyricsFetchResult {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .header("Accept", "application/json")
                .get()
                .build()

            val (code, body) = httpClient.newCall(request).executeCancellable().use { resp ->
                resp.code to readBodyCapped(resp.body)
            }

            if (code == 200 && !body.isNullOrBlank()) {
                val lyricsData = com.ayashii.kuro.data.native.KuroNativeCore.parseLiriqo(
                    rawJson = body,
                    durationMs = durationMs,
                    trackId = trackId,
                    title = title,
                    artist = artist
                )
                if (lyricsData != null && isValidLyricsLines(lyricsData.lines)) {
                    LyricsFetchResult.Success(lyricsData)
                } else {
                    LyricsFetchResult.Empty
                }
            } else if (code == 404 || code == 400) {
                LyricsFetchResult.Empty
            } else {
                LyricsFetchResult.Error
            }
        } catch (e: CancellationException) {
            /* Provider timeout / track skip: must propagate so the
               timeout budget actually stops this provider instead of
               being swallowed as a fetch error and retrying variants. */
            throw e
        } catch (_: Exception) {
            LyricsFetchResult.Error
        }
    }

    /* ── Layer 2: LRCLIB (https://lrclib.net, public, no auth) ─────────────────*/
    /* 1) GET /api/get with exact track/artist + duration → 404 means miss.
       2) Fallback GET /api/search (limit 5) → pick the candidate whose duration
       is closest to the song's duration (<= 3 s deviation preferred).
       syncedLyrics wins over plainLyrics; plain yields an unsynced LyricsData.*/

    private suspend fun fetchFromLrclib(
        trackId: String,
        cleanTitle: String,
        cleanArtist: String,
        title: String,
        artist: String,
        durationSeconds: Long
    ): LyricsFetchResult = withContext(Dispatchers.IO) {
        if (cleanTitle.isBlank()) return@withContext LyricsFetchResult.Empty

        val exact = queryLrclibGet(cleanTitle, cleanArtist, durationSeconds)
        if (exact != null) {
            return@withContext buildLrclibResult(exact, trackId = trackId, title = title, artist = artist)
        }

        val candidates = queryLrclibSearch(cleanTitle, cleanArtist)
        if (candidates.isEmpty()) {
            return@withContext LyricsFetchResult.Empty
        }

        val best = pickBestLrclibCandidate(candidates, durationSeconds)
            ?: return@withContext LyricsFetchResult.Empty
        buildLrclibResult(best, trackId = trackId, title = title, artist = artist)
    }

    private suspend fun queryLrclibGet(trackName: String, artistName: String, durationSeconds: Long): JSONObject? {
        val sb = StringBuilder("https://lrclib.net/api/get?track_name=")
            .append(encode(trackName))
            .append("&artist_name=")
            .append(encode(artistName))
            .append("&album_name=")
        if (durationSeconds > 0) {
            sb.append("&duration=").append(durationSeconds)
        }
        val body = queryLrclibUrl(sb.toString()) ?: return null
        return try {
            val obj = JSONObject(body)
            if (obj.has("syncedLyrics") || obj.has("plainLyrics")) obj else null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun queryLrclibSearch(trackName: String, artistName: String): List<JSONObject> {
        val url = "https://lrclib.net/api/search?track_name=" + encode(trackName) +
            "&artist_name=" + encode(artistName) + "&limit=5"
        val body = queryLrclibUrl(url) ?: return emptyList()
        return try {
            val arr = JSONArray(body)
            val out = mutableListOf<JSONObject>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.has("syncedLyrics") || obj.has("plainLyrics")) {
                    out.add(obj)
                }
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun queryLrclibUrl(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", LRCLIB_USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient.newCall(request).executeCancellable().use { resp ->
                if (resp.code == 200) readBodyCapped(resp.body)?.takeIf { it.isNotBlank() } else null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun pickBestLrclibCandidate(candidates: List<JSONObject>, durationSeconds: Long): JSONObject? {
        val withSynced = candidates.filter { it.optString("syncedLyrics", "").isNotBlank() }
        val pool = if (withSynced.isNotEmpty()) withSynced else candidates
        if (durationSeconds <= 0) return pool.firstOrNull()

        val scored = pool.map { it to kotlin.math.abs(it.optDouble("duration", 0.0) - durationSeconds) }
        val best = scored.minByOrNull { it.second } ?: return pool.firstOrNull()
        return if (best.second <= 3.0) best.first else pool.firstOrNull()
    }

    private fun buildLrclibResult(candidate: JSONObject, trackId: String, title: String, artist: String): LyricsFetchResult {
        return try {
            val synced = candidate.optString("syncedLyrics", "")
            if (synced.isNotBlank()) {
                val parsed = LrcParser.parse(synced)
                if (parsed.isNotEmpty() && isValidLyricsLines(parsed)) {
                    return LyricsFetchResult.Success(
                        LyricsData(
                            trackId = trackId,
                            title = title,
                            artist = artist,
                            lines = parsed,
                            isSynced = true
                        )
                    )
                }
            }
            val plain = candidate.optString("plainLyrics", "")
            if (plain.isNotBlank()) {
                val parsed = LrcParser.parsePlain(plain)
                val cleaned = LrcParser.sanitizeLines(parsed)
                if (cleaned.isNotEmpty() && isValidLyricsLines(cleaned)) {
                    return LyricsFetchResult.Success(
                        LyricsData(
                            trackId = trackId,
                            title = title,
                            artist = artist,
                            lines = cleaned.map { it.copy(timeMs = 0L) },
                            isSynced = false
                        )
                    )
                }
            }
            LyricsFetchResult.Empty
        } catch (_: Exception) {
            LyricsFetchResult.Error
        }
    }

    /* ── Layer 3: YouTube Music internal (unsynced plain text, best-effort) ────*/
    /* Delegates to the self-contained innertube source; any Unavailable outcome
       is surfaced so the negative cache is not written while the network is down.*/

    private suspend fun fetchFromYoutubeInternal(
        trackId: String,
        title: String,
        artist: String
    ): YtmLyricsOutcome {
        return try {
            YtmLyricsSource.fetchUnsyncedLyrics(
                videoId = trackId,
                title = title,
                artist = artist
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            YtmLyricsOutcome.Unavailable
        }
    }

    fun isValidLyricsLines(lines: List<LyricLine>): Boolean {
        val sanitized = LrcParser.sanitizeLines(lines)
        if (sanitized.isEmpty()) return false
        val nonBlank = sanitized.filter { it.text.isNotBlank() && !isIntroToken(it.text) }
        if (nonBlank.isEmpty()) return false
        if (nonBlank.size <= 2) {
            val combined = nonBlank.joinToString(" ") { it.text.lowercase().trim() }
            if (combined.contains("null") || combined.contains("batal") || combined.contains("cancel")) {
                return false
            }
        }
        return true
    }

    suspend fun translateLyrics(
        lyrics: LyricsData,
        targetLang: LyricsLanguage = resolveTargetLang()
    ): LyricsData = withContext(Dispatchers.IO) {
        if (lyrics.lines.isEmpty()) return@withContext lyrics
        val cacheKey = "${lyrics.trackId}_${targetLang.deeplCode}"
        val langDiskFile = lyricsCacheFile("${lyrics.trackId}_${targetLang.deeplCode}", "json")
        if (langDiskFile.exists()) {
            try {
                if (langDiskFile.length() > MAX_DISK_CACHE_FILE_BYTES) {
                    langDiskFile.delete()
                    return@withContext lyrics
                }
                val cached = parseLyricsJson(langDiskFile.readText())
                if (cached != null && cached.lines.any { !it.translation.isNullOrBlank() }) {
                    synchronized(memCache) {
                        memCache.put(cacheKey, cached)
                    }
                    return@withContext cached
                }
            } catch (_: Exception) {}
        }

        val translatedLines = translateLines(lyrics.lines, targetLang)
        val result = lyrics.copy(lines = translatedLines)
        if (translatedLines.any { !it.translation.isNullOrBlank() }) {
            synchronized(memCache) {
                memCache.put(cacheKey, result)
            }
            try {
                writeLyricsCache(langDiskFile, result)
            } catch (_: Exception) {}
        }
        result
    }

    private val DEEPL_ENDPOINTS = listOf(
        "https://oneshot.fal.free.deepl.com/v1/translate",
        "https://oneshot.kef.free.deepl.com/v1/translate"
    )
    private val DEEPL_USER_AGENT = "DeepL/26.41.0 (com.deepl.mobiletranslator; build:264100; Android 14)"

    private suspend fun translateLines(lines: List<LyricLine>, targetLang: LyricsLanguage): List<LyricLine> {
        val cleanInput = LrcParser.sanitizeLines(lines)
        if (cleanInput.isEmpty()) return emptyList()

        val rawTexts = cleanInput.map { it.text }
        val payload = com.ayashii.kuro.data.native.KuroNativeCore.buildDeepLRequestPayload(rawTexts, targetLang.deeplCode)

        /* DeepL has no Thai target: the endpoint silently answers in
           English instead of erroring, so go straight to the Google
           fallback for it rather than caching English as Thai. */
        val deeplEndpoints = if (targetLang == LyricsLanguage.THAI) emptyList() else DEEPL_ENDPOINTS
        for (endpoint in deeplEndpoints) {
            /* 8 s per endpoint, call included; a timeout falls through
               to the next endpoint instead of stalling on the shared
               client's 15 s read timeout twice. */
            val deeplResult = withTimeoutOrNull(TRANSLATION_TIMEOUT_MS) {
            try {
                val req = Request.Builder()
                    .url(endpoint)
                    .header("User-Agent", DEEPL_USER_AGENT)
                    .header("Content-Type", "application/json")
                    .post(payload.toRequestBody("application/json".toMediaType()))
                    .build()

                httpClient.newCall(req).executeCancellable().use { resp ->
                    if (resp.isSuccessful) {
                        val respBody = readBodyCapped(resp.body).orEmpty()
                        val translatedTexts = com.ayashii.kuro.data.native.KuroNativeCore.parseDeepLResponseTranslations(respBody)
                        if (translatedTexts.isNotEmpty()) {
                            return@withTimeoutOrNull cleanInput.mapIndexed { idx, line ->
                                val trans = translatedTexts.getOrNull(idx)?.trim()
                                val validTrans = if (!trans.isNullOrBlank() && !trans.equals(line.text.trim(), ignoreCase = true) && !LrcParser.isJunkOrCreditLine(trans)) trans else null
                                line.copy(translation = validTrans)
                            }
                        }
                    }
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d("LyricsRepository", "DeepL endpoint $endpoint error: ${e.message}")
                null
            }
            }
            if (deeplResult != null) return deeplResult
        }

        val googleResult = withTimeoutOrNull(TRANSLATION_TIMEOUT_MS) {
        try {
            val textToTranslate = cleanInput.mapIndexed { idx, line ->
                "[[[$idx]]] ${line.text}"
            }.joinToString("\n")

            val formBody = ("client=gtx&sl=auto&tl=${targetLang.googleCode}&dt=t&q=" + encode(textToTranslate))
                .toRequestBody("application/x-www-form-urlencoded".toMediaType())

            val req = Request.Builder()
                .url("https://translate.googleapis.com/translate_a/single")
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .post(formBody)
                .build()

            httpClient.newCall(req).executeCancellable().use { resp ->
                if (resp.isSuccessful) {
                    val jsonArr = JSONArray(readBodyCapped(resp.body).orEmpty())
                    val segments = jsonArr.optJSONArray(0)
                    if (segments != null) {
                        val sb = StringBuilder()
                        for (i in 0 until segments.length()) {
                            val seg = segments.optJSONArray(i)
                            if (seg != null && !seg.isNull(0)) {
                                sb.append(seg.optString(0, ""))
                            }
                        }
                        val fullTranslated = sb.toString()

                        val tagRegex = Regex("""\[\s*\[\s*\[\s*(\d+)\s*\]\s*\]\s*\]\s*([\s\S]*?)(?=(?:\[\s*\[\s*\[\s*\d+\s*\]\s*\]\s*\]|\Z))""")
                        val tagMatches = tagRegex.findAll(fullTranslated).toList()
                        val translatedMap = mutableMapOf<Int, String>()
                        for (m in tagMatches) {
                            val idx = m.groupValues[1].toIntOrNull()
                            val text = m.groupValues[2].trim()
                            if (idx != null) {
                                translatedMap[idx] = text
                            }
                        }

                        if (translatedMap.isNotEmpty()) {
                            return@withTimeoutOrNull cleanInput.mapIndexed { idx, line ->
                                val trans = translatedMap[idx]
                                val validTrans = if (!trans.isNullOrBlank() && !trans.equals(line.text.trim(), ignoreCase = true) && !LrcParser.isJunkOrCreditLine(trans)) trans else null
                                line.copy(translation = validTrans)
                            }
                        }

                        val delimiterRegex = Regex("""(?:\r?\n)?\s*(?:~[\s~]+~|\[\s*\[\s*\[\s*\d+\s*\]\s*\]\s*\])\s*(?:\r?\n)?""")
                        val translatedBlocks = if (delimiterRegex.containsMatchIn(fullTranslated)) {
                            fullTranslated.split(delimiterRegex).map { it.trim() }.filter { it.isNotEmpty() }
                        } else {
                            fullTranslated.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        }

                        return@withTimeoutOrNull cleanInput.mapIndexed { idx, line ->
                            val trans = translatedBlocks.getOrNull(idx)?.trim()
                            val validTrans = if (!trans.isNullOrBlank() && !trans.equals(line.text.trim(), ignoreCase = true) && !trans.matches(Regex("""^\[\s*\[\s*\[.*\]\s*\]\s*\]$""")) && !LrcParser.isJunkOrCreditLine(trans)) trans else null
                            line.copy(translation = validTrans)
                        }
                    }
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("LyricsRepository", "Fallback translation error: ${e.message}")
            null
        }
        }
        return googleResult ?: cleanInput
    }

    private fun encode(str: String): String = URLEncoder.encode(str, "UTF-8")

    private fun serializeLyricsJson(data: LyricsData): String {
        val root = JSONObject().apply {
            put("trackId", data.trackId)
            put("title", data.title)
            put("artist", data.artist)
            put("isSynced", data.isSynced)
            val linesArr = JSONArray()
            data.lines.take(LrcParser.MAX_LYRIC_LINES).forEach { line ->
                val lineObj = JSONObject().apply {
                    put("timeMs", line.timeMs)
                    put("text", line.text)
                    if (line.translation != null) put("translation", line.translation)
                    if (line.endTimeMs != null) put("endTimeMs", line.endTimeMs)
                }
                linesArr.put(lineObj)
            }
            put("lines", linesArr)
        }
        return root.toString()
    }

    private fun parseLyricsJson(jsonStr: String): LyricsData? {
        return try {
            val root = JSONObject(jsonStr)
            val trackId = root.getString("trackId")
            val title = root.getString("title")
            val artist = root.getString("artist")
            val isSynced = root.optBoolean("isSynced", true)
            val linesArr = root.getJSONArray("lines")
            val rawLines = mutableListOf<LyricLine>()
            for (i in 0 until minOf(linesArr.length(), LrcParser.MAX_LYRIC_LINES)) {
                val obj = linesArr.getJSONObject(i)
                rawLines.add(
                    LyricLine(
                        timeMs = obj.getLong("timeMs"),
                        text = obj.getString("text"),
                        translation = if (obj.has("translation") && !obj.isNull("translation")) obj.optString("translation").takeIf { it.isNotBlank() } else null,
                        endTimeMs = if (obj.has("endTimeMs") && !obj.isNull("endTimeMs")) obj.getLong("endTimeMs") else null
                    )
                )
            }
            val sanitizedLines = LrcParser.sanitizeLines(rawLines)
            if (!isValidLyricsLines(sanitizedLines)) return null
            LyricsData(trackId, title, artist, sanitizedLines, isSynced)
        } catch (e: Exception) {
            null
        }
    }
}
