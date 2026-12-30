package com.ayashii.kuro.data.lyrics

import android.content.Context
import android.util.Log
import android.util.LruCache
import com.ayashii.kuro.data.JsonGuard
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
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder

private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

/* Manual redirect following for lyrics/translation/YTM requests
   (finding 34, primitive F-2a7bd83d67): the client must be derived
   with followRedirects(false), and each hop is followed only when it
   stays https on the exact original host and default port, with no
   userinfo. Anything else (arbitrary host, https->http downgrade, LAN
   address, odd port) is returned to the caller as the 3xx response,
   which every caller already treats as a fetch failure, so request
   bodies (full lyric text) and headers (visitor id) are never
   replayed off-host. Same-host https redirects keep working exactly
   as OkHttp would have followed them, including 301/302/303 turning
   a POST into a bodyless GET and 307/308 preserving method/body
   (one-shot bodies are never replayed). */
internal suspend fun executeSameHostHttpsRedirects(
    client: OkHttpClient,
    initialRequest: Request
): Response {
    var request = initialRequest
    val originalHost = request.url.host.lowercase()
    var redirects = 0
    while (true) {
        val response = client.newCall(request).executeCancellable()
        val location = response.header("Location")
        if (response.code !in REDIRECT_STATUS_CODES || location.isNullOrBlank() ||
            redirects >= 5
        ) {
            return response
        }
        val nextUrl = request.url.resolve(location)
        val dropBody = response.code == 303 ||
            ((response.code == 301 || response.code == 302) && request.method == "POST")
        if (nextUrl == null || nextUrl.scheme != "https" ||
            nextUrl.host.lowercase() != originalHost || nextUrl.port != 443 ||
            nextUrl.username.isNotEmpty() || nextUrl.password.isNotEmpty() ||
            (!dropBody && request.body?.isOneShot() == true)
        ) {
            return response
        }
        redirects++
        response.close()
        request = request.newBuilder().url(nextUrl).apply {
            if (dropBody) {
                method("GET", null)
                removeHeader("Content-Type")
                removeHeader("Content-Length")
            }
        }.build()
    }
}

class LyricsRepository(private val context: Context) {

    /* No automatic redirects (finding 34): hops are followed manually
       by executeSameHostHttpsRedirects, https + original host only.
       The shared derived client (run-3 potong C) also bounds each call
       with a 15 s total callTimeout, so a slow-drip provider body
       cannot pin an IO thread past the caller budgets below. */
    private val httpClient =
        com.ayashii.kuro.data.remote.HttpClientProvider.derivedApiClient(15L)

    /* Byte-budgeted memory cache (finding 35): entry count alone let
       ~50 crafted tracks pin hundreds of MB. sizeOf estimates retained
       string bytes (2 bytes/char + per-line overhead); a single entry
       over MAX_MEM_CACHE_ENTRY_BYTES is not retained at all (see
       putMemCache), so one crafted track cannot flush the cache. */
    private data class MemEntry(val data: LyricsData, val cachedAtMs: Long)

    private val memCache = object : LruCache<String, MemEntry>(MAX_MEM_CACHE_BYTES) {
        override fun sizeOf(key: String, value: MemEntry): Int =
            estimateLyricsBytes(value.data)
    }
    private val negativeCache = LruCache<String, Long>(200)
    /* Verified-empty Musixmatch crowd translations cool down per
       track+language so a song without one does not re-search on every
       playback; DeepL still fills in meanwhile. Errors never write
       this cooldown — they rely on the global circuit breaker below. */
    private val musixmatchTranslationMissAt = LruCache<String, Long>(200)
    private val MUSIXMATCH_TRANSLATION_COOLDOWN_MS = 30 * 60 * 1000L
    /* Run-3 finding 7: a hybrid translation attempt that added no
       translation at all cools down per track+language, so replaying
       the track does not re-upload the whole lyric set to DeepL
       (twice) and Google on every play. In-memory only; a process
       restart retries immediately. Attempts that added at least one
       translation are cached to disk by the callers instead. */
    private val translationFailureAt = LruCache<String, Long>(200)
    private val TRANSLATION_FAILURE_COOLDOWN_MS = 30 * 60 * 1000L
    private val NEGATIVE_CACHE_TTL = 7 * 24 * 60 * 60 * 1000L
    /* Positive cache is not permanent (Batch 3): a synced entry is
       revalidated after 30 days, a plain entry after 24 h so a
       synced version that appears later (or a duration resync) can
       upgrade it instead of plain lyrics being final forever. A
       partial translation shares the short TTL: it is served, but
       never treated as the final translation. */
    private val POSITIVE_CACHE_TTL_SYNCED_MS = 30L * 24L * 60L * 60L * 1000L
    private val POSITIVE_CACHE_TTL_PLAIN_MS = 24L * 60L * 60L * 1000L
    private val TRANSLATION_COMPLETE_RATIO = 0.8
    /* Musixmatch budgets, tighter than the legacy provider budget:
       it is tried first, so a slow answer must not stall the chain. */
    private val MUSIXMATCH_LYRICS_TIMEOUT_MS = 4_000L
    private val MUSIXMATCH_TRANSLATION_TIMEOUT_MS = 5_000L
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
    /* v10: Musixmatch became the primary lyrics/translation provider;
       v9 entries carry no commontrack_id and would bypass it forever,
       so they are discarded once. (v9 itself existed because v8
       language caches could hold English translations stored under
       the requested target language.) */
    private val diskCacheDir = File(appContext.cacheDir, "lyrics_cache_v10").apply {
        mkdirs()
    }
    /* Canonical form resolved once; lyricsCacheFile compares against
       this instead of re-canonicalizing the directory per call. */
    private val diskCacheCanonicalDir: File = diskCacheDir.canonicalFile

    companion object {
        /* Global Musixmatch circuit breaker, shared across tracks and
           across lyrics/translation: a Musixmatch Error skips
           Musixmatch entirely for 10 minutes and goes straight to the
           legacy providers / DeepL. Empty never trips it. One timeout
           exception: a budget timeout shortly after a successful
           token.get is a slow-but-working token, not a Musixmatch
           failure, and does not trip it (see
           shouldTripMusixmatchCircuit). Explicit provider Errors
           (401, rate-limit, malformed payload, token failure) always
           trip it. In-memory only, so a process restart retries
           immediately. */
        private const val MUSIXMATCH_CIRCUIT_BREAKER_MS = 10 * 60 * 1000L

        /* Finding 35: total retained lyrics bytes in memory, and the
           largest single entry worth retaining. A normal song (tens of
           lines, with translation) is tens of KB, so 100 normal
           entries stay far below the budget. */
        private const val MAX_MEM_CACHE_BYTES = 8 * 1024 * 1024
        private const val MAX_MEM_CACHE_ENTRY_BYTES = 2 * 1024 * 1024

        /* Finding 12/36 node budgets (JsonGuard.exceeds),
           sized well above legitimate payloads: LRCLIB get is one
           track object, search is limit=5 candidates; Google
           Translate answers with roughly one segment array per input
           line (<= MAX_LYRIC_LINES); the disk cache holds
           <= MAX_LYRIC_LINES line objects. */
        private const val MAX_LRCLIB_JSON_NODES = 20_000
        private const val MAX_GOOGLE_TRANSLATE_JSON_NODES = 60_000
        private const val MAX_CACHE_JSON_NODES = 50_000
        private const val MAX_LRCLIB_CANDIDATES_EXAMINED = 50

        /* How recent a token success must be for a budget timeout to
           be excused instead of tripping the breaker. */
        private const val MUSIXMATCH_TOKEN_SUCCESS_WINDOW_MS = 60_000L

        /* Hoisted: these patterns used to be recompiled on every
           cleanSearchTerm / lyricsCacheFile / Google-fallback call
           (the tag-only one once per lyric line). Patterns unchanged. */
        private val CACHE_STEM_REGEX = Regex("[^A-Za-z0-9_-]")
        private val CLEAN_PAREN_REGEX = Regex(
            """\((?:official|audio|video|lyric|lyrics|remastered|remaster|hd|4k|hq|visualizer|mv).*?\)""",
            RegexOption.IGNORE_CASE
        )
        private val CLEAN_BRACKET_REGEX = Regex(
            """\[(?:official|audio|video|lyric|lyrics|remastered|remaster|hd|4k|hq|visualizer|mv).*?\]""",
            RegexOption.IGNORE_CASE
        )
        private val CLEAN_FEAT_REGEX = Regex("""\bfeat\..*""", RegexOption.IGNORE_CASE)
        private val CLEAN_FT_REGEX = Regex("""\bft\..*""", RegexOption.IGNORE_CASE)
        private val CLEAN_WHITESPACE_REGEX = Regex("""\s+""")
        private val GOOGLE_TAG_REGEX = Regex(
            """\[\s*\[\s*\[\s*(\d+)\s*\]\s*\]\s*\]\s*([\s\S]*?)(?=(?:\[\s*\[\s*\[\s*\d+\s*\]\s*\]\s*\]|\Z))"""
        )
        private val GOOGLE_TAG_ONLY_REGEX = Regex(
            """^\[\s*\[\s*\[.*\]\s*\]\s*\]$"""
        )

        @Volatile
        private var musixmatchCircuitOpenUntilMs = 0L

        @Volatile
        private var musixmatchCircuitOpenedAtMs = 0L

        @Volatile
        private var musixmatchCircuitFromTimeout = false
    }

    private fun isMusixmatchCircuitOpen(): Boolean {
        if (System.currentTimeMillis() >= musixmatchCircuitOpenUntilMs) return false
        /* A breaker tripped by a budget timeout while token.get was
           still running in the background closes again as soon as that
           fetch lands successfully: the token is cached now, so the
           next track should get to use it instead of waiting out the
           full 10 minutes. A breaker tripped by an explicit Error is
           never closed this way. */
        if (musixmatchCircuitFromTimeout &&
            MusixmatchSource.lastTokenSuccessAtMs > musixmatchCircuitOpenedAtMs
        ) {
            return false
        }
        return true
    }

    private fun tripMusixmatchCircuit(fromTimeout: Boolean) {
        val nowMs = System.currentTimeMillis()
        musixmatchCircuitOpenedAtMs = nowMs
        musixmatchCircuitFromTimeout = fromTimeout
        musixmatchCircuitOpenUntilMs = nowMs + MUSIXMATCH_CIRCUIT_BREAKER_MS
    }

    /* Whether a Musixmatch Error should trip the breaker. Explicit
       provider Errors always do. A caller-budget timeout does too,
       unless a token was successfully fetched within the last
       [MUSIXMATCH_TOKEN_SUCCESS_WINDOW_MS]: then the budget most
       likely went to a slow-but-successful token.get (which now runs
       in the background and is cached for the next track), and
       punishing Musixmatch for 10 minutes would waste exactly that. */
    private fun shouldTripMusixmatchCircuit(timedOut: Boolean): Boolean {
        if (!timedOut) return true
        val lastTokenSuccessAtMs = MusixmatchSource.lastTokenSuccessAtMs
        if (lastTokenSuccessAtMs <= 0L) return true
        val ageMs = System.currentTimeMillis() - lastTokenSuccessAtMs
        return ageMs !in 0..MUSIXMATCH_TOKEN_SUCCESS_WINDOW_MS
    }

    /* A Musixmatch result is final (legacy chain skipped) only when it
       is synced and the subtitle actually covers the song: at least
       4 non-blank lines and, when the duration is known, a last
       timestamp reaching at least 40% of it. Plain or truncated
       Musixmatch lyrics become a fallback candidate instead, so a
       synced legacy result can still win. */
    private fun isMusixmatchFinal(data: LyricsData, durationSeconds: Long): Boolean {
        if (!data.isSynced) return false
        if (data.lines.count { it.text.isNotBlank() } < 4) return false
        if (durationSeconds > 0L) {
            val lastTimestampMs = data.lines.maxOfOrNull { it.timeMs } ?: return false
            if (lastTimestampMs < durationSeconds * 1000L * 2L / 5L) return false
            if (lastTimestampMs > durationSeconds * 1000L + 15_000L) return false
        }
        return true
    }

    private fun estimateLyricsBytes(data: LyricsData): Int {
        var total = 512L +
            (data.trackId.length + data.title.length + data.artist.length) * 2L
        for ((index, line) in data.lines.withIndex()) {
            if (index >= LrcParser.MAX_LYRIC_LINES) break
            total += 64L + (line.text.length + (line.translation?.length ?: 0)) * 2L
        }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /* All memCache writes go through here so oversized crafted entries
       (finding 35) are served/disk-cached but never retained. */
    private fun putMemCache(
        key: String,
        data: LyricsData,
        cachedAtMs: Long = System.currentTimeMillis()
    ) {
        if (data.lines.size > LrcParser.MAX_LYRIC_LINES) return
        if (estimateLyricsBytes(data) > MAX_MEM_CACHE_ENTRY_BYTES) return
        synchronized(memCache) {
            memCache.put(key, MemEntry(data, cachedAtMs))
        }
    }

    private fun getMemCache(key: String): MemEntry? =
        synchronized(memCache) { memCache.get(key) }

    /* Age check that also rejects future timestamps: a clock that
       jumped forward and was corrected must not make an entry
       "fresh" for the whole skew (age would stay negative). */
    private fun isFresh(cachedAtMs: Long, ttlMs: Long): Boolean {
        val ageMs = System.currentTimeMillis() - cachedAtMs
        return ageMs in 0 until ttlMs
    }

    private fun positiveTtlMs(data: LyricsData, translationComplete: Boolean?): Long =
        if (translationComplete == false || !data.isSynced) {
            POSITIVE_CACHE_TTL_PLAIN_MS
        } else {
            POSITIVE_CACHE_TTL_SYNCED_MS
        }

    /* Quality bar for treating a result as final/cacheable: at
       least 4 real lines, and synced timestamps that actually
       cover the song (last line at >=40% of the duration and not
       far past its end). A 1-line syllable candidate or a
       truncated subtitle may be shown as a last resort, but it is
       never written to the positive cache as the answer. */
    private fun isFinalQuality(data: LyricsData, durationSeconds: Long): Boolean {
        if (data.lines.count { it.text.isNotBlank() && !isIntroToken(it.text) } < 4) {
            return false
        }
        if (!data.isSynced) return true
        val lastTimestampMs = data.lines.maxOfOrNull { it.timeMs } ?: return false
        if (lastTimestampMs <= 0L) return false
        if (durationSeconds > 0L) {
            if (lastTimestampMs < durationSeconds * 400L) return false
            if (lastTimestampMs > durationSeconds * 1000L + 15_000L) return false
        }
        return true
    }

    /* A cached entry needs a provider revalidation when it expired,
       when it is plain and the caller now reports a materially
       different duration (the duration-resync path: plain lyrics
       fetched against a wrong duration must get a chance to become
       synced), or when a synced entry no longer covers the known
       duration. The old entry stays as a fallback either way. */
    private fun needsRevalidation(
        data: LyricsData,
        cachedAtMs: Long,
        translationComplete: Boolean?,
        durationSeconds: Long
    ): Boolean {
        if (!isFresh(cachedAtMs, positiveTtlMs(data, translationComplete))) return true
        if (durationSeconds > 0L && data.durationSeconds > 0L &&
            kotlin.math.abs(durationSeconds - data.durationSeconds) >= 3L
        ) {
            return true
        }
        if (data.isSynced && durationSeconds > 0L && !isFinalQuality(data, durationSeconds)) {
            return true
        }
        return false
    }

    /* Identity check for a positive-cache entry: the stored trackId
       must be exactly the requested one (a sanitized-filename
       collision or a planted file must not serve another song),
       and title/artist must not both be unrelated to the request. */
    private fun identityMatches(
        cached: LyricsData,
        trackId: String,
        title: String,
        artist: String
    ): Boolean {
        if (cached.trackId != trackId) return false
        val cachedTitle = MusixmatchSource.normalizeForMatch(cached.title)
        val queryTitle = MusixmatchSource.normalizeForMatch(title)
        if (cachedTitle.isEmpty() || queryTitle.isEmpty()) return true
        val titleSim = MusixmatchSource.similarity(cachedTitle, queryTitle)
        if (titleSim >= 0.5) return true
        val cachedArtist = MusixmatchSource.normalizeForMatch(cached.artist)
        val queryArtist = MusixmatchSource.normalizeForMatch(artist)
        if (cachedArtist.isEmpty() || queryArtist.isEmpty()) return titleSim >= 0.35
        return MusixmatchSource.similarity(cachedArtist, queryArtist) >= 0.5
    }

    private fun translationCompleteness(lines: List<LyricLine>): Double {
        val translatable = lines.filter {
            it.text.isNotBlank() && !isIntroToken(it.text)
        }
        if (translatable.isEmpty()) return 1.0
        val translated = translatable.count { !it.translation.isNullOrBlank() }
        return translated.toDouble() / translatable.size.toDouble()
    }

    private fun clearNegativeCache(trackId: String, emptyMarker: File) {
        synchronized(negativeCache) { negativeCache.remove(trackId) }
        try {
            if (emptyMarker.exists()) emptyMarker.delete()
        } catch (_: Exception) {}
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
        val safeStem = stem.replace(CACHE_STEM_REGEX, "_").take(80)
            .ifBlank { "unknown" }
        val uniqueStem = if (safeStem == stem) safeStem else {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(stem.toByteArray(Charsets.UTF_8))
            safeStem + "_" + digest.take(8).joinToString("") { "%02x".format(it) }
        }
        val file = File(diskCacheDir, "$uniqueStem.$extension")
        return if (file.canonicalFile.parentFile == diskCacheCanonicalDir) file
            else File(diskCacheDir, "unknown.$extension")
    }

    /* Refuses to write a cache file larger than the read cap (finding 11),
       so a crafted payload cannot fill storage via the lyrics cache.
       Prunes first (run-3 finding 5) so every cache write — base,
       language file from getLyrics, and translateLyrics alike — is
       bounded by the same file-count/byte budget, not only the
       lyrics-found path that used to call pruneDiskCacheIfNeeded. */
    /* Atomic cache write (Batch 3): serialize to a temp file in the
       same directory, fsync, then rename over the target. A reader
       therefore only ever sees the old complete file or the new
       complete file, never a truncated one, and a failed write
       leaves the previous good entry untouched. */
    private fun writeLyricsCache(file: File, data: LyricsData): Boolean {
        val serialized = serializeLyricsJson(data)
        if (serialized.toByteArray(Charsets.UTF_8).size > MAX_DISK_CACHE_FILE_BYTES) {
            return false
        }
        pruneDiskCacheIfNeeded()
        val tempFile = File(
            diskCacheDir,
            file.name + ".tmp." + System.nanoTime().toString()
        )
        return try {
            FileOutputStream(tempFile).use { out ->
                out.write(serialized.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (tempFile.renameTo(file)) {
                true
            } else {
                tempFile.delete()
                false
            }
        } catch (_: Exception) {
            try {
                tempFile.delete()
            } catch (_: Exception) {}
            false
        }
    }

    private data class CachedLyrics(
        val data: LyricsData,
        val cachedAtMs: Long,
        val translationComplete: Boolean?,
        val sourceLinesHash: String?
    )

    /* Cache reader: a parse failure, an oversized file, or a
       transient read error only makes the entry unusable for this
       call. The reader never deletes the file — deleting on a
       momentary parse failure used to unlink a file a concurrent
       writer had just replaced, and an identity/TTL-stale entry
       must survive as a fallback until a better result replaces
       it atomically. */
    private fun readCachedLyrics(file: File): CachedLyrics? {
        return try {
            if (!file.exists()) return null
            if (file.length() > MAX_DISK_CACHE_FILE_BYTES) return null
            parseLyricsJson(file.readText(), file.lastModified())
        } catch (_: Exception) {
            null
        }
    }

    init {
        /* Retain the scope/job handle so background cleanup is observable and*/
        /* cancellable, instead of an anonymous fire-and-forget scope.*/
        cleanupScope.launch {
            try {
                for (v in 4..9) {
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

    /* Run-3 finding 6: LRCLIB query tri-state. NotFound is a verified
       miss (HTTP 404); Error is anything that proves nothing about
       whether lyrics exist (non-404 HTTP status, transport failure,
       over-budget/malformed body) and must never feed the negative
       cache. */
    private sealed class LrclibResult<out T> {
        data class Value<T>(val value: T) : LrclibResult<T>()
        object NotFound : LrclibResult<Nothing>()
        object Error : LrclibResult<Nothing>()
    }

    private fun resolveTargetLang(): LyricsLanguage {
        return try {
            SettingsManager.getInstance().lyricsLanguage.value
        } catch (_: Throwable) {
            LyricsLanguage.INDONESIAN
        }
    }

    /* Privacy gates, re-read from settings at every provider stage
       (not trusted from callers): turning lyrics fetch or auto-
       translate off mid-flight must stop the next provider from
       receiving track metadata or lyric text. Fail-closed: if
       settings are unavailable, nothing is sent. */
    private fun lyricsFetchAllowed(): Boolean {
        return try {
            SettingsManager.getInstance().lyricsFetchEnabled.value
        } catch (_: Throwable) {
            false
        }
    }

    private fun translationAllowed(): Boolean {
        return try {
            val settings = SettingsManager.getInstance()
            settings.lyricsFetchEnabled.value && settings.autoTranslate.value
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun getLyrics(
        trackId: String,
        title: String,
        artist: String,
        durationSeconds: Long = 0L,
        autoTranslate: Boolean = false
    ): LyricsData? = withContext(Dispatchers.IO) {
        /* Opt-out wins over every caller and over the cache: with
           lyrics fetch off nothing is fetched, translated, or
           served from mem/disk cache (the ViewModel likewise clears
           displayed lyrics), so opted-out playback never resurfaces
           lyrics. Cached files are left on disk untouched for when
           the user turns fetching back on. */
        if (!lyricsFetchAllowed()) return@withContext null
        /* The caller's flag can only narrow, never widen, what the
           user's settings allow. */
        val translate = autoTranslate && translationAllowed()
        val targetLang = resolveTargetLang()
        val cacheKey = "${trackId}_${targetLang.deeplCode}"
        /* An absurd duration is unknown duration: it must not poison
           matching, coverage checks, or overflow duration*1000. */
        val duration = if (durationSeconds in 1L..86_400L) durationSeconds else 0L

        val langDiskFile = lyricsCacheFile("${trackId}_${targetLang.deeplCode}", "json")
        val baseDiskFile = lyricsCacheFile(trackId, "json")
        val emptyMarker = lyricsCacheFile(trackId, "empty")

        /* Positive cache first, negative cache second: a stale
           negative marker must never mask lyrics that exist, and
           serving a positive entry clears the marker. Entries are
           identity-checked and TTL-checked; a plain/expired entry
           is not served blindly but kept as a fallback while the
           providers get one revalidation chance to upgrade it
           (plain -> synced, wrong duration -> corrected). */
        /* Efisiensi batch 1: cache memori fresh dicek sebelum baca+
           parse dua file disk. Identity tetap dijaga (trackId sama);
           entri mem yang perlu revalidasi jatuh ke jalur disk lama. */
        val memLangEarly = if (translate) getMemCache(cacheKey) else null
        val memBaseEarly = getMemCache(trackId)
        if (translate && memLangEarly != null &&
            identityMatches(memLangEarly.data, trackId, title, artist) &&
            translationCompleteness(memLangEarly.data.lines) > 0.0 &&
            !needsRevalidation(
                memLangEarly.data, memLangEarly.cachedAtMs,
                translationCompleteness(memLangEarly.data.lines) >= TRANSLATION_COMPLETE_RATIO,
                duration
            )
        ) {
            clearNegativeCache(trackId, emptyMarker)
            return@withContext memLangEarly.data
        }
        if (!translate && memBaseEarly != null &&
            identityMatches(memBaseEarly.data, trackId, title, artist) &&
            !needsRevalidation(memBaseEarly.data, memBaseEarly.cachedAtMs, null, duration)
        ) {
            clearNegativeCache(trackId, emptyMarker)
            return@withContext memBaseEarly.data
        }

        val baseCached = readCachedLyrics(baseDiskFile)
            ?.takeIf { identityMatches(it.data, trackId, title, artist) }
        val langCached = if (translate) {
            readCachedLyrics(langDiskFile)
                ?.takeIf { identityMatches(it.data, trackId, title, artist) }
                ?.takeIf { translationCompleteness(it.data.lines) > 0.0 }
                ?.takeIf { cached ->
                    /* A translation of a different base lyric set
                       (e.g. the old plain lines after a synced
                       upgrade) is not this track's translation. */
                    val hash = cached.sourceLinesHash
                    val base = baseCached
                    hash == null || base == null ||
                        hash == sourceLinesHash(base.data.lines)
                }
        } else {
            null
        }

        val memLang = if (translate) getMemCache(cacheKey) else null
        val memBase = getMemCache(trackId)
        if (translate && memLang != null &&
            translationCompleteness(memLang.data.lines) > 0.0 &&
            !needsRevalidation(
                memLang.data, memLang.cachedAtMs,
                translationCompleteness(memLang.data.lines) >= TRANSLATION_COMPLETE_RATIO,
                duration
            )
        ) {
            clearNegativeCache(trackId, emptyMarker)
            return@withContext memLang.data
        }
        if (!translate && memBase != null &&
            !needsRevalidation(memBase.data, memBase.cachedAtMs, null, duration)
        ) {
            clearNegativeCache(trackId, emptyMarker)
            return@withContext memBase.data
        }

        if (!lyricsFetchAllowed()) return@withContext null
        if (translate && langCached != null &&
            !needsRevalidation(
                langCached.data, langCached.cachedAtMs,
                langCached.translationComplete, duration
            )
        ) {
            clearNegativeCache(trackId, emptyMarker)
            putMemCache(cacheKey, langCached.data, langCached.cachedAtMs)
            return@withContext langCached.data
        }

        if (baseCached != null &&
            !needsRevalidation(baseCached.data, baseCached.cachedAtMs, null, duration)
        ) {
            clearNegativeCache(trackId, emptyMarker)
            putMemCache(trackId, baseCached.data, baseCached.cachedAtMs)
            if (!translate) return@withContext baseCached.data
            val translatedLines = hybridTranslateLines(
                baseCached.data.lines, targetLang, baseCached.data.title,
                baseCached.data.artist, baseCached.data.durationSeconds,
                baseCached.data.musixmatchId, baseCached.data.trackId,
                baseCached.data.musixmatchHasTranslations
            )
            val localized = baseCached.data.copy(lines = translatedLines)
            val newCompleteness = translationCompleteness(translatedLines)
            val oldCompleteness = langCached?.let {
                translationCompleteness(it.data.lines)
            } ?: 0.0
            if (langCached != null && newCompleteness < oldCompleteness) {
                /* Retranslation did worse than what is already
                   cached: serve the old translation, keep its file. */
                putMemCache(cacheKey, langCached.data, langCached.cachedAtMs)
                return@withContext langCached.data
            }
            if (newCompleteness > 0.0) {
                /* Partial translations are written flagged as such
                   and expire on the short TTL instead of becoming
                   the permanent final translation. */
                writeLyricsCache(langDiskFile, localized)
                putMemCache(cacheKey, localized)
            }
            return@withContext localized
        }

        /* Stale/plain/expired positive entries become the fallback:
           they are served if revalidation finds nothing better,
           and are only replaced by a final-quality result. */
        var fallbackLyrics: LyricsData? = baseCached?.data
            ?: memBase?.data?.takeIf { identityMatches(it, trackId, title, artist) }
        var fallbackTranslated: LyricsData? = langCached?.data
            ?: memLang?.data?.takeIf {
                identityMatches(it, trackId, title, artist) &&
                    translationCompleteness(it.lines) > 0.0
            }
        if (fallbackLyrics == null && fallbackTranslated != null) {
            fallbackLyrics = fallbackTranslated.copy(
                lines = fallbackTranslated.lines.map { it.copy(translation = null) }
            )
        }

        if (fallbackLyrics == null) {
            /* Negative cache, checked only when no positive entry
               exists. Future timestamps never count as fresh. */
            val negativeAtMs = synchronized(negativeCache) { negativeCache.get(trackId) }
                ?: if (emptyMarker.exists()) emptyMarker.lastModified() else null
            if (negativeAtMs != null && isFresh(negativeAtMs, NEGATIVE_CACHE_TTL)) {
                synchronized(negativeCache) { negativeCache.put(trackId, negativeAtMs) }
                return@withContext null
            }
        }

        /* Re-check after the local cache reads: opt-out may have
           landed while they ran, and no provider may be contacted
           after it. The same re-check repeats before each later
           provider stage below. */
        if (!lyricsFetchAllowed()) return@withContext null

        val cleanTitle = cleanSearchTerm(title)
        val cleanArtist = cleanSearchTerm(artist)

        var lyrics: LyricsData? = null
        /* Plain / low-quality synced Musixmatch result held back as a
           fallback candidate: it only becomes the answer when the
           legacy chain yields nothing synced (see below). */
        var musixmatchFallback: LyricsData? = null
        var lastLrclibResult: LyricsFetchResult? = null
        var lastYoutubeResult: YtmLyricsOutcome? = null
        var lastMusixmatchResult: MusixmatchResult<MusixmatchLyrics>? = null

        /* Hybrid order (Watanabe): Musixmatch first — synced subtitle
           plus crowd translations in one provider — and the legacy
           chain below only when Musixmatch misses, fails, or is not
           good enough to be final. Sequential on purpose:
           speculatively firing every provider would burn quota on
           results that are usually discarded. A budget timeout maps
           to Error so it can never poison the negative cache; it trips
           the global circuit breaker unless a token was just fetched
           successfully (slow-but-working token, see
           shouldTripMusixmatchCircuit), while an explicit provider
           Error always trips it. While the breaker is open Musixmatch
           is skipped entirely; that skip counts as Error for
           negative-cache purposes (never verified-empty) but does not
           extend the breaker. */
        val musixmatchSkippedByCircuit = isMusixmatchCircuitOpen()
        var musixmatchTimedOut = false
        val musixmatchResult = if (musixmatchSkippedByCircuit) {
            MusixmatchResult.Error
        } else {
            withTimeoutOrNull(MUSIXMATCH_LYRICS_TIMEOUT_MS) {
                MusixmatchSource.fetchLyrics(appContext, trackId, cleanTitle, cleanArtist, duration)
            } ?: run {
                musixmatchTimedOut = true
                MusixmatchResult.Error
            }
        }
        lastMusixmatchResult = musixmatchResult
        if (musixmatchResult is MusixmatchResult.Error && !musixmatchSkippedByCircuit &&
            shouldTripMusixmatchCircuit(musixmatchTimedOut)
        ) {
            tripMusixmatchCircuit(fromTimeout = musixmatchTimedOut)
        }
        if (musixmatchResult is MusixmatchResult.Success) {
            val sanitizedLines = LrcParser.sanitizeLines(musixmatchResult.value.data.lines)
                .map { if (it.timeMs < 0L) it.copy(timeMs = 0L) else it }
            if (isValidLyricsLines(sanitizedLines)) {
                val candidate = musixmatchResult.value.data.copy(
                    lines = sanitizedLines,
                    musixmatchId = musixmatchResult.value.commontrackId,
                    durationSeconds = duration,
                    musixmatchHasTranslations = musixmatchResult.value.hasTranslations
                )
                /* Plain Musixmatch must never beat a synced legacy
                   result, and neither may a truncated subtitle. */
                if (isMusixmatchFinal(candidate, duration)) {
                    lyrics = candidate
                } else {
                    musixmatchFallback = candidate
                }
            }
            /* A Success rejected by isValidLyricsLines stays neither
               final nor fallback; lastMusixmatchResult remains Success
               so the negative cache stays blocked below. */
        }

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
           the 7-day negative cache.

           With a Musixmatch fallback candidate held back, only a
           synced legacy result may replace it: a plain Liriqo hit no
           longer cancels LRCLIB (which might still be synced), and
           plain legacy results are discarded in favor of the
           candidate. Without a candidate the old behavior is kept
           exactly — first valid legacy hit wins.

           Search-matched legacy candidates must also pass the
           final-quality bar (enough lines, synced coverage of the
           known duration): a far-off-duration or truncated
           candidate is rejected as Error, so it is neither shown
           nor cached nor counted as verified-empty. */
        if (!lyricsFetchAllowed()) return@withContext null

        fun legacyCandidate(result: LyricsFetchResult): LyricsData? {
            val success = result as? LyricsFetchResult.Success ?: return null
            val sanitizedLines = LrcParser.sanitizeLines(success.data.lines)
            if (!isValidLyricsLines(sanitizedLines)) return null
            val candidate = success.data.copy(
                lines = sanitizedLines,
                durationSeconds = duration
            )
            return candidate.takeIf { isFinalQuality(it, duration) }
        }

        val liriqoResult: LyricsFetchResult? = if (lyrics != null) null else coroutineScope {
            val liriqoDeferred = async(Dispatchers.IO) {
                withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                    fetchFromLiriqo(trackId, title, artist, cleanTitle, cleanArtist, duration)
                } ?: LyricsFetchResult.Error
            }
            val lrclibDeferred = async(Dispatchers.IO) {
                withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                    fetchFromLrclib(trackId, cleanTitle, cleanArtist, title, artist, duration)
                } ?: LyricsFetchResult.Error
            }
            val liriqoRaw = liriqoDeferred.await()
            val liriqoLyrics = legacyCandidate(liriqoRaw)
            val liriqo = if (liriqoRaw is LyricsFetchResult.Success && liriqoLyrics == null) {
                LyricsFetchResult.Error
            } else {
                liriqoRaw
            }
            if (liriqoLyrics != null && (musixmatchFallback == null || liriqoLyrics.isSynced)) {
                lyrics = liriqoLyrics
                lrclibDeferred.cancel()
            } else {
                val lrclibRaw = lrclibDeferred.await()
                val lrclibLyrics = legacyCandidate(lrclibRaw)
                lastLrclibResult = if (
                    lrclibRaw is LyricsFetchResult.Success && lrclibLyrics == null
                ) {
                    LyricsFetchResult.Error
                } else {
                    lrclibRaw
                }
                if (lrclibLyrics != null &&
                    (musixmatchFallback == null || lrclibLyrics.isSynced)
                ) {
                    lyrics = lrclibLyrics
                }
            }
            liriqo
        }

        /* Legacy yielded nothing synced: the held-back Musixmatch
           candidate is the answer (a success, not a miss), and YTM
           is skipped because the candidate already covers plain. */
        if (lyrics == null && musixmatchFallback != null) {
            lyrics = musixmatchFallback
        }

        if (!lyricsFetchAllowed()) return@withContext null

        if (lyrics == null) {
            val ytResult = withTimeoutOrNull(PROVIDER_TIMEOUT_MS) {
                fetchFromYoutubeInternal(trackId, title, artist)
            } ?: YtmLyricsOutcome.Unavailable
            lastYoutubeResult = ytResult
            if (ytResult is YtmLyricsOutcome.Found) {
                lyrics = ytResult.data.copy(durationSeconds = duration)
            }
        }

        /* Opt-out during the last provider call: discard the result
           instead of caching or displaying it. */
        if (!lyricsFetchAllowed()) return@withContext null

        val foundLyrics = lyrics
        if (foundLyrics != null) {
            /* Finding 7: bound the aggregate text before any cache
               write. Musixmatch/Liriqo/LRCLIB lines are already
               sanitized above (idempotent here); the YTM plain-text
               path is not, and the UI sanitizes for display anyway,
               so this only stops crafted YTM text from being
               retained/cached whole. */
            var currentLyrics = foundLyrics.copy(
                lines = LrcParser.sanitizeLines(foundLyrics.lines)
            )
            /* A revalidation that only found plain/low-quality
               lyrics again does not replace a cached entry: the
               cached one (possibly synced) stays the answer. */
            val keepFallback = fallbackLyrics != null &&
                (!isFinalQuality(currentLyrics, duration) ||
                    (fallbackLyrics.isSynced && !currentLyrics.isSynced))
            if (keepFallback) {
                currentLyrics = fallbackLyrics!!
            }
            /* Any success clears the negative cache in memory and
               on disk, even if the positive write below fails. */
            clearNegativeCache(trackId, emptyMarker)
            val cacheable = isFinalQuality(currentLyrics, duration)
            if (cacheable && !keepFallback) {
                writeLyricsCache(
                    baseDiskFile,
                    currentLyrics.copy(
                        lines = currentLyrics.lines.map {
                            it.copy(translation = null)
                        }
                    )
                )
                /* A synced upgrade invalidates a translation of the
                   old line set; it is replaced only by a translation
                   of the new lines below, never served over them. */
                if (fallbackTranslated != null &&
                    sourceLinesHash(fallbackTranslated.lines) !=
                    sourceLinesHash(currentLyrics.lines)
                ) {
                    fallbackTranslated = null
                }
            } else if (keepFallback && !currentLyrics.isSynced && duration > 0L &&
                currentLyrics.durationSeconds != duration
            ) {
                /* Plain entry revalidated against the corrected
                   duration and still plain: record the duration it
                   was checked against so the resync path does not
                   refetch on every play. */
                currentLyrics = currentLyrics.copy(durationSeconds = duration)
                writeLyricsCache(
                    baseDiskFile,
                    currentLyrics.copy(
                        lines = currentLyrics.lines.map {
                            it.copy(translation = null)
                        }
                    )
                )
            }

            val rawLyrics = currentLyrics
            var translatedReady = false
            if (translate && currentLyrics.lines.isNotEmpty()) {
                val translatedLines = hybridTranslateLines(
                    currentLyrics.lines, targetLang, currentLyrics.title,
                    currentLyrics.artist, currentLyrics.durationSeconds,
                    currentLyrics.musixmatchId, currentLyrics.trackId,
                    currentLyrics.musixmatchHasTranslations
                )
                val newCompleteness = translationCompleteness(translatedLines)
                val oldCompleteness = fallbackTranslated?.let {
                    translationCompleteness(it.lines)
                } ?: 0.0
                if (fallbackTranslated != null && newCompleteness < oldCompleteness) {
                    currentLyrics = fallbackTranslated!!
                    translatedReady = true
                } else {
                    currentLyrics = currentLyrics.copy(lines = translatedLines)
                    translatedReady = newCompleteness > 0.0
                    if (translatedReady && (cacheable || keepFallback)) {
                        writeLyricsCache(langDiskFile, currentLyrics)
                    }
                }
            } else if (translate && fallbackTranslated != null) {
                currentLyrics = fallbackTranslated!!
                translatedReady = true
            }
            lyrics = currentLyrics

            if (cacheable || keepFallback) {
                putMemCache(trackId, rawLyrics)
                if (translate && translatedReady) {
                    putMemCache(cacheKey, currentLyrics)
                }
            }
        } else if (fallbackLyrics != null) {
            /* Revalidation found nothing (providers empty or
               erroring): the stale/plain entry is still the best
               answer. It is served, the negative cache is cleared,
               and the in-memory entry is refreshed so this process
               does not refetch on every play; the disk entry keeps
               its old timestamp, so the next process revalidates. */
            clearNegativeCache(trackId, emptyMarker)
            val served = fallbackLyrics!!.copy(
                durationSeconds = if (duration > 0L) {
                    duration
                } else {
                    fallbackLyrics.durationSeconds
                }
            )
            putMemCache(trackId, served)
            lyrics = if (translate) {
                val oldTranslated = fallbackTranslated
                if (oldTranslated != null) {
                    putMemCache(cacheKey, oldTranslated)
                    oldTranslated
                } else {
                    val translatedLines = hybridTranslateLines(
                        served.lines, targetLang, served.title, served.artist,
                        served.durationSeconds, served.musixmatchId,
                        served.trackId, served.musixmatchHasTranslations
                    )
                    val localized = served.copy(lines = translatedLines)
                    if (translationCompleteness(translatedLines) > 0.0) {
                        writeLyricsCache(langDiskFile, localized)
                        putMemCache(cacheKey, localized)
                    }
                    localized
                }
            } else {
                served
            }
        } else {
            /* Negative-cache rules (Batch 3): the 7-day marker is
               written only when every provider that ran verified
               emptiness — Musixmatch Empty, Liriqo Empty, LRCLIB
               Empty, and YTM NotFound. Any Error/Unavailable
               (network failure, 429, 5xx, timeout, circuit-breaker
               skip, rejected wrong/truncated candidate) or a
               rejected Musixmatch Success means emptiness was never
               verified, so nothing is negative-cached and the next
               playback retries. */
            val verifiedEmpty = lastMusixmatchResult is MusixmatchResult.Empty &&
                liriqoResult is LyricsFetchResult.Empty &&
                lastLrclibResult is LyricsFetchResult.Empty &&
                lastYoutubeResult is YtmLyricsOutcome.NotFound
            if (verifiedEmpty) {
                val nowMs = System.currentTimeMillis()
                synchronized(negativeCache) {
                    negativeCache.put(trackId, nowMs)
                }
                try {
                    /* Finding 5: markers count against the same
                       cache budget; prune before creating one so a
                       run of lyric-less tracks cannot accumulate
                       them without bound. Written via temp+rename
                       with the timestamp set before the rename, so
                       a reader never sees a marker with a wrong
                       (just-created) mtime. */
                    pruneDiskCacheIfNeeded()
                    val tempMarker = File(
                        diskCacheDir,
                        emptyMarker.name + ".tmp." + System.nanoTime().toString()
                    )
                    if (tempMarker.createNewFile()) {
                        tempMarker.setLastModified(nowMs)
                        if (!tempMarker.renameTo(emptyMarker)) {
                            tempMarker.delete()
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        if (lyrics != null && !lyricsFetchAllowed()) return@withContext null
        lyrics
    }

    private fun pruneDiskCacheIfNeeded() {
        try {
            val files = diskCacheDir.listFiles() ?: return
            var totalBytes = files.sumOf { it.length() }
            var remaining = files.size
            /* >=, not >: callers prune immediately before writing a
               new file/marker, so pruning only past 500 would still
               let every write land at 501. */
            if (remaining >= 500 || totalBytes > MAX_DISK_CACHE_TOTAL_BYTES) {
                /* Files touched in the last minute are exempt: they
                   may be a concurrent writer's temp file or an entry
                   another coroutine just renamed into place. */
                val pruneCutoffMs = System.currentTimeMillis() - 60_000L
                for (file in files.sortedBy { it.lastModified() }) {
                    if (file.lastModified() > pruneCutoffMs) continue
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
            .replace(CLEAN_PAREN_REGEX, "")
            .replace(CLEAN_BRACKET_REGEX, "")
            .replace(CLEAN_FEAT_REGEX, "")
            .replace(CLEAN_FT_REGEX, "")
            .replace(CLEAN_WHITESPACE_REGEX, " ")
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
            val res = queryLiriqoApi(url, trackId, title, artist, durationMs, trackId)
            if (res is LyricsFetchResult.Success) return@withContext res
            if (res is LyricsFetchResult.Error) sawError = true
        }

        val directUrl = buildLiriqoSearchUrl(title, artist, durationSeconds)
        val directRes = queryLiriqoApi(directUrl, trackId, title, artist, durationMs, null)
        if (directRes is LyricsFetchResult.Success) return@withContext directRes
        if (directRes is LyricsFetchResult.Error) sawError = true

        if (cleanTitle != title || cleanArtist != artist) {
            val cleanUrl = buildLiriqoSearchUrl(cleanTitle, cleanArtist, durationSeconds)
            val cleanRes = queryLiriqoApi(cleanUrl, trackId, title, artist, durationMs, null)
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
        durationMs: Long,
        expectedVideoId: String?
    ): LyricsFetchResult {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                .header("Accept", "application/json")
                .get()
                .build()

            val (code, body) = executeSameHostHttpsRedirects(httpClient, request).use { resp ->
                resp.code to readBodyCapped(resp.body)
            }

            if (code == 200 && !body.isNullOrBlank() &&
                JsonGuard.exceeds(body, JsonGuard.MAX_JSON_DEPTH, 200_000)
            ) {
                /* Finding 12: over-nested/over-large provider JSON is
                   a malformed response (Error, never verified-empty),
                   rejected before either parser recurses on it. */
                LyricsFetchResult.Error
            } else if (code == 200 && !body.isNullOrBlank()) {
                /* Classify before parsing lyrics: a body that is not
                   the documented shape (no tracks array) or that
                   answers a videoId query with a different video is
                   Error, not verified-empty. Only an actually-empty
                   tracks array, or tracks with no usable lines, is
                   Empty. */
                val root = try {
                    JSONObject(body)
                } catch (_: Exception) {
                    null
                }
                val tracks = root?.optJSONArray("tracks")
                val responseVideoId = root?.optString("videoId", "")?.take(64)
                when {
                    root == null || tracks == null -> LyricsFetchResult.Error
                    expectedVideoId != null && !responseVideoId.isNullOrBlank() &&
                        responseVideoId != expectedVideoId ->
                        LyricsFetchResult.Error
                    tracks.length() == 0 -> LyricsFetchResult.Empty
                    else -> {
                        val lyricsData =
                            com.ayashii.kuro.data.native.KuroNativeCore.parseLiriqo(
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
                    }
                }
            } else if (code == 404) {
                LyricsFetchResult.Empty
            } else {
                /* 400/401/403/429/5xx and transport failures prove
                   nothing about whether lyrics exist: Error, never
                   negative-cached. */
                LyricsFetchResult.Error
            }
        } catch (e: CancellationException) {
            /* Provider timeout / track skip: must propagate so the
               timeout budget actually stops this provider instead of
               being swallowed as a fetch error and retrying variants. */
            throw e
        } catch (_: StackOverflowError) {
            LyricsFetchResult.Error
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

        /* Finding 6: an exact-get Error still falls through to search
           (it may find the lyrics anyway), but if search then proves
           nothing usable the outcome stays Error, never verified-
           empty, so no 7-day negative cache is written. Only 404 /
           an actually-empty search with no prior error is Empty. */
        var sawError = false
        /* A candidate that exists but fails identity matching is
           not verified absence: it blocks the negative cache
           (Error) even if the search below comes back empty. */
        var sawRejectedCandidate = false
        when (val exact = queryLrclibGet(cleanTitle, cleanArtist, durationSeconds)) {
            is LrclibResult.Value -> {
                if (lrclibCandidateMatches(
                        exact.value, cleanTitle, cleanArtist, title, artist,
                        durationSeconds
                    )
                ) {
                    return@withContext buildLrclibResult(
                        exact.value, trackId = trackId, title = title, artist = artist
                    )
                }
                sawRejectedCandidate = true
            }
            LrclibResult.Error -> sawError = true
            LrclibResult.NotFound -> Unit
        }

        val candidates = when (val search = queryLrclibSearch(cleanTitle, cleanArtist)) {
            is LrclibResult.Value -> search.value
            LrclibResult.Error -> return@withContext LyricsFetchResult.Error
            LrclibResult.NotFound -> return@withContext if (sawError || sawRejectedCandidate) {
                LyricsFetchResult.Error
            } else {
                LyricsFetchResult.Empty
            }
        }
        if (candidates.isEmpty()) {
            return@withContext if (sawError || sawRejectedCandidate) {
                LyricsFetchResult.Error
            } else {
                LyricsFetchResult.Empty
            }
        }

        val best = pickBestLrclibCandidate(
            candidates, cleanTitle, cleanArtist, title, artist, durationSeconds
        ) ?: return@withContext LyricsFetchResult.Error
        val result = buildLrclibResult(best, trackId = trackId, title = title, artist = artist)
        if ((sawError || sawRejectedCandidate) && result is LyricsFetchResult.Empty) {
            LyricsFetchResult.Error
        } else {
            result
        }
    }

    private suspend fun queryLrclibGet(
        trackName: String,
        artistName: String,
        durationSeconds: Long
    ): LrclibResult<JSONObject> {
        val sb = StringBuilder("https://lrclib.net/api/get?track_name=")
            .append(encode(trackName))
            .append("&artist_name=")
            .append(encode(artistName))
            .append("&album_name=")
        if (durationSeconds > 0) {
            sb.append("&duration=").append(durationSeconds)
        }
        val body = when (val response = queryLrclibUrl(sb.toString())) {
            is LrclibResult.Value -> response.value
            LrclibResult.NotFound -> return LrclibResult.NotFound
            LrclibResult.Error -> return LrclibResult.Error
        }
        /* Findings 12/36-class: depth + node budget before the DOM.
           Over-budget is malformed (Error), not verified-empty. */
        if (JsonGuard.exceeds(body, JsonGuard.MAX_JSON_DEPTH, MAX_LRCLIB_JSON_NODES)
        ) return LrclibResult.Error
        return try {
            val obj = JSONObject(body)
            if (obj.has("syncedLyrics") || obj.has("plainLyrics")) {
                LrclibResult.Value(obj)
            } else {
                /* A 200 without either lyrics field is not the
                   documented shape: malformed, not a verified miss. */
                LrclibResult.Error
            }
        } catch (_: StackOverflowError) {
            LrclibResult.Error
        } catch (_: Exception) {
            LrclibResult.Error
        }
    }

    private suspend fun queryLrclibSearch(
        trackName: String,
        artistName: String
    ): LrclibResult<List<JSONObject>> {
        val url = "https://lrclib.net/api/search?track_name=" + encode(trackName) +
            "&artist_name=" + encode(artistName) + "&limit=5"
        val body = when (val response = queryLrclibUrl(url)) {
            is LrclibResult.Value -> response.value
            LrclibResult.NotFound -> return LrclibResult.NotFound
            LrclibResult.Error -> return LrclibResult.Error
        }
        if (JsonGuard.exceeds(body, JsonGuard.MAX_JSON_DEPTH, MAX_LRCLIB_JSON_NODES)
        ) return LrclibResult.Error
        return try {
            val arr = JSONArray(body)
            val out = mutableListOf<JSONObject>()
            /* limit=5 was requested; examine a bounded prefix only. */
            for (i in 0 until minOf(arr.length(), MAX_LRCLIB_CANDIDATES_EXAMINED)) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.has("syncedLyrics") || obj.has("plainLyrics")) {
                    out.add(obj)
                }
            }
            /* A well-formed array with no usable candidate is a
               verified miss: Value(emptyList), mapped to Empty by
               the caller when no earlier error occurred. */
            LrclibResult.Value(out)
        } catch (_: StackOverflowError) {
            LrclibResult.Error
        } catch (_: Exception) {
            LrclibResult.Error
        }
    }

    private suspend fun queryLrclibUrl(url: String): LrclibResult<String> {
        return try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", LRCLIB_USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            executeSameHostHttpsRedirects(httpClient, request).use { resp ->
                when {
                    resp.code == 404 -> LrclibResult.NotFound
                    resp.code != 200 -> LrclibResult.Error
                    else -> {
                        /* A blank/null 200 body (or readBodyCapped
                           throwing past the byte cap) is malformed,
                           not verified-empty. */
                        val body = readBodyCapped(resp.body)
                        if (body.isNullOrBlank()) {
                            LrclibResult.Error
                        } else {
                            LrclibResult.Value(body)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            LrclibResult.Error
        } catch (_: Exception) {
            LrclibResult.Error
        }
    }

    /* Identity gate for an LRCLIB candidate, mirroring the
       Musixmatch gates: title/artist similarity, version markers
       (live/remix/...) must agree, an instrumental entry never
       matches, and a known duration differing by more than 12 s
       is a different edit and is rejected outright — the old code
       fell back to the first candidate however far its duration
       was, and that wrong-song lyric was then cached permanently.
       A candidate with no duration only matches on a near-exact
       title+artist. */
    private fun lrclibCandidateMatches(
        candidate: JSONObject,
        cleanTitle: String,
        cleanArtist: String,
        rawTitle: String,
        rawArtist: String,
        durationSeconds: Long
    ): Boolean {
        if (candidate.optBoolean("instrumental", false)) return false
        val candidateTitle = candidate.optString("trackName", "").take(500)
        val candidateArtist = candidate.optString("artistName", "").take(500)
        if (candidateTitle.isBlank()) return false
        if (MusixmatchSource.versionMarkers("$rawTitle $rawArtist") !=
            MusixmatchSource.versionMarkers("$candidateTitle $candidateArtist")
        ) {
            return false
        }
        val titleSim = MusixmatchSource.similarity(
            MusixmatchSource.normalizeForMatch(cleanTitle),
            MusixmatchSource.normalizeForMatch(candidateTitle)
        )
        if (titleSim < 0.70) return false
        val artistSim = if (cleanArtist.isBlank() || candidateArtist.isBlank()) {
            null
        } else {
            MusixmatchSource.similarity(
                MusixmatchSource.normalizeForMatch(cleanArtist),
                MusixmatchSource.normalizeForMatch(candidateArtist)
            )
        }
        if (artistSim != null && artistSim < 0.60) return false
        if (artistSim == null && cleanArtist.isNotBlank() && titleSim < 0.95) {
            return false
        }
        val candidateDuration = candidate.optDouble("duration", 0.0)
        if (durationSeconds > 0L) {
            if (candidateDuration > 0.0) {
                if (kotlin.math.abs(candidateDuration - durationSeconds) > 12.0) {
                    return false
                }
            } else if (titleSim < 0.95 || (artistSim != null && artistSim < 0.85)) {
                return false
            }
        }
        return true
    }

    private fun pickBestLrclibCandidate(
        candidates: List<JSONObject>,
        cleanTitle: String,
        cleanArtist: String,
        rawTitle: String,
        rawArtist: String,
        durationSeconds: Long
    ): JSONObject? {
        val pool = candidates.filter {
            lrclibCandidateMatches(
                it, cleanTitle, cleanArtist, rawTitle, rawArtist, durationSeconds
            )
        }
        if (pool.isEmpty()) return null
        return pool.maxByOrNull { candidate ->
            val syncedBonus =
                if (candidate.optString("syncedLyrics", "").isNotBlank()) 2.0 else 0.0
            val titleSim = MusixmatchSource.similarity(
                MusixmatchSource.normalizeForMatch(cleanTitle),
                MusixmatchSource.normalizeForMatch(
                    candidate.optString("trackName", "").take(500)
                )
            )
            val candidateDuration = candidate.optDouble("duration", 0.0)
            val durationPenalty = if (durationSeconds > 0L && candidateDuration > 0.0) {
                kotlin.math.abs(candidateDuration - durationSeconds).coerceAtMost(12.0) / 24.0
            } else {
                0.25
            }
            syncedBonus + titleSim - durationPenalty
        }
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
        } catch (_: StackOverflowError) {
            LyricsFetchResult.Error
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
        } catch (_: StackOverflowError) {
            YtmLyricsOutcome.Unavailable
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
        /* Retranslate entry point (language change, Translate
           toggle): with lyrics fetch or auto-translate off, return
           the input untouched — no provider upload and no cached
           translation served. Callers that mean "translate now"
           (the lyrics sheet toggle/language picker) turn
           auto-translate on before calling, so they still work. */
        if (!translationAllowed()) return@withContext lyrics
        val cacheKey = "${lyrics.trackId}_${targetLang.deeplCode}"
        val langDiskFile = lyricsCacheFile("${lyrics.trackId}_${targetLang.deeplCode}", "json")
        /* The previously cached translation for this exact line set
           is the floor: a failed or worse retranslation serves it
           and never deletes or overwrites it. The reader does not
           delete on parse failure/oversize either. */
        val oldCached = readCachedLyrics(langDiskFile)
            ?.takeIf { it.data.trackId == lyrics.trackId }
            ?.takeIf { translationCompleteness(it.data.lines) > 0.0 }
            ?.takeIf { cached ->
                val hash = cached.sourceLinesHash
                if (hash != null) {
                    hash == sourceLinesHash(lyrics.lines)
                } else {
                    cached.data.lines.size == lyrics.lines.size &&
                        cached.data.lines.indices.all { idx ->
                            cached.data.lines[idx].text == lyrics.lines[idx].text
                        }
                }
            }
        if (oldCached != null &&
            translationCompleteness(oldCached.data.lines) >= TRANSLATION_COMPLETE_RATIO &&
            isFresh(
                oldCached.cachedAtMs,
                positiveTtlMs(oldCached.data, oldCached.translationComplete)
            )
        ) {
            putMemCache(cacheKey, oldCached.data, oldCached.cachedAtMs)
            return@withContext oldCached.data
        }

        val translatedLines = hybridTranslateLines(
            lyrics.lines, targetLang, lyrics.title, lyrics.artist,
            lyrics.durationSeconds, lyrics.musixmatchId, lyrics.trackId,
            lyrics.musixmatchHasTranslations
        )
        if (!translationAllowed()) return@withContext lyrics
        val newCompleteness = translationCompleteness(translatedLines)
        val oldCompleteness = oldCached?.let {
            translationCompleteness(it.data.lines)
        } ?: 0.0
        if (oldCached != null && newCompleteness < oldCompleteness) {
            putMemCache(cacheKey, oldCached.data, oldCached.cachedAtMs)
            return@withContext oldCached.data
        }
        if (newCompleteness <= 0.0) {
            /* Nothing translated: hand back the input exactly as it
               arrived instead of a copy with translations stripped. */
            return@withContext lyrics
        }
        val result = lyrics.copy(lines = translatedLines)
        putMemCache(cacheKey, result)
        /* Partial results are cached flagged incomplete on the
           short TTL, so they are retried later instead of being
           final; complete results get the normal positive TTL. */
        writeLyricsCache(langDiskFile, result)
        result
    }

    private val DEEPL_ENDPOINTS = listOf(
        "https://oneshot.fal.free.deepl.com/v1/translate",
        "https://oneshot.kef.free.deepl.com/v1/translate"
    )
    private val DEEPL_USER_AGENT = "DeepL/26.41.0 (com.deepl.mobiletranslator; build:264100; Android 14)"

    /* Finding 7 wrapper around the hybrid translation below: the
       input is aggregate-capped by sanitizeLines before anything is
       uploaded, the result is re-sanitized so retained translation
       text is aggregate-capped too (per-line caps alone allowed
       ~4M chars from a crafted response), and an attempt that added
       no translation cools down per track+language instead of
       re-uploading the lyric set on every play. Cancellation
       propagates without recording a failure. */
    private suspend fun hybridTranslateLines(
        lines: List<LyricLine>,
        targetLang: LyricsLanguage,
        title: String,
        artist: String,
        durationSeconds: Long,
        commontrackId: Long?,
        trackId: String,
        musixmatchHasTranslations: Boolean?
    ): List<LyricLine> {
        val cleanInput = LrcParser.sanitizeLines(lines)
        if (cleanInput.isEmpty()) return emptyList()
        /* Final choke point for every translation provider
           (Musixmatch crowd, DeepL, Google): re-read settings here
           so an opt-out that landed after getLyrics/translateLyrics
           started still stops the upload. No failure cooldown is
           recorded — this was a refusal, not a provider failure. */
        if (!translationAllowed()) return cleanInput
        val failureKey = if (trackId.isBlank()) {
            null
        } else {
            "${trackId}_${targetLang.deeplCode}"
        }
        val failedAt = failureKey?.let { key ->
            synchronized(translationFailureAt) {
                translationFailureAt.get(key)
            }
        }
        if (failedAt != null && isFresh(failedAt, TRANSLATION_FAILURE_COOLDOWN_MS)) {
            return cleanInput
        }
        val result = LrcParser.sanitizeLines(
            hybridTranslateLinesInternal(
                cleanInput, targetLang, title, artist, durationSeconds,
                commontrackId, trackId, musixmatchHasTranslations
            )
        )
        failureKey?.let { key ->
            val addedTranslation = result.indices.any { idx ->
                !result[idx].translation.isNullOrBlank() &&
                    cleanInput.getOrNull(idx)?.translation.isNullOrBlank()
            }
            synchronized(translationFailureAt) {
                if (addedTranslation) {
                    translationFailureAt.remove(key)
                } else {
                    translationFailureAt.put(key, System.currentTimeMillis())
                }
            }
        }
        return result
    }

    /* Hybrid translation: Musixmatch crowd translation first (aligned
       per line onto the synced lines), legacy DeepL/Google only for
       lines Musixmatch left blank, and for everything when Musixmatch
       misses, errors, or the language is unsupported.
       - hasTranslations == false: known-absent, skip the Musixmatch
         request entirely and go straight to DeepL, with no cooldown
         written (the flag is already the durable answer).
       - Circuit breaker open: straight to DeepL, no request.
       - Empty miss: 30-minute per track+language cooldown so playback
         does not re-search a song with no crowd translation.
       - Error: trips the global circuit breaker. A 5 s budget
         timeout right after a successful token fetch is excused
         instead (see shouldTripMusixmatchCircuit). The wrapper
         above additionally cools down the whole attempt when it
         added no translation at all (finding 7). */
    private suspend fun hybridTranslateLinesInternal(
        lines: List<LyricLine>,
        targetLang: LyricsLanguage,
        title: String,
        artist: String,
        durationSeconds: Long,
        commontrackId: Long?,
        trackId: String,
        musixmatchHasTranslations: Boolean?
    ): List<LyricLine> {
        val cleanInput = LrcParser.sanitizeLines(lines)
        if (cleanInput.isEmpty()) return emptyList()
        if (MusixmatchSource.musixmatchLanguageCode(targetLang) == null) {
            return translateLines(cleanInput, targetLang)
        }
        if (musixmatchHasTranslations == false) {
            return translateLines(cleanInput, targetLang)
        }
        if (isMusixmatchCircuitOpen()) {
            return translateLines(cleanInput, targetLang)
        }
        val missKey = "${trackId}_${targetLang.deeplCode}"
        val missAt = synchronized(musixmatchTranslationMissAt) {
            musixmatchTranslationMissAt.get(missKey)
        }
        if (missAt != null && isFresh(missAt, MUSIXMATCH_TRANSLATION_COOLDOWN_MS)) {
            return translateLines(cleanInput, targetLang)
        }
        var musixmatchTimedOut = false
        val result = withTimeoutOrNull(MUSIXMATCH_TRANSLATION_TIMEOUT_MS) {
            MusixmatchSource.fetchTranslation(
                appContext, commontrackId, cleanSearchTerm(title), cleanSearchTerm(artist),
                durationSeconds, targetLang
            )
        } ?: run {
            musixmatchTimedOut = true
            MusixmatchResult.Error
        }
        if (result is MusixmatchResult.Error) {
            if (shouldTripMusixmatchCircuit(musixmatchTimedOut)) {
                tripMusixmatchCircuit(fromTimeout = musixmatchTimedOut)
            }
            return translateLines(cleanInput, targetLang)
        }
        val aligned = (result as? MusixmatchResult.Success)?.let {
            MusixmatchSource.align(cleanInput, it.value)
        }
        if (aligned == null || aligned.none { !it.translation.isNullOrBlank() }) {
            /* Empty, or pairs that aligned to nothing usable: a
               verified miss for this track+language. */
            synchronized(musixmatchTranslationMissAt) {
                musixmatchTranslationMissAt.put(missKey, System.currentTimeMillis())
            }
            return translateLines(cleanInput, targetLang)
        }
        val blankIndexes = aligned.indices.filter { aligned[it].translation.isNullOrBlank() }
        if (blankIndexes.isEmpty()) return aligned
        val filled = translateLines(blankIndexes.map { aligned[it] }, targetLang)
        if (filled.size != blankIndexes.size) return aligned
        val merged = aligned.toMutableList()
        blankIndexes.forEachIndexed { i, lineIndex ->
            val fill = filled[i].translation
            if (!fill.isNullOrBlank()) {
                merged[lineIndex] = merged[lineIndex].copy(translation = fill)
            }
        }
        return merged
    }

    private suspend fun translateLines(lines: List<LyricLine>, targetLang: LyricsLanguage): List<LyricLine> {
        val cleanInput = LrcParser.sanitizeLines(lines)
        if (cleanInput.isEmpty()) return emptyList()
        /* DeepL/Google stage gate: opt-out during the Musixmatch
           crowd-translation stage must not fall through to here. */
        if (!translationAllowed()) return cleanInput

        val rawTexts = cleanInput.map { it.text }
        val payload = com.ayashii.kuro.data.native.KuroNativeCore.buildDeepLRequestPayload(rawTexts, targetLang.deeplCode)

        /* DeepL has no Thai target: the endpoint silently answers in
           English instead of erroring, so go straight to the Google
           fallback for it rather than caching English as Thai. */
        val deeplEndpoints = if (targetLang == LyricsLanguage.THAI) emptyList() else DEEPL_ENDPOINTS
        /* A partial answer (fewer translations than lines, or most
           lines blank/identical) is not success: keep the best
           partial as a fallback but still try the next endpoint
           and Google, instead of caching the first partial as the
           final translation. */
        var bestPartial: List<LyricLine>? = null
        var bestPartialCompleteness = 0.0
        for (endpoint in deeplEndpoints) {
            if (!translationAllowed()) return cleanInput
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

                executeSameHostHttpsRedirects(httpClient, req).use { resp ->
                    if (resp.isSuccessful) {
                        val respBody = readBodyCapped(resp.body).orEmpty()
                        val translatedTexts = com.ayashii.kuro.data.native.KuroNativeCore.parseDeepLResponseTranslations(respBody)
                        if (translatedTexts.isNotEmpty()) {
                            return@withTimeoutOrNull cleanInput.mapIndexed { idx, line ->
                                /* Finding 35: cap retained translation
                                   text like lyric text. */
                                val trans = translatedTexts.getOrNull(idx)?.trim()
                                    ?.take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                                val validTrans = if (!trans.isNullOrBlank() && !trans.equals(line.text.trim(), ignoreCase = true) && !LrcParser.isJunkOrCreditLine(trans)) trans else null
                                line.copy(translation = validTrans)
                            }
                        }
                    }
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: StackOverflowError) {
                null
            } catch (e: Exception) {
                Log.d("LyricsRepository", "DeepL endpoint $endpoint error: ${e.message}")
                null
            }
            }
            if (deeplResult != null) {
                val completeness = translationCompleteness(deeplResult)
                if (completeness >= 0.9) return deeplResult
                if (completeness > bestPartialCompleteness) {
                    bestPartial = deeplResult
                    bestPartialCompleteness = completeness
                }
            }
        }

        if (!translationAllowed()) return cleanInput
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

            executeSameHostHttpsRedirects(httpClient, req).use { resp ->
                if (resp.isSuccessful) {
                    val googleBody = readBodyCapped(resp.body).orEmpty()
                    /* Findings 12/36: depth + node budget before the
                       JSONArray DOM; only segment 0 is ever used. */
                    if (JsonGuard.exceeds(
                            googleBody, JsonGuard.MAX_JSON_DEPTH,
                            MAX_GOOGLE_TRANSLATE_JSON_NODES
                        )
                    ) {
                        throw IOException("Google Translate response exceeds JSON budget")
                    }
                    val jsonArr = JSONArray(googleBody)
                    val segments = jsonArr.optJSONArray(0)
                    if (segments != null) {
                        val sb = StringBuilder()
                        /* Bounded segment scan and joined-text size:
                           at most one capped translation per input
                           line (plus its [[[idx]]] tag) is usable,
                           and never more than twice the aggregate
                           lyric budget plus tags (findings 7/8) — a
                           many-short-lines input no longer admits a
                           ~4M-char joined text for the scans below.
                           Normal inputs keep the old per-line cap. */
                        val maxTranslatedChars = minOf(
                            cleanInput.size *
                                (LrcParser.MAX_LYRIC_TEXT_LENGTH + 16),
                            LrcParser.MAX_TOTAL_LYRIC_TEXT_LENGTH * 2 +
                                cleanInput.size * 16
                        )
                        for (i in 0 until minOf(segments.length(), 10_000)) {
                            if (sb.length >= maxTranslatedChars) break
                            val seg = segments.optJSONArray(i)
                            if (seg != null && !seg.isNull(0)) {
                                sb.append(
                                    seg.optString(0, "")
                                        .take(maxTranslatedChars - sb.length)
                                )
                            }
                        }
                        val fullTranslated = sb.toString()

                        val translatedMap = mutableMapOf<Int, String>()
                        /* Lazy scan, only in-range indexes retained
                           (finding 35 cap per line), stop once every
                           input line has a translation. Skipped
                           entirely when no '[' exists (finding 8:
                           a whitespace-only response goes straight
                           to the linear delimiter scan below). */
                        val tagMatches = if (fullTranslated.indexOf('[') >= 0) {
                            GOOGLE_TAG_REGEX.findAll(fullTranslated)
                        } else {
                            emptySequence<MatchResult>()
                        }
                        for (m in tagMatches) {
                            if (translatedMap.size >= cleanInput.size) break
                            val idx = m.groupValues[1].toIntOrNull()
                            if (idx != null && idx in cleanInput.indices) {
                                translatedMap[idx] = m.groupValues[2].trim()
                                    .take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                            }
                        }

                        if (translatedMap.isNotEmpty()) {
                            return@withTimeoutOrNull cleanInput.mapIndexed { idx, line ->
                                val trans = translatedMap[idx]
                                val validTrans = if (!trans.isNullOrBlank() && !trans.equals(line.text.trim(), ignoreCase = true) && !LrcParser.isJunkOrCreditLine(trans)) trans else null
                                line.copy(translation = validTrans)
                            }
                        }

                        /* Finding 8: linear delimiter scan instead
                           of the old regex, whose leading \s* made
                           matching quadratic on a whitespace-only
                           response (and withTimeoutOrNull cannot
                           interrupt CPU-bound regex matching). Only
                           the first cleanInput.size blocks are read. */
                        val translatedBlocks = splitGoogleTranslatedBlocks(
                            fullTranslated, cleanInput.size
                        ) ?: fullTranslated.lineSequence().map {
                            it.trim().take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                        }.filter { it.isNotEmpty() }.take(cleanInput.size).toList()

                        return@withTimeoutOrNull cleanInput.mapIndexed { idx, line ->
                            val trans = translatedBlocks.getOrNull(idx)?.trim()
                            val validTrans = if (!trans.isNullOrBlank() && !trans.equals(line.text.trim(), ignoreCase = true) && !trans.matches(GOOGLE_TAG_ONLY_REGEX) && !LrcParser.isJunkOrCreditLine(trans)) trans else null
                            line.copy(translation = validTrans)
                        }
                    }
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            null
        } catch (e: Exception) {
            Log.d("LyricsRepository", "Fallback translation error: ${e.message}")
            null
        }
        }
        if (googleResult != null) {
            val completeness = translationCompleteness(googleResult)
            if (completeness >= 0.9) return googleResult
            if (completeness > bestPartialCompleteness) {
                bestPartial = googleResult
                bestPartialCompleteness = completeness
            }
        }
        return bestPartial ?: cleanInput
    }

    /* Linear-time equivalent of the old Google delimiter regex
       (?:\r?\n)?\s*(?:~[\s~]+~|\[\s*\[\s*\[\s*\d+\s*\]\s*\]\s*\])\s*(?:\r?\n)?
       (run-3 finding 8). Surrounding whitespace/newlines need no
       matching of their own because every block is trimmed, so the
       scan only looks for the two delimiter cores: a '~' run that
       closes with another '~', or a [[[digits]]] tag (whitespace
       inside the tag is bounded, as Google only ever inserts a
       space or two). Each character is examined a bounded number of
       times — a whitespace-only response is one pass — unlike the
       regex, whose leading \s* retried a full whitespace scan at
       every start position. Returns null when no delimiter exists,
       so the caller falls back to plain line splitting. */
    private fun splitGoogleTranslatedBlocks(text: String, maxBlocks: Int): List<String>? {
        val blocks = mutableListOf<String>()
        var foundDelimiter = false
        var usableBlocks = 0
        var blockStart = 0
        var i = 0
        fun finish(): List<String> = blocks.map {
            it.trim().take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
        }.filter { it.isNotEmpty() }.take(maxBlocks)
        while (i < text.length) {
            when (text[i]) {
                '~' -> {
                    /* Scan the contiguous [\s~] run once. It is a
                       delimiter only when a closing '~' appears with
                       at least one [\s~] char between it and the
                       opener (~[\s~]+~); the greedy regex consumed
                       through the last '~' of the run. */
                    var j = i + 1
                    var lastTilde = -1
                    while (j < text.length &&
                        (text[j] == '~' || text[j].isWhitespace())
                    ) {
                        if (text[j] == '~') lastTilde = j
                        j++
                    }
                    if (lastTilde >= i + 2) {
                        val block = text.substring(blockStart, i)
                        blocks.add(block)
                        if (block.isNotBlank()) usableBlocks++
                        foundDelimiter = true
                        i = lastTilde + 1
                        blockStart = i
                        /* Only the first maxBlocks blocks are read. */
                        if (usableBlocks >= maxBlocks) return finish()
                    } else {
                        /* No closing '~' in this run, and the run
                           holds no '[' either: skip it whole. */
                        i = j
                    }
                }
                '[' -> {
                    val tagEnd = googleTagDelimiterEnd(text, i)
                    if (tagEnd > i) {
                        val block = text.substring(blockStart, i)
                        blocks.add(block)
                        if (block.isNotBlank()) usableBlocks++
                        foundDelimiter = true
                        i = tagEnd
                        blockStart = i
                        if (usableBlocks >= maxBlocks) return finish()
                    } else {
                        i++
                    }
                }
                else -> i++
            }
        }
        if (!foundDelimiter) return null
        blocks.add(text.substring(blockStart))
        return finish()
    }

    /* End index (exclusive) of a [[[digits]]] tag starting at
       [start], allowing bounded whitespace between the brackets and
       digits exactly as the old regex's \s* gaps did, or -1 when
       [start] does not begin such a tag. The gap bound keeps a
       failed attempt O(1), so scanning stays linear. */
    private fun googleTagDelimiterEnd(text: String, start: Int): Int {
        var pos = start
        repeat(3) {
            if (pos >= text.length || text[pos] != '[') return -1
            pos++
            pos = skipBoundedWhitespace(text, pos) ?: return -1
        }
        val digitsStart = pos
        while (pos < text.length && text[pos].isDigit()) pos++
        if (pos == digitsStart) return -1
        repeat(3) {
            pos = skipBoundedWhitespace(text, pos) ?: return -1
            if (pos >= text.length || text[pos] != ']') return -1
            pos++
        }
        return pos
    }

    /* Skips at most 16 whitespace chars from [start]; null when the
       run is longer (not a mangled tag gap, and refusing it is what
       keeps googleTagDelimiterEnd attempts bounded). */
    private fun skipBoundedWhitespace(text: String, start: Int): Int? {
        var pos = start
        var skipped = 0
        while (pos < text.length && text[pos].isWhitespace()) {
            pos++
            skipped++
            if (skipped > 16) return null
        }
        return pos
    }

    private fun encode(str: String): String = URLEncoder.encode(str, "UTF-8")

    /* Hash of the source line set (timestamps + text, not
       translations): a language cache file records which base
       lyrics it translates, so a synced upgrade cannot be served
       with the old plain lines' translation. */
    private fun sourceLinesHash(lines: List<LyricLine>): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        for (line in lines.take(LrcParser.MAX_LYRIC_LINES)) {
            digest.update(line.timeMs.toString().toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(line.text.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().take(8).joinToString("") { "%02x".format(it) }
    }

    private fun serializeLyricsJson(data: LyricsData): String {
        val root = JSONObject().apply {
            put("cachedAtMs", System.currentTimeMillis())
            put("sourceLinesHash", sourceLinesHash(data.lines))
            if (data.lines.any { !it.translation.isNullOrBlank() }) {
                put(
                    "translationComplete",
                    translationCompleteness(data.lines) >= TRANSLATION_COMPLETE_RATIO
                )
            }
            put("trackId", data.trackId.take(128))
            put("title", data.title.take(1_000))
            put("artist", data.artist.take(1_000))
            put("isSynced", data.isSynced)
            if (data.musixmatchId != null) put("musixmatchId", data.musixmatchId)
            if (data.durationSeconds > 0L) put("durationSeconds", data.durationSeconds)
            if (data.musixmatchHasTranslations != null) {
                put("musixmatchHasTranslations", data.musixmatchHasTranslations)
            }
            val linesArr = JSONArray()
            data.lines.take(LrcParser.MAX_LYRIC_LINES).forEach { line ->
                val lineObj = JSONObject().apply {
                    put("timeMs", line.timeMs)
                    put("text", line.text.take(LrcParser.MAX_LYRIC_TEXT_LENGTH))
                    val translation = line.translation
                    if (translation != null) {
                        put(
                            "translation",
                            translation.take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                        )
                    }
                    if (line.endTimeMs != null) put("endTimeMs", line.endTimeMs)
                }
                linesArr.put(lineObj)
            }
            put("lines", linesArr)
        }
        return root.toString()
    }

    private fun parseLyricsJson(jsonStr: String, fileModifiedMs: Long): CachedLyrics? {
        /* Finding 12: cached JSON gets the same depth + node budget
           as provider JSON, so a corrupt/planted cache file cannot
           crash or OOM the app on every playback. */
        if (JsonGuard.exceeds(jsonStr, JsonGuard.MAX_JSON_DEPTH, MAX_CACHE_JSON_NODES)
        ) return null
        return try {
            val root = JSONObject(jsonStr)
            val trackId = root.getString("trackId").take(128)
            val title = root.getString("title").take(1_000)
            val artist = root.getString("artist").take(1_000)
            val isSynced = root.optBoolean("isSynced", true)
            val linesArr = root.getJSONArray("lines")
            val rawLines = mutableListOf<LyricLine>()
            for (i in 0 until minOf(linesArr.length(), LrcParser.MAX_LYRIC_LINES)) {
                val obj = linesArr.getJSONObject(i)
                rawLines.add(
                    LyricLine(
                        timeMs = obj.getLong("timeMs"),
                        text = obj.getString("text").take(LrcParser.MAX_LYRIC_TEXT_LENGTH),
                        translation = if (obj.has("translation") && !obj.isNull("translation")) obj.optString("translation").take(LrcParser.MAX_LYRIC_TEXT_LENGTH).takeIf { it.isNotBlank() } else null,
                        endTimeMs = if (obj.has("endTimeMs") && !obj.isNull("endTimeMs")) obj.getLong("endTimeMs") else null
                    )
                )
            }
            val sanitizedLines = LrcParser.sanitizeLines(rawLines)
            if (!isValidLyricsLines(sanitizedLines)) return null
            val musixmatchId = if (root.has("musixmatchId") && !root.isNull("musixmatchId")) {
                root.optLong("musixmatchId", 0L).takeIf { it > 0L }
            } else {
                null
            }
            val durationSeconds = if (root.has("durationSeconds") && !root.isNull("durationSeconds")) {
                root.optLong("durationSeconds", 0L).coerceAtLeast(0L)
            } else {
                0L
            }
            val musixmatchHasTranslations =
                if (root.has("musixmatchHasTranslations") && !root.isNull("musixmatchHasTranslations")) {
                    root.optBoolean("musixmatchHasTranslations", false)
                } else {
                    null
                }
            val cachedAtMs = if (root.has("cachedAtMs") && !root.isNull("cachedAtMs")) {
                root.optLong("cachedAtMs", 0L).takeIf { it > 0L } ?: fileModifiedMs
            } else {
                /* Legacy entry written before cachedAtMs existed:
                   its file mtime is the best age signal, so the
                   positive TTL still applies to it. */
                fileModifiedMs
            }
            val translationComplete =
                if (root.has("translationComplete") && !root.isNull("translationComplete")) {
                    root.optBoolean("translationComplete", false)
                } else if (sanitizedLines.any { !it.translation.isNullOrBlank() }) {
                    /* Legacy language file: judge completeness from
                       the lines themselves instead of assuming the
                       partial translations of old builds are final. */
                    translationCompleteness(sanitizedLines) >= TRANSLATION_COMPLETE_RATIO
                } else {
                    null
                }
            val sourceHash = if (root.has("sourceLinesHash") &&
                !root.isNull("sourceLinesHash")
            ) {
                root.optString("sourceLinesHash", "").take(64)
                    .takeIf { it.isNotBlank() }
            } else {
                null
            }
            CachedLyrics(
                data = LyricsData(
                    trackId, title, artist, sanitizedLines, isSynced, musixmatchId,
                    durationSeconds = durationSeconds,
                    musixmatchHasTranslations = musixmatchHasTranslations
                ),
                cachedAtMs = cachedAtMs,
                translationComplete = translationComplete,
                sourceLinesHash = sourceHash
            )
        } catch (_: StackOverflowError) {
            null
        } catch (e: Exception) {
            null
        }
    }
}
