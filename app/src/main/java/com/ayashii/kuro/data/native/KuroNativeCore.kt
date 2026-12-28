package com.ayashii.kuro.data.native

import android.util.Log
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.lyrics.LrcParser
import com.ayashii.kuro.data.model.Track
import org.json.JSONArray
import org.json.JSONObject

object KuroNativeCore {

    private const val TAG = "KuroNativeCore"
    private const val UNIT_SEP = '\u001F'
    /* Depth bound for the Kotlin JSON fallbacks (F-2fce22315d): org.json
       parses recursively, so an over-nested Liriqo/DeepL body must be
       rejected by JsonGuard before JSONObject(...) instead of
       overflowing the stack; legitimate Liriqo/DeepL payloads nest
       only a few levels. */
    private const val MAX_JSON_DEPTH = 128
    /* Node budgets before org.json DOM materialization (findings
       40/41): DeepL answers with at most MAX_LYRIC_LINES translations;
       Liriqo aggregates several providers, each with at most
       MAX_LYRIC_LINES timed entries, hence the larger budget. Both
       reject the ~1.3M-empty-object body a 4 MB cap alone admits. */
    private const val MAX_DEEPL_JSON_NODES = 32_768
    private const val MAX_LIRIQO_JSON_NODES = 200_000
    /* Finding 40 cardinality caps, mirroring the Rust parser
       (32 tracks) and LrcParser.MAX_LYRIC_LINES kept items; examined
       caps allow skipping instrumental/cue/junk entries first. */
    private const val MAX_LIRIQO_TRACKS_EXAMINED = 32
    private const val MAX_LIRIQO_ENTRIES_EXAMINED = 10_000
    /* Finding 14: native search/automix unpacking caps. A search page
       or automix queue is tens of tracks (automix caller keeps 50);
       200 per response bounds the three-way search merge and every
       downstream quadratic dedup. Field caps bound retained strings. */
    private const val MAX_UNPACKED_TRACKS = 200
    private const val MAX_UNPACKED_LINES_EXAMINED = 2_000
    private const val MAX_TRACK_ID_LENGTH = 128
    private const val MAX_TRACK_TEXT_LENGTH = 500
    private const val MAX_TRACK_URL_LENGTH = 2_048
    private const val MAX_RANK_CANDIDATES = 500
    private val CLEAN_NOISE_REGEX = Regex("""(?i)\s*[\(\[](?:official\s*(?:music\s*)?video|official\s*audio|official\s*lyric\s*video|official\s*mv|music\s*video|lyric\s*video|lyrics|audio|visualizer|remastered|remaster|4k|hd|hq|mv|clip\s*officiel|video\s*oficial)[\)\]]""")
    private val CLEAN_PIPE_REGEX = Regex("""(?i)\s*\|\s*(?:official\s*(?:music\s*)?video|official\s*audio|official\s*lyric|visualizer).*""")

    val isLoaded: Boolean = try {
        System.loadLibrary("kuro_core")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "Native kuro_core library not available, using Kotlin fallback: ${e.message}")
        false
    } catch (e: Throwable) {
        Log.w(TAG, "Failed to load kuro_core library: ${e.message}")
        false
    }

    private external fun cleanTrackTitle(rawTitle: String): String
    private external fun rankCandidates(candidatesJson: String, profileJson: String): String
    private external fun parseAutomixTracks(rawJson: String, currentVideoId: String): String
    private external fun parseAutomixTracksPacked(rawJson: String, currentVideoId: String): String
    private external fun parseYtmSearchPacked(rawJson: String): String
    private external fun parseDeepLTranslations(responseJson: String): String
    private external fun parseLiriqoLyrics(rawJson: String, durationMs: Long): String
    private external fun parseLiriqoLyricsPacked(rawJson: String, durationMs: Long): String

    fun sanitizeTitle(rawTitle: String): String {
        if (!isLoaded) return fallbackCleanTitle(rawTitle)
        return try {
            cleanTrackTitle(rawTitle)
        } catch (e: Throwable) {
            fallbackCleanTitle(rawTitle)
        }
    }

    fun normalizeSongTitleKey(rawTitle: String): String {
        /* Dedup keys never need more than this; cap before the native
           cleaner / lowercase copies chew on a crafted title. */
        val cleaned = sanitizeTitle(rawTitle.take(1_000)).lowercase(java.util.Locale.ROOT)
        val sb = StringBuilder(cleaned.length)
        for (ch in cleaned) {
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isDuplicateOrVariantTrack(a: Track, b: Track): Boolean {
        return isDuplicateOrVariantTrack(
            a.id,
            normalizeSongTitleKey(a.title),
            normalizeSongTitleKey(a.artist),
            b.id,
            normalizeSongTitleKey(b.title),
            normalizeSongTitleKey(b.artist)
        )
    }

    /**
     * Precomputed variant of [isDuplicateOrVariantTrack] (#24): callers in an
     * O(n^2) loop normalize each track once instead of four times per
     * comparison. Keys must be produced by [normalizeSongTitleKey].
     */
    fun isDuplicateOrVariantTrack(
        idA: String,
        titleKeyA: String,
        artistKeyA: String,
        idB: String,
        titleKeyB: String,
        artistKeyB: String
    ): Boolean {
        if (idA == idB) return true
        if (titleKeyA.isEmpty() || titleKeyB.isEmpty()) return false
        /* Same title alone is not the same song: radio/home shelves
           legitimately carry same-titled tracks by different
           artists. Only an unknown (empty) artist still dedups on
           title alone, since there is nothing to tell them apart. */
        if (titleKeyA == titleKeyB) {
            return artistKeyA.isEmpty() || artistKeyB.isEmpty() ||
                artistKeyA == artistKeyB
        }
        if (artistKeyA.isEmpty() || artistKeyA != artistKeyB) return false
        val shorter = if (titleKeyA.length <= titleKeyB.length) titleKeyA else titleKeyB
        val longer = if (titleKeyA.length <= titleKeyB.length) titleKeyB else titleKeyA
        return longer.startsWith(shorter) && longer.length - shorter.length <= 12
    }

    /**
     * Preserves YouTube Music's native Automix Radio sequence while
     * deduplicating the same song (same title and artist; different
     * uploaders/covers/MVs) and moving tracks the user scored
     * negatively (repeated skips) to the tail, order otherwise
     * untouched. [topArtists] deliberately does not reorder: the
     * native sequence already encodes artist affinity, and
     * re-ranking by it would break that sequence for no gain.
     */
    fun rankRadioTracks(
        candidates: List<Track>,
        scores: Map<String, Int>,
        topArtists: List<String>
    ): List<Track> {
        if (candidates.size <= 1) return candidates
        /* Finding 14: bound the O(n^2) dedup input. Radio queues are
           tens of tracks; anything past this is crafted. */
        val boundedCandidates = if (candidates.size > MAX_RANK_CANDIDATES) {
            candidates.take(MAX_RANK_CANDIDATES)
        } else {
            candidates
        }
        /* Normalize each candidate once up front (#23): dedup is O(n^2) on
           comparisons but no longer re-normalizes 4 strings per pair. */
        val titleKeys = ArrayList<String>(boundedCandidates.size)
        val artistKeys = ArrayList<String>(boundedCandidates.size)
        for (track in boundedCandidates) {
            titleKeys.add(normalizeSongTitleKey(track.title))
            artistKeys.add(normalizeSongTitleKey(track.artist))
        }
        /* Keyed by identity position: boundedCandidates can contain equal tracks, so
           indexOf() would be ambiguous. */
        val keptIndices = ArrayList<Int>(boundedCandidates.size)
        val deduplicated = ArrayList<Track>(boundedCandidates.size)
        for ((idx, track) in boundedCandidates.withIndex()) {
            var duplicate = false
            for (keptIdx in keptIndices) {
                if (isDuplicateOrVariantTrack(
                        track.id, titleKeys[idx], artistKeys[idx],
                        boundedCandidates[keptIdx].id, titleKeys[keptIdx], artistKeys[keptIdx]
                    )
                ) {
                    duplicate = true
                    break
                }
            }
            if (!duplicate) {
                keptIndices.add(idx)
                deduplicated.add(track)
            }
        }
        /* Scores were accepted and ignored: a negatively scored
           track (repeated skips) now moves to the tail. Stable
           partition, so every other track keeps its native
           relative order. */
        if (scores.isEmpty()) return deduplicated
        val (kept, demoted) = deduplicated.partition {
            (scores[it.id] ?: 0) >= 0
        }
        return if (demoted.isEmpty()) deduplicated else kept + demoted
    }

    private fun unpackTracks(packed: String): List<Track>? {
        if (packed.isBlank()) return null
        val list = ArrayList<Track>(24)
        var examined = 0
        for (line in packed.lineSequence()) {
            /* Finding 14: cap kept tracks, examined lines, and every
               retained field before this list reaches search merging
               or quadratic dedup. */
            if (list.size >= MAX_UNPACKED_TRACKS) break
            if (++examined > MAX_UNPACKED_LINES_EXAMINED) break
            if (line.isBlank()) continue
            val parts = line.split(UNIT_SEP, limit = 7)
            if (parts.size < 6) continue
            val vid = parts[0]
            if (vid.isBlank() || vid.length > MAX_TRACK_ID_LENGTH) continue
            list.add(
                Track(
                    id = vid,
                    title = parts[1].take(MAX_TRACK_TEXT_LENGTH),
                    artist = parts[2].take(MAX_TRACK_TEXT_LENGTH)
                        .ifBlank { "Unknown Artist" },
                    url = parts[3].take(MAX_TRACK_URL_LENGTH)
                        .ifBlank { "https://www.youtube.com/watch?v=$vid" },
                    thumbnailUrl = parts[4].take(MAX_TRACK_URL_LENGTH),
                    durationSeconds = parts[5].take(16).toLongOrNull() ?: 0L
                )
            )
        }
        return if (list.isNotEmpty()) list else null
    }

    fun parseAutomix(rawJson: String, currentVideoId: String): List<Track>? {
        if (!isLoaded || rawJson.isBlank()) return null
        return try {
            val packed = parseAutomixTracksPacked(rawJson, currentVideoId)
            /* Both native entries wrap the same parse_automix_radio() call:
               parseAutomixTracks only re-serializes it to JSON. A blank packed
               result therefore means the JSON path would be empty too, so the
               redundant second native parse is dropped (#8: max 1 native parse
               per JSON per Kotlin call). */
            unpackTracks(packed)
        } catch (e: Throwable) {
            /* Log once with the exception type, keep the null fallback (#9). */
            Log.e(TAG, "Native parseAutomix failed (${e.javaClass.simpleName}): ${e.message}")
            null
        }
    }

    fun parseYtmSearch(rawJson: String): List<Track>? {
        if (!isLoaded || rawJson.isBlank()) return null
        return try {
            val packed = parseYtmSearchPacked(rawJson)
            unpackTracks(packed)
        } catch (e: Throwable) {
            Log.d(TAG, "Native parseYtmSearch fallback: ${e.message}")
            null
        }
    }

    /* The free DeepL oneshot endpoint is case-sensitive: it expects
       BCP-47-style codes ("id", "ja", "zh-Hans", "pt-BR") and silently
       answers in English for uppercase codes ("ID"). Normalize here so
       the payload always carries the code the endpoint expects. */
    private fun normalizeDeepLTargetLang(targetLang: String): String {
        return when (targetLang.trim().lowercase(java.util.Locale.ROOT)) {
            "in", "id" -> "id"
            "zh", "zh-hans" -> "zh-Hans"
            "pt", "pt-br" -> "pt-BR"
            else -> targetLang.trim().lowercase(java.util.Locale.ROOT)
        }
    }

    fun buildDeepLRequestPayload(lines: List<String>, targetLang: String): String {
        /* Kotlin payload directly: this is the exact shape the old
           fallback (already production-proven whenever the native
           library was absent or threw) built — same caps, same
           "text"/"target_lang" fields, same normalized target_lang —
           without serializing the lines to JSON, crossing JNI, and
           re-parsing them in Rust just to re-serialize. Every
           production target_lang is a LyricsLanguage deeplCode, for
           which the Rust builder produced this same object. The
           Rust export is left in place for now. */
        val normalizedLang = normalizeDeepLTargetLang(targetLang)
        val boundedLines = lines.take(LrcParser.MAX_LYRIC_LINES)
            .map { it.take(LrcParser.MAX_LYRIC_TEXT_LENGTH) }
        val arr = JSONArray()
        boundedLines.forEach { arr.put(it) }
        val obj = JSONObject()
        obj.put("text", arr)
        obj.put("target_lang", normalizedLang)
        return obj.toString()
    }

    fun parseDeepLResponseTranslations(responseJson: String): List<String> {
        /* Finding 41: depth + node budget before either parser
           materializes the response; an over-budget body is a failed
           translation (caller falls through to Google), not a crash. */
        if (JsonGuard.exceeds(responseJson, MAX_JSON_DEPTH, MAX_DEEPL_JSON_NODES)) {
            return emptyList()
        }
        if (!isLoaded) {
            return fallbackParseDeepL(responseJson)
        }
        return try {
            val parsed = parseDeepLTranslations(responseJson)
            if (JsonGuard.exceeds(parsed, MAX_JSON_DEPTH, MAX_DEEPL_JSON_NODES)) {
                return fallbackParseDeepL(responseJson)
            }
            val arr = JSONArray(parsed)
            val list = mutableListOf<String>()
            for (i in 0 until minOf(arr.length(), LrcParser.MAX_LYRIC_LINES)) {
                list.add(arr.getString(i).take(LrcParser.MAX_LYRIC_TEXT_LENGTH))
            }
            list
        } catch (e: Throwable) {
            fallbackParseDeepL(responseJson)
        }
    }

    private fun fallbackParseDeepL(responseJson: String): List<String> {
        if (JsonGuard.exceeds(responseJson, MAX_JSON_DEPTH, MAX_DEEPL_JSON_NODES)
        ) return emptyList()
        return try {
            val root = JSONObject(responseJson)
            val transArr = root.optJSONArray("translations") ?: return emptyList()
            val list = mutableListOf<String>()
            /* Finding 41: at most one translation per lyric line. */
            for (i in 0 until minOf(transArr.length(), LrcParser.MAX_LYRIC_LINES)) {
                val item = transArr.optJSONObject(i)
                list.add(
                    item?.optString("text").orEmpty()
                        .take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                )
            }
            list
        } catch (_: Exception) {
            emptyList()
        } catch (_: StackOverflowError) {
            /* Defense in depth behind the depth scan: a parse failure,
               never a process crash. */
            emptyList()
        }
    }

    private fun fallbackCleanTitle(raw: String): String {
        return raw
            .replace(CLEAN_NOISE_REGEX, "")
            .replace(CLEAN_PIPE_REGEX, "")
            .trim()
    }

    private fun isJunkLyricLine(text: String): Boolean {
        return LrcParser.isJunkOrCreditLine(text)
    }

    fun parseLiriqo(
        rawJson: String,
        durationMs: Long,
        trackId: String,
        title: String,
        artist: String
    ): com.ayashii.kuro.data.lyrics.LyricsData? {
        if (rawJson.isBlank()) return null
        /* Finding 12-class: over-nested provider JSON never reaches
           either the native or the Kotlin parser. */
        if (JsonGuard.depthExceeds(rawJson, MAX_JSON_DEPTH)) return null

        if (isLoaded) {
            try {
                val packed = parseLiriqoLyricsPacked(rawJson, durationMs)
                if (packed.isNotBlank()) {
                    val seq = packed.lineSequence().iterator()
                    if (seq.hasNext()) {
                        val header = seq.next().split(UNIT_SEP)
                        val isSynced = header.firstOrNull() != "0"
                        val lines = ArrayList<com.ayashii.kuro.data.lyrics.LyricLine>(64)
                        var examinedRows = 0
                        while (seq.hasNext()) {
                            if (lines.size >= LrcParser.MAX_LYRIC_LINES) break
                            if (++examinedRows > MAX_LIRIQO_ENTRIES_EXAMINED) break
                            val row = seq.next()
                            if (row.isBlank()) continue
                            val cols = row.split(UNIT_SEP, limit = 4)
                            if (cols.size < 3) continue
                            val timeMs = cols[0].take(16).toLongOrNull() ?: 0L
                            val endMs = cols[1].take(16).takeIf { it.isNotEmpty() }?.toLongOrNull()
                            val text = cols[2].trim()
                                .take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                            if (text.isNotEmpty()) {
                                lines.add(com.ayashii.kuro.data.lyrics.LyricLine(timeMs, text, endTimeMs = endMs))
                            }
                        }
                        if (lines.isNotEmpty()) {
                            return com.ayashii.kuro.data.lyrics.LyricsData(
                                trackId = trackId,
                                title = title,
                                artist = artist,
                                lines = lines,
                                isSynced = isSynced
                            )
                        }
                    }
                }
                /* Blank/line-less packed result: fall through to the Kotlin
                   fallback below instead of re-parsing the same JSON with the
                   second native parser (#8: max 1 native parse per call).
                   parseLiriqoLyrics (JSON path) only re-serializes the same
                   native parse into JSON, so it cannot yield lyrics the packed
                   path missed — the redundant native call is dropped. */
            } catch (e: Throwable) {
                Log.w(TAG, "Native parseLiriqoLyricsPacked failed (${e.javaClass.simpleName}): ${e.message}")
            }
        }

        /* Empty native result is treated like a failure: the Kotlin fallback
           still gets a chance (#2). */
        val jsonResult = fallbackParseLiriqo(rawJson, durationMs)
        if (jsonResult.isBlank()) return null
        if (JsonGuard.exceeds(jsonResult, MAX_JSON_DEPTH, MAX_LIRIQO_JSON_NODES)
        ) return null
        return try {
            val root = JSONObject(jsonResult)
            val isSynced = root.optBoolean("is_synced", true)
            val linesArr = root.optJSONArray("lines") ?: return null
            val rawLines = mutableListOf<com.ayashii.kuro.data.lyrics.LyricLine>()
            for (i in 0 until minOf(linesArr.length(), LrcParser.MAX_LYRIC_LINES)) {
                val obj = linesArr.getJSONObject(i)
                val timeMs = obj.getLong("time_ms")
                val text = obj.getString("text").take(LrcParser.MAX_LYRIC_TEXT_LENGTH)
                val endMs = if (obj.has("end_time_ms") && !obj.isNull("end_time_ms")) obj.getLong("end_time_ms") else null
                rawLines.add(com.ayashii.kuro.data.lyrics.LyricLine(timeMs, text, endTimeMs = endMs))
            }
            val lines = LrcParser.sanitizeLines(rawLines)
            if (lines.isEmpty()) return null
            com.ayashii.kuro.data.lyrics.LyricsData(
                trackId = trackId,
                title = title,
                artist = artist,
                lines = lines,
                isSynced = isSynced
            )
        } catch (_: StackOverflowError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun fallbackParseLiriqo(rawJson: String, durationMs: Long): String {
        if (JsonGuard.exceeds(rawJson, MAX_JSON_DEPTH, MAX_LIRIQO_JSON_NODES)
        ) return ""
        return try {
            val root = JSONObject(rawJson)
            val tracks = root.optJSONArray("tracks") ?: return ""
            if (tracks.length() == 0) return ""

            val ranks = listOf(
                "apple_music_liriqo",
                "musixmatch",
                "unison_community",
                "netease",
                "kugou_legato",
                "qq_portato",
                "lrclib",
                "ytm_line"
            )

            var bestProvider = "liriqo"
            var bestSynced = true
            var bestScore = -1
            var bestItems: List<JSONObject> = emptyList()

            /* Coverage-aware scoring, mirroring the Rust parser
               (Batch 3): a 1-line syllable candidate or a synced
               lyric that does not cover the song must not beat a
               complete candidate. */
            fun candidateScore(
                tierBase: Int,
                providerRank: Int,
                synced: Boolean,
                items: List<JSONObject>
            ): Int {
                val nonBlank = items.count {
                    it.optString("text", "").isNotBlank()
                }
                if (synced) {
                    val lastMs = items.maxOfOrNull { it.optLong("time_ms", 0L) } ?: 0L
                    val covers = nonBlank >= 4 && lastMs > 0L &&
                        (durationMs <= 0L ||
                            (lastMs >= durationMs * 2L / 5L &&
                                lastMs <= durationMs + 15_000L))
                    if (!covers) return 40 - providerRank
                    val lineBonus = minOf(nonBlank, 50) * 2
                    val coverageBonus =
                        if (durationMs > 0L && lastMs >= durationMs * 4L / 5L) 50 else 0
                    return tierBase + lineBonus + coverageBonus - providerRank
                }
                if (nonBlank < 4) return 30 - providerRank
                return tierBase + minOf(nonBlank, 50) - providerRank
            }

            /* Finding 40: examine at most the Rust parser's 32 tracks. */
            for (i in 0 until minOf(tracks.length(), MAX_LIRIQO_TRACKS_EXAMINED)) {
                val t = tracks.optJSONObject(i) ?: continue
                val provider = t.optString("provider", "liriqo").take(64)
                val pRank = ranks.indexOf(provider).let { if (it >= 0) it else 99 }
                val syncLevel = t.optString("syncLevel", "").take(32)
                val isWordOrSyllable = syncLevel == "syllable" || syncLevel == "word"

                val timed = t.optJSONArray("timed")
                if (timed != null && timed.length() > 0) {
                    val items = mutableListOf<JSONObject>()
                    for (j in 0 until minOf(timed.length(), MAX_LIRIQO_ENTRIES_EXAMINED)) {
                        if (items.size >= LrcParser.MAX_LYRIC_LINES) break
                        val line = timed.optJSONObject(j) ?: continue
                        if (line.optBoolean("isInstrumental", false) || line.optBoolean("isCue", false)) continue
                        val rawText = line.optString("text", "").trim()
                        val cleanText = LrcParser.sanitizeLyricText(rawText) ?: continue
                        val start = line.optLong("start", -1L)
                        val end = line.optLong("end", -1L)
                        if (start < 0) continue
                        if (durationMs > 0 && start > durationMs + 10000) continue
                        val item = JSONObject()
                        item.put("time_ms", start)
                        item.put("text", cleanText)
                        if (end > start) {
                            item.put("end_time_ms", end)
                        }
                        items.add(item)
                    }
                    if (items.isNotEmpty()) {
                        items.sortBy { it.optLong("time_ms", 0L) }
                        val score = candidateScore(if (isWordOrSyllable) 400 else 300, pRank, true, items)
                        if (score > bestScore) {
                            bestScore = score
                            bestProvider = provider
                            bestSynced = true
                            bestItems = items
                        }
                        continue
                    }
                }

                val lrc = t.optString("lrc", "")
                if (lrc.isNotBlank()) {
                    /* One LRC parser for every path: the old inline
                       regex here rejected >=100 minutes, accepted
                       [03:99], read only the first timestamp tag,
                       and ignored [offset:] entirely, so the Kotlin
                       fallback disagreed with both LrcParser and
                       Rust on the same payload. Examined-line bound
                       preserved by feeding at most that many lines. */
                    val boundedLrc = lrc.lineSequence()
                        .take(MAX_LIRIQO_ENTRIES_EXAMINED)
                        .joinToString("\n")
                    val limitMs = if (durationMs <= 0L) Long.MAX_VALUE
                        else durationMs.coerceAtMost(Long.MAX_VALUE - 10_000L) + 10_000L
                    val items = mutableListOf<JSONObject>()
                    for (line in LrcParser.parse(boundedLrc)) {
                        if (items.size >= LrcParser.MAX_LYRIC_LINES) break
                        if (line.timeMs > limitMs) continue
                        val item = JSONObject()
                        item.put("time_ms", line.timeMs)
                        item.put("text", line.text)
                        val endMs = line.endTimeMs
                        if (endMs != null && endMs > line.timeMs) {
                            item.put("end_time_ms", endMs)
                        }
                        items.add(item)
                    }
                    if (items.isNotEmpty()) {
                        val score = candidateScore(200, pRank, true, items)
                        if (score > bestScore) {
                            bestScore = score
                            bestProvider = provider
                            bestSynced = true
                            bestItems = items
                        }
                        continue
                    }
                }

                val plain = t.optString("plain", "")
                if (plain.isNotBlank()) {
                    val items = mutableListOf<JSONObject>()
                    var examinedPlainLines = 0
                    for (line in plain.lineSequence()) {
                        if (items.size >= LrcParser.MAX_LYRIC_LINES) break
                        if (++examinedPlainLines > MAX_LIRIQO_ENTRIES_EXAMINED) break
                        val cleanText = LrcParser.sanitizeLyricText(line) ?: continue
                        val item = JSONObject()
                        item.put("time_ms", 0L)
                        item.put("text", cleanText)
                        items.add(item)
                    }
                    if (items.isNotEmpty()) {
                        val score = candidateScore(100, pRank, false, items)
                        if (score > bestScore) {
                            bestScore = score
                            bestProvider = provider
                            bestSynced = false
                            bestItems = items
                        }
                    }
                }
            }

            if (bestItems.isEmpty()) return ""
            val resultObj = JSONObject()
            resultObj.put("provider", bestProvider)
            resultObj.put("is_synced", bestSynced)
            val linesArr = JSONArray()
            bestItems.forEach { linesArr.put(it) }
            resultObj.put("lines", linesArr)
            resultObj.toString()
        } catch (_: Exception) {
            ""
        } catch (_: StackOverflowError) {
            /* Defense in depth behind the depth scan: a parse failure,
               never a process crash. */
            ""
        }
    }
}
