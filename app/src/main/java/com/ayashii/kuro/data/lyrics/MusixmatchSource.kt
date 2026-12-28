package com.ayashii.kuro.data.lyrics

import android.content.Context
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.remote.HttpClientProvider
import com.ayashii.kuro.data.remote.TrustedHosts
import com.ayashii.kuro.data.remote.executeCancellable
import com.ayashii.kuro.data.remote.readStringCapped
import com.ayashii.kuro.data.settings.LyricsLanguage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import kotlin.math.abs

/* Outcome of a Musixmatch call, split so the repository's negative cache
   stays correct: [Empty] means the service answered and there is nothing
   for this track (safe to negative-cache), [Error] means timeout / 401 /
   rate-limit / malformed payload / token failure (must NOT be cached as
   "no lyrics", the next playback should retry). */
sealed interface MusixmatchResult<out T> {
    data class Success<T>(val value: T) : MusixmatchResult<T>
    object Empty : MusixmatchResult<Nothing>
    object Error : MusixmatchResult<Nothing>
}

/* Lyrics plus the Musixmatch identity of the matched track, so the
   repository can ask for crowd translations of the exact same track
   without searching again. */
data class MusixmatchLyrics(
    val data: LyricsData,
    val commontrackId: Long,
    val hasTranslations: Boolean
)

/* Musixmatch mobile-API provider (anonymous user token, the same flow the
   official Android player uses). Self-contained like YtmLyricsSource:
   every failure resolves to a terminal [MusixmatchResult], no exception
   escapes except CancellationException, which always propagates so a
   track skip actually stops the in-flight OkHttp call. The one
   deliberate exception is token.get, which runs in a provider-owned
   background scope (see token section): a skip/timeout stops the
   caller waiting for the token, not the fetch itself.

   The token travels as a query parameter, so request URLs are never
   logged anywhere in this file, and the token itself is never logged
   either. */
object MusixmatchSource {

    private const val BASE_URL = "https://apic-appmobile.musixmatch.com/ws/1.1/"
    private const val APP_ID = "android-player-v1.0"
    private const val USER_AGENT = "Musixmatch/8.5.0 (Android)"

    /* Response bounds: a subtitle/translation payload for one song is far
       below 4 MB; the cap also bounds gzip amplification. */
    private const val MAX_RESPONSE_BYTES = 4L * 1024L * 1024L
    private const val MAX_JSON_DEPTH = 128
    private const val MAX_CANDIDATES = 20
    private const val MAX_TRANSLATION_PAIRS = 2_000
    /* Finding 37: node budget before JSONObject(raw). Legitimate
       payloads are far below this (search page_size=10, subtitle/plain
       bodies are single strings, crowd translations are capped at
       MAX_TRANSLATION_PAIRS minimal pairs); 64k nodes bounds the DOM
       to a few MB instead of ~1.3M empty objects in a 4 MB body. */
    private const val MAX_JSON_NODES = 64_000
    /* Finding 13: a real anonymous user token is a short opaque
       string. Anything longer, or with whitespace/control characters,
       is a malformed/compromised token.get answer and must never be
       persisted or replayed as a query parameter. */
    private const val MAX_TOKEN_LENGTH = 512

    /* Token lifecycle: reuse for 6 h (the anonymous token lives much
       longer, but rotating it bounds the blast radius of a leaked one and
       matches observed player behavior loosely), and after a failed
       token.get stay quiet for 10 min so a rate-limited token endpoint
       is not stampeded by every track change. */
    private const val PREFS_NAME = "musixmatch"
    private const val KEY_TOKEN = "user_token"
    private const val KEY_TOKEN_FETCHED_AT = "token_fetched_at_ms"
    private const val KEY_TOKEN_FAILED_AT = "token_failed_at_ms"
    private const val TOKEN_TTL_MS = 6L * 60L * 60L * 1000L
    private const val TOKEN_FAILURE_COOLDOWN_MS = 10L * 60L * 1000L
    /* token.get runs in this provider's own scope (bounded by this
       timeout), never in the caller's job: a caller budget/cancel must
       be able to stop waiting on time without killing the fetch, and
       the fetched token is cached in the background either way. */
    private const val TOKEN_FETCH_TIMEOUT_MS = 10_000L
    private const val MUSIXMATCH_CALL_TIMEOUT_SECONDS = 15L

    /* Shared derived client (run-3 #31): never follows redirects --
       the request URL carries the user token, so a 3xx must surface
       as an error instead of the token being replayed to a redirect
       target -- and carries a 15 s total callTimeout, so a slow-drip
       token.get can no longer pin the token single-flight (and its
       IO thread) past every caller budget. */
    private val httpClient by lazy {
        HttpClientProvider.derivedApiClient(MUSIXMATCH_CALL_TIMEOUT_SECONDS)
    }

    private class ApiException(val statusCode: Int) : Exception("Musixmatch status $statusCode")
    private class TokenUnavailableException : Exception("Musixmatch token unavailable")

    private data class Candidate(
        val commontrackId: Long,
        val name: String,
        val artist: String,
        val durationSeconds: Int,
        val hasSubtitles: Boolean,
        val hasTranslations: Boolean
    )

    /* ---- public API ---- */

    /* Every Kuro lyrics language is among Musixmatch's translation
       languages; codes are the plain ISO codes (zh stays zh, pt stays pt,
       no region suffix). Nullable so a future LyricsLanguage without a
       Musixmatch equivalent can map to null instead of a wrong code. */
    fun musixmatchLanguageCode(lang: LyricsLanguage): String? = when (lang) {
        LyricsLanguage.INDONESIAN -> "id"
        LyricsLanguage.ENGLISH -> "en"
        LyricsLanguage.JAPANESE -> "ja"
        LyricsLanguage.KOREAN -> "ko"
        LyricsLanguage.CHINESE -> "zh"
        LyricsLanguage.SPANISH -> "es"
        LyricsLanguage.FRENCH -> "fr"
        LyricsLanguage.GERMAN -> "de"
        LyricsLanguage.PORTUGUESE -> "pt"
        LyricsLanguage.RUSSIAN -> "ru"
        LyricsLanguage.ARABIC -> "ar"
        LyricsLanguage.TURKISH -> "tr"
        LyricsLanguage.ITALIAN -> "it"
        LyricsLanguage.DUTCH -> "nl"
        LyricsLanguage.POLISH -> "pl"
        LyricsLanguage.SWEDISH -> "sv"
        LyricsLanguage.UKRAINIAN -> "uk"
        LyricsLanguage.VIETNAMESE -> "vi"
        LyricsLanguage.THAI -> "th"
    }

    /* Search -> best candidate -> synced subtitles, falling back to plain
       lyrics. Title/artist are taken as given (the repository already
       cleans them); matching normalizes both sides again internally. */
    suspend fun fetchLyrics(
        context: Context,
        trackId: String,
        title: String,
        artist: String,
        durationSeconds: Long
    ): MusixmatchResult<MusixmatchLyrics> = withContext(Dispatchers.IO) {
        if (title.isBlank()) return@withContext MusixmatchResult.Empty
        try {
            val candidate = searchBestCandidate(context, title, artist, durationSeconds, preferTranslations = false)
                ?: return@withContext MusixmatchResult.Empty

            /* has_subtitles=false is authoritative: skip the subtitles
               call entirely and go straight to plain lyrics. */
            val syncedLines = if (candidate.hasSubtitles) {
                fetchSubtitleLines(context, candidate.commontrackId)
            } else {
                null
            }
            val (lines, isSynced) = if (!syncedLines.isNullOrEmpty()) {
                syncedLines to true
            } else {
                val plainLines = fetchPlainLines(context, candidate.commontrackId)
                    ?: return@withContext MusixmatchResult.Empty
                if (plainLines.isEmpty()) return@withContext MusixmatchResult.Empty
                plainLines to false
            }

            MusixmatchResult.Success(
                MusixmatchLyrics(
                    data = LyricsData(
                        trackId = trackId,
                        title = title,
                        artist = artist,
                        lines = lines,
                        isSynced = isSynced,
                        musixmatchId = candidate.commontrackId,
                        durationSeconds = durationSeconds,
                        musixmatchHasTranslations = candidate.hasTranslations
                    ),
                    commontrackId = candidate.commontrackId,
                    hasTranslations = candidate.hasTranslations
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            MusixmatchResult.Error
        } catch (_: Exception) {
            MusixmatchResult.Error
        }
    }

    /* Raw crowd-translation pairs (original snippet -> translated text)
       for [targetLang]. Pass the commontrackId from [fetchLyrics] when
       available; when null (lyrics came from another provider) the track
       is searched first with the same candidate scoring. Feed the pairs
       to [align] to attach them to lyric lines. */
    suspend fun fetchTranslation(
        context: Context,
        commontrackId: Long?,
        title: String,
        artist: String,
        durationSeconds: Long,
        targetLang: LyricsLanguage
    ): MusixmatchResult<List<Pair<String, String>>> = withContext(Dispatchers.IO) {
        val languageCode = musixmatchLanguageCode(targetLang)
            ?: return@withContext MusixmatchResult.Empty
        try {
            val resolvedId = if (commontrackId != null && commontrackId > 0L) {
                commontrackId
            } else {
                if (title.isBlank()) return@withContext MusixmatchResult.Empty
                val candidate = searchBestCandidate(
                    context, title, artist, durationSeconds, preferTranslations = true
                ) ?: return@withContext MusixmatchResult.Empty
                /* has_translations=false is authoritative for the matched
                   track: no crowd request is worth firing. */
                if (!candidate.hasTranslations) return@withContext MusixmatchResult.Empty
                candidate.commontrackId
            }

            val body = try {
                authedApi(
                    context,
                    "crowd.track.translations.get",
                    mapOf(
                        "commontrack_id" to resolvedId.toString(),
                        "selected_language" to languageCode,
                        "translation_fields_set" to "minimal"
                    )
                )
            } catch (e: ApiException) {
                /* 404 = no crowd translation for this track/language. */
                if (e.statusCode == 404) return@withContext MusixmatchResult.Empty
                throw e
            }

            /* A 200 without translations_list is a malformed payload
               (Error, retry next time), not a verified miss; only an
               actually-empty list below is Empty. */
            val list = body.optJSONArray("translations_list")
                ?: throw IOException("Malformed Musixmatch response")
            val pairs = mutableListOf<Pair<String, String>>()
            for (i in 0 until minOf(list.length(), MAX_TRANSLATION_PAIRS)) {
                val translation = list.optJSONObject(i)?.optJSONObject("translation") ?: continue
                val original = translation.optString("snippet", "").trim()
                    .take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                val translated = translation.optString("description", "").trim()
                    .take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                if (original.isNotEmpty() && translated.isNotEmpty()) {
                    pairs.add(original to translated)
                }
            }
            if (pairs.isEmpty()) MusixmatchResult.Empty else MusixmatchResult.Success(pairs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            MusixmatchResult.Error
        } catch (_: Exception) {
            MusixmatchResult.Error
        }
    }

    /* Attach crowd translations to [lines] by normalized-text match:
       lowercase, then drop every character that is not a letter or digit
       (spaces and punctuation, including CJK punctuation, all go), so
       "Hello, world!" matches the snippet "hello world". First usable
       translation per original wins; translations that are blank, junk/
       credit lines, or identical to the original are skipped. Lines with
       no match get translation = null. Pure and synchronous so the
       repository (and tests) can call it anywhere. */
    fun align(lines: List<LyricLine>, pairs: List<Pair<String, String>>): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        if (pairs.isEmpty()) return lines.map { it.copy(translation = null) }

        val byNormalizedOriginal = HashMap<String, String>()
        for ((original, translated) in pairs.take(MAX_TRANSLATION_PAIRS)) {
            val key = normalizeAlignKey(original.take(LrcParser.MAX_LYRIC_TEXT_LENGTH))
            if (key.isEmpty() || byNormalizedOriginal.containsKey(key)) continue
            val clean = translated.trim().take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
            if (clean.isEmpty() || LrcParser.isJunkOrCreditLine(clean)) continue
            if (normalizeAlignKey(clean) == key) continue
            byNormalizedOriginal[key] = clean
        }
        if (byNormalizedOriginal.isEmpty()) return lines.map { it.copy(translation = null) }

        return lines.map { line ->
            line.copy(translation = byNormalizedOriginal[normalizeAlignKey(line.text)])
        }
    }

    private fun normalizeAlignKey(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text.lowercase(java.util.Locale.ROOT)) {
            if (c.isLetterOrDigit()) sb.append(c)
        }
        return sb.toString()
    }

    /* ---- search & candidate scoring ---- */

    /* Returns null when the search answered but no candidate cleared the
       match threshold (Empty). Transport/auth/rate-limit failures throw
       and become Error in the caller. */
    private suspend fun searchBestCandidate(
        context: Context,
        title: String,
        artist: String,
        durationSeconds: Long,
        preferTranslations: Boolean
    ): Candidate? {
        /* Cap the query side at the same 500 chars as candidate names,
           before it reaches the request or any scoring/normalization,
           so crafted track metadata cannot make matching chew on
           unbounded strings. */
        val cappedTitle = title.take(500)
        val cappedArtist = artist.take(500)
        val params = mutableMapOf(
            "q_track" to cappedTitle,
            "page" to "1",
            "page_size" to "10",
            "f_has_lyrics" to "1",
            "s_track_rating" to "desc"
        )
        if (cappedArtist.isNotBlank()) params["q_artist"] = cappedArtist

        val body = try {
            authedApi(context, "track.search", params)
        } catch (e: ApiException) {
            if (e.statusCode == 404) return null
            throw e
        }

        /* A 200 without track_list is a malformed payload (throws ->
           Error upstream), not a verified miss; only an actually-empty
           list (no candidates below) returns null -> Empty. */
        val list = body.optJSONArray("track_list")
            ?: throw IOException("Malformed Musixmatch response")
        val candidates = mutableListOf<Candidate>()
        for (i in 0 until minOf(list.length(), MAX_CANDIDATES)) {
            val track = list.optJSONObject(i)?.optJSONObject("track") ?: continue
            val commontrackId = optLongFlexible(track, "commontrack_id")
            if (commontrackId <= 0L) continue
            /* An instrumental entry can share the exact title/artist of the
               vocal version; its "lyrics" are never what we want. */
            if (optFlag(track, "instrumental")) continue
            candidates.add(
                Candidate(
                    commontrackId = commontrackId,
                    /* Cap untrusted candidate names before scoring so a
                       crafted payload cannot make normalization/similarity
                       chew on unbounded strings. */
                    name = track.optString("track_name", "").take(500),
                    artist = track.optString("artist_name", "").take(500),
                    durationSeconds = optLongFlexible(track, "track_length")
                        .coerceIn(0L, 86_400L).toInt(),
                    hasSubtitles = optFlag(track, "has_subtitles"),
                    hasTranslations = optFlag(track, "has_translations")
                )
            )
        }
        if (candidates.isEmpty()) return null
        return pickBestCandidate(candidates, cappedTitle, cappedArtist, durationSeconds, preferTranslations)
    }

    /* Scoring: normalized title/artist similarity (0..1 each, weighted
       0.65/0.35) plus duration agreement (<=3 s is a strong same-recording
       signal) plus small bonuses for subtitles/translations.
       Hard gates keep a wrong-version candidate out even if the weighted
       total looks fine:
       - known duration differing by >12 s is a different edit/version;
       - version markers (live/remix/acoustic/...) must agree exactly
         between query and candidate, in both directions: a live query
         must not match the studio candidate any more than a studio
         query may match a live candidate. Markers are read from the
         raw names, before bracket normalization could silently drop
         a "(Live)" / "(Remix)" suffix. Remaster/remastered is not a
         marker at all — same recording, identical lyrics;
       - title >= 0.70 and, when the query artist is known, artist
         >= 0.60; with no query artist the title must be >= 0.95 and
         the duration must agree within 3 s (when known). */
    private fun pickBestCandidate(
        candidates: List<Candidate>,
        title: String,
        artist: String,
        durationSeconds: Long,
        preferTranslations: Boolean
    ): Candidate? {
        val queryTitle = normalizeForMatch(title)
        val queryArtist = normalizeForMatch(artist)
        if (queryTitle.isEmpty()) return null
        val queryVersionMarkers = versionMarkers("$title $artist")

        fun durationDiff(candidate: Candidate): Long? =
            if (durationSeconds > 0L && candidate.durationSeconds > 0) {
                abs(candidate.durationSeconds.toLong() - durationSeconds)
            } else {
                null
            }

        var best: Candidate? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (candidate in candidates) {
            val diff = durationDiff(candidate)
            if (diff != null && diff > 12L) continue
            val candidateVersionMarkers = versionMarkers("${candidate.name} ${candidate.artist}")
            if (candidateVersionMarkers != queryVersionMarkers) continue

            val titleSim = similarity(queryTitle, normalizeForMatch(candidate.name))
            if (titleSim < 0.70) continue
            val artistSim = if (queryArtist.isEmpty()) {
                null
            } else {
                similarity(queryArtist, normalizeForMatch(candidate.artist))
            }
            if (artistSim != null && artistSim < 0.60) continue
            if (artistSim == null && (titleSim < 0.95 || (diff != null && diff > 3L))) continue
            /* Candidate duration unknown while the track duration is
               known: the duration signal is missing, so only a
               near-exact title+artist may match. */
            if (diff == null && durationSeconds > 0L &&
                (titleSim < 0.95 || (artistSim != null && artistSim < 0.85))
            ) continue

            var score = if (artistSim == null) {
                titleSim
            } else {
                0.65 * titleSim + 0.35 * artistSim
            }
            when (diff) {
                null -> Unit
                in 0L..3L -> score += 0.15
                in 4L..7L -> score += 0.05
                else -> score -= 0.05 /* 8..12 s; >12 s rejected above */
            }
            if (candidate.hasSubtitles) score += 0.03
            if (candidate.hasTranslations) score += if (preferTranslations) 0.06 else 0.02

            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return if (bestScore >= 0.75) best else null
    }

    /* Version markers as whole tokens of the raw (un-normalized) text, so
       bracketed suffixes like "(Live)" or "[Sped Up]" still count.
       spedup folds into "sped up" so the query/candidate comparison is
       spelling-tolerant. Remaster/remastered deliberately absent: a
       remaster is the same recording with identical lyrics, so it must
       never reject (or be required of) a candidate. */
    internal fun versionMarkers(text: String): Set<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        for (c in text.lowercase(java.util.Locale.ROOT)) {
            if (c.isLetterOrDigit()) {
                current.append(c)
            } else if (current.isNotEmpty()) {
                tokens.add(current.toString())
                current.setLength(0)
            }
        }
        if (current.isNotEmpty()) tokens.add(current.toString())

        val markers = mutableSetOf<String>()
        for (i in tokens.indices) {
            when (tokens[i]) {
                "live", "remix", "acoustic", "karaoke", "instrumental",
                "cover", "nightcore", "slowed" -> markers.add(tokens[i])
                "spedup" -> markers.add("sped up")
                "sped" -> if (tokens.getOrNull(i + 1) == "up") markers.add("sped up")
            }
        }
        return markers
    }

    private val BRACKETED_REGEX = Regex("""\([^)]*\)|\[[^\]]*\]|\{[^}]*\}""")
    private val FEAT_REGEX = Regex("""\b(feat|ft|featuring)\b.*$""")
    /* Unbracketed remaster suffixes ("Imagine - Remastered 2010",
       "Song 2011 Remaster") survive bracket stripping and would sink
       short titles under the similarity gate; a remaster is the same
       recording, so drop the token and its year on both sides. */
    private val REMASTER_REGEX = Regex("""\b(remaster|remastered)\b(\s+\d{4})?|\b\d{4}\s+(remaster|remastered)\b""")

    /* Lowercase, drop bracketed segments ("(feat. X)", "[Official Audio]"),
       drop a trailing feat./ft. clause, then keep letters/digits and single
       spaces. Applied to both query and candidate, so asymmetries like
       "Song (feat. A)" vs "Song" collapse to an exact match. */
    internal fun normalizeForMatch(text: String): String {
        var normalized = text.lowercase(java.util.Locale.ROOT)
        normalized = BRACKETED_REGEX.replace(normalized, " ")
        normalized = FEAT_REGEX.replace(normalized, " ")
        normalized = REMASTER_REGEX.replace(normalized, " ")
        val sb = StringBuilder(normalized.length)
        var lastWasSpace = true
        for (c in normalized) {
            when {
                c.isLetterOrDigit() -> {
                    sb.append(c)
                    lastWasSpace = false
                }
                !lastWasSpace -> {
                    sb.append(' ')
                    lastWasSpace = true
                }
            }
        }
        return sb.toString().trim()
    }

    /* max(token Dice, character-bigram Dice). Tokens handle word reorder
       and extra words; bigrams keep spaceless scripts (CJK titles are one
       "token") and small typos from scoring zero. Exact = 1, containment
       of a reasonably long string = 0.9, but only when the shorter
       string is at least 60% of the longer one — a short title buried
       inside a much longer different title is not a match. */
    internal fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val shorter = minOf(a.length, b.length)
        val longer = maxOf(a.length, b.length)
        if (shorter >= 3 && shorter.toDouble() / longer.toDouble() >= 0.6 &&
            (a.contains(b) || b.contains(a))
        ) return 0.9

        val aTokens = a.split(' ').filter { it.isNotEmpty() }.toSet()
        val bTokens = b.split(' ').filter { it.isNotEmpty() }.toSet()
        val tokenDice = if (aTokens.isEmpty() || bTokens.isEmpty()) {
            0.0
        } else {
            2.0 * aTokens.intersect(bTokens).size / (aTokens.size + bTokens.size)
        }

        val aCompact = a.replace(" ", "")
        val bCompact = b.replace(" ", "")
        val bigramDice = if (aCompact.length < 2 || bCompact.length < 2) {
            0.0
        } else {
            val aBigrams = aCompact.windowed(2).toSet()
            val bBigrams = bCompact.windowed(2).toSet()
            2.0 * aBigrams.intersect(bBigrams).size / (aBigrams.size + bBigrams.size)
        }
        return maxOf(tokenDice, bigramDice)
    }

    /* ---- lyrics endpoints ---- */

    /* Synced LRC lines, or null when there is no usable subtitle (empty
       list, all restricted, unparseable, 404) and the caller should fall
       back to plain lyrics. Other statuses throw -> Error. */
    private suspend fun fetchSubtitleLines(context: Context, commontrackId: Long): List<LyricLine>? {
        val body = try {
            authedApi(
                context,
                "track.subtitles.get",
                mapOf(
                    "commontrack_id" to commontrackId.toString(),
                    "subtitle_format" to "lrc"
                )
            )
        } catch (e: ApiException) {
            if (e.statusCode == 404) return null
            throw e
        }
        val list = body.optJSONArray("subtitle_list") ?: return null
        for (i in 0 until minOf(list.length(), MAX_CANDIDATES)) {
            val subtitle = list.optJSONObject(i)?.optJSONObject("subtitle") ?: continue
            if (optFlag(subtitle, "restricted")) continue
            val raw = subtitle.optString("subtitle_body", "")
            if (raw.isBlank()) continue
            val lines = LrcParser.sanitizeLines(LrcParser.parse(raw))
            if (lines.isNotEmpty()) return lines
        }
        return null
    }

    /* Plain lines, or null when Musixmatch has none for this track
       (restricted, empty body, 404) -> Empty. Other statuses throw. */
    private suspend fun fetchPlainLines(context: Context, commontrackId: Long): List<LyricLine>? {
        val body = try {
            authedApi(
                context,
                "track.lyrics.get",
                mapOf("commontrack_id" to commontrackId.toString())
            )
        } catch (e: ApiException) {
            if (e.statusCode == 404) return null
            throw e
        }
        val lyrics = body.optJSONObject("lyrics") ?: return null
        if (optFlag(lyrics, "restricted")) return null
        val raw = lyrics.optString("lyrics_body", "")
        if (raw.isBlank()) return null
        val lines = LrcParser.sanitizeLines(LrcParser.parsePlain(stripMusixmatchFooter(raw)))
        return lines.ifEmpty { null }
    }

    /* Plain lyrics_body ends with a commercial-use footer and a numeric
       tracking line; neither is a lyric. */
    private fun stripMusixmatchFooter(raw: String): String =
        raw.lineSequence()
            .filterNot { line ->
                val trimmed = line.trim()
                trimmed.contains("This Lyrics is NOT for Commercial use", ignoreCase = true) ||
                    (trimmed.length >= 3 && trimmed.all { it == '*' }) ||
                    (trimmed.startsWith("(") && trimmed.endsWith(")") &&
                        trimmed.drop(1).dropLast(1).all { it.isDigit() })
            }
            .joinToString("\n")

    /* ---- HTTP ---- */

    /* Authenticated call with one token refresh + one retry on 401 (the
       cached token was revoked/expired server-side). A second 401, any
       other non-200 status, or a missing token throws -> Error upstream;
       404 is rethrown as ApiException for the caller to map to Empty. */
    private suspend fun authedApi(
        context: Context,
        path: String,
        params: Map<String, String>
    ): JSONObject {
        val token = getToken(context) ?: throw TokenUnavailableException()
        return try {
            api(path, params, token)
        } catch (e: ApiException) {
            if (e.statusCode != 401) throw e
            val refreshed = refreshTokenAfter401(context, staleToken = token)
                ?: throw TokenUnavailableException()
            api(path, params, refreshed)
        }
    }

    /* One GET; returns message.body. Status is read from
       message.header.status_code (Musixmatch reports most errors there
       with HTTP 200); a non-2xx HTTP status is an error in its own right.
       The URL contains the token, so it is never logged or put in an
       exception message. */
    private suspend fun api(
        path: String,
        params: Map<String, String>,
        userToken: String?
    ): JSONObject {
        val urlBuilder = BASE_URL.toHttpUrl().newBuilder()
            .addPathSegment(path)
            .addQueryParameter("app_id", APP_ID)
            .addQueryParameter("format", "json")
        for ((key, value) in params) {
            if (value.isNotEmpty()) urlBuilder.addQueryParameter(key, value)
        }
        if (!userToken.isNullOrEmpty()) {
            urlBuilder.addQueryParameter("usertoken", userToken)
        }
        val url = urlBuilder.build()
        if (!TrustedHosts.isMusixmatchUrl(url)) {
            throw IOException("Untrusted Musixmatch URL")
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .build()
        httpClient.newCall(request).executeCancellable().use { response ->
            val raw = response.body.readStringCapped(MAX_RESPONSE_BYTES).orEmpty()
            if (!response.isSuccessful) throw ApiException(response.code)
            if (raw.isBlank() ||
                JsonGuard.exceeds(raw, MAX_JSON_DEPTH, MAX_JSON_NODES)
            ) {
                throw IOException("Malformed Musixmatch response")
            }
            val message = try {
                JSONObject(raw).optJSONObject("message")
            } catch (_: StackOverflowError) {
                /* Defense in depth behind the JsonGuard depth scan:
                   org.json recurses per nesting level and
                   StackOverflowError is an Error, so without this it
                   escapes api() (the token fetch path catches no
                   Error) and crashes instead of mapping to Error
                   upstream like any other malformed payload. */
                throw IOException("Malformed Musixmatch response")
            } ?: throw IOException("Malformed Musixmatch response")
            val statusCode = message.optJSONObject("header")?.optInt("status_code", -1) ?: -1
            if (statusCode != 200) throw ApiException(statusCode)
            /* A missing / non-object body on a 200 is a malformed payload
               (Error upstream), never a verified-empty answer. */
            return message.optJSONObject("body")
                ?: throw IOException("Malformed Musixmatch response")
        }
    }

    /* Musixmatch sends 0/1 ints for flags and numbers for ids, but be
       tolerant of booleans / numeric strings so a payload variation does
       not silently read as 0. */
    private fun optFlag(obj: JSONObject, key: String): Boolean =
        when (val value = obj.opt(key)) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> value == "1" || value.equals("true", ignoreCase = true)
            else -> false
        }

    private fun optLongFlexible(obj: JSONObject, key: String): Long =
        when (val value = obj.opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toLongOrNull() ?: 0L
            else -> 0L
        }

    /* ---- token ---- */

    /* Single-flight in an independent provider scope: token.get runs
       here, never in a caller's job, so a caller's budget timeout or
       cancellation only stops that caller waiting — the fetch itself
       continues and caches its token for the next track. Concurrent
       callers share the one in-flight fetch instead of stampeding.
       All token state below is guarded by [tokenLock]; critical
       sections never suspend (callers await the shared Deferred
       outside the lock), so a plain monitor is enough.
       In-memory state mirrors the SharedPreferences cache; prefs are
       loaded once per process. */
    private val tokenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val tokenLock = Any()

    /* Guarded by tokenLock. */
    private var inFlightTokenFetch: Deferred<String?>? = null

    @Volatile
    private var prefsLoaded = false

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var cachedTokenFetchedAtMs = 0L

    @Volatile
    private var lastTokenFailureAtMs = 0L

    /* Wall-clock time of the last successful token.get (seeded from the
       persisted fetch time on first load). The repository reads this to
       tell "slow token, then success" apart from a real Musixmatch
       failure when a caller budget times out. Cache hits do not move
       it — only an actual fetch success does. */
    @Volatile
    var lastTokenSuccessAtMs = 0L
        private set

    /* Printable ASCII with no whitespace/control characters: safe to
       persist and to send as a query parameter, and generous enough
       for any opaque token format Musixmatch actually issues. */
    private fun isValidToken(token: String?): Boolean =
        !token.isNullOrEmpty() && token.length <= MAX_TOKEN_LENGTH &&
            token.all { it.code in 0x21..0x7E && it != '"' && it != '\\' }

    private fun isTokenFresh(nowMs: Long): Boolean {
        val token = cachedToken
        if (token.isNullOrBlank()) return false
        val ageMs = nowMs - cachedTokenFetchedAtMs
        return ageMs in 0 until TOKEN_TTL_MS
    }

    private fun isInFailureCooldown(nowMs: Long): Boolean {
        if (lastTokenFailureAtMs <= 0L) return false
        val sinceFailureMs = nowMs - lastTokenFailureAtMs
        return sinceFailureMs in 0 until TOKEN_FAILURE_COOLDOWN_MS
    }

    /* Fresh cached token, or a newly fetched one. When a refresh is due
       but token.get is in failure cooldown (or fails now), a stale cached
       token is still tried as a fallback: it usually keeps working, and
       if the server really revoked it the 401 path clears it. Null only
       when there is no token at all; callers map null to Error.
       The fetch runs in [tokenScope]; this caller only awaits it, so a
       budget timeout / track-skip cancellation stops the waiting on
       time (CancellationException propagates from await) while the
       background fetch still completes and caches the token. */
    private suspend fun getToken(context: Context): String? {
        val appContext = context.applicationContext
        var staleFallback: String? = null
        val fetch = synchronized(tokenLock) {
            loadTokenPrefsLocked(appContext)
            val nowMs = System.currentTimeMillis()
            if (isTokenFresh(nowMs)) return cachedToken
            staleFallback = cachedToken?.takeIf { it.isNotBlank() }
            if (isInFailureCooldown(nowMs)) return staleFallback
            inFlightTokenFetch?.takeIf { it.isActive }
                ?: launchTokenFetchLocked(appContext).also { inFlightTokenFetch = it }
        }
        /* On failure fall back to the stale token only if it is still
           the cached one — a concurrent 401 may have cleared it as
           known-bad while this caller was waiting. */
        return fetch.await() ?: synchronized(tokenLock) {
            cachedToken?.takeIf { it.isNotBlank() }
        }
    }

    /* A request came back 401 with [staleToken]. If another caller already
       refreshed meanwhile, reuse that token; otherwise drop the stale one
       and fetch a replacement (still honoring the failure cooldown, and
       sharing any fetch already in flight). No stale fallback: the old
       token is known-bad. As in [getToken], only the waiting is bound
       by the caller's job; the fetch itself runs in [tokenScope]. */
    private suspend fun refreshTokenAfter401(context: Context, staleToken: String): String? {
        val appContext = context.applicationContext
        val fetch = synchronized(tokenLock) {
            loadTokenPrefsLocked(appContext)
            val nowMs = System.currentTimeMillis()
            if (isTokenFresh(nowMs) && cachedToken != staleToken) return cachedToken
            if (cachedToken == staleToken) {
                cachedToken = null
                cachedTokenFetchedAtMs = 0L
                prefs(appContext).edit()
                    .remove(KEY_TOKEN)
                    .remove(KEY_TOKEN_FETCHED_AT)
                    .apply()
            }
            if (isInFailureCooldown(nowMs)) return null
            inFlightTokenFetch?.takeIf { it.isActive }
                ?: launchTokenFetchLocked(appContext).also { inFlightTokenFetch = it }
        }
        return fetch.await()
    }

    /* Starts the single token.get in [tokenScope]. Must be called under
       tokenLock; the caller stores the result in [inFlightTokenFetch]
       before releasing the lock, so the completion handler below can
       never clear a slot that has not been filled yet. The Deferred
       yields the fetched token, or null on failure — each awaiter
       applies its own stale fallback (getToken has one, the 401 path
       does not). */
    private fun launchTokenFetchLocked(context: Context): Deferred<String?> {
        val fetch = tokenScope.async { fetchTokenInBackground(context) }
        fetch.invokeOnCompletion {
            synchronized(tokenLock) {
                if (inFlightTokenFetch === fetch) inFlightTokenFetch = null
            }
        }
        return fetch
    }

    /* token.get with no usertoken, bounded by its own 10 s timeout and
       running only in [tokenScope]: no caller's budget or cancellation
       can kill it mid-flight or lose a token the server already issued.
       The result is cached (or the failure cooldown stamped) here in
       the background job itself, so the token lands even if every
       awaiter already timed out — the next track then finds it cached.
       Any failure (transport, non-200 status, blank/invalid token,
       inner timeout) stamps the cooldown in memory + prefs and yields
       null. The token is never logged. */
    private suspend fun fetchTokenInBackground(context: Context): String? {
        val token = try {
            withTimeout(TOKEN_FETCH_TIMEOUT_MS) {
                val body = api("token.get", emptyMap(), userToken = null)
                /* Finding 13: an over-long/control-character token is
                   a token-fetch failure (cooldown below), never a
                   cached/persisted credential. */
                body.optString("user_token", "").trim().takeIf { isValidToken(it) }
            }
        } catch (_: TimeoutCancellationException) {
            null
        } catch (_: CancellationException) {
            /* Caller cancellation never reaches this job (it surfaces at
               the caller's await); a cancellation here can only be this
               scope's own, so report a plain fetch failure instead of
               cancelling awaiters whose jobs are still alive. */
            null
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null
        }
        synchronized(tokenLock) {
            val nowMs = System.currentTimeMillis()
            if (token != null) {
                cachedToken = token
                cachedTokenFetchedAtMs = nowMs
                lastTokenSuccessAtMs = nowMs
                lastTokenFailureAtMs = 0L
                prefs(context).edit()
                    .putString(KEY_TOKEN, token)
                    .putLong(KEY_TOKEN_FETCHED_AT, nowMs)
                    .remove(KEY_TOKEN_FAILED_AT)
                    .apply()
            } else {
                lastTokenFailureAtMs = nowMs
                prefs(context).edit()
                    .putLong(KEY_TOKEN_FAILED_AT, nowMs)
                    .apply()
            }
        }
        return token
    }

    private fun loadTokenPrefsLocked(context: Context) {
        if (prefsLoaded) return
        prefsLoaded = true
        try {
            val prefs = prefs(context)
            val persistedToken = prefs.getString(KEY_TOKEN, null)
            cachedToken = persistedToken?.takeIf { isValidToken(it) }
            if (persistedToken != null && cachedToken == null) {
                /* Poisoned/oversized token persisted by an older build:
                   drop it instead of replaying it for 6 hours. */
                prefs.edit().remove(KEY_TOKEN).remove(KEY_TOKEN_FETCHED_AT).apply()
            }
            cachedTokenFetchedAtMs =
                if (cachedToken != null) prefs.getLong(KEY_TOKEN_FETCHED_AT, 0L) else 0L
            lastTokenFailureAtMs = prefs.getLong(KEY_TOKEN_FAILED_AT, 0L)
            /* The persisted fetch time is the last known token success,
               even if it happened in a previous process. */
            if (cachedToken != null) {
                lastTokenSuccessAtMs = cachedTokenFetchedAtMs
            }
        } catch (_: Exception) {
            /* Corrupt prefs must not break lyrics; start tokenless. */
            cachedToken = null
            cachedTokenFetchedAtMs = 0L
            lastTokenFailureAtMs = 0L
            lastTokenSuccessAtMs = 0L
        }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
