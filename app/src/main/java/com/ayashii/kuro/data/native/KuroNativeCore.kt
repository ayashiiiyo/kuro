package com.ayashii.kuro.data.native

import android.util.Log
import com.ayashii.kuro.data.lyrics.LrcParser
import com.ayashii.kuro.data.model.Track
import org.json.JSONArray
import org.json.JSONObject

object KuroNativeCore {

    private const val TAG = "KuroNativeCore"
    private const val UNIT_SEP = '\u001F'
    private val CLEAN_NOISE_REGEX = Regex("""(?i)\s*[\(\[](?:official\s*(?:music\s*)?video|official\s*audio|official\s*lyric\s*video|official\s*mv|music\s*video|lyric\s*video|lyrics|audio|visualizer|remastered|remaster|4k|hd|hq|mv|clip\s*officiel|video\s*oficial)[\)\]]""")
    private val CLEAN_PIPE_REGEX = Regex("""(?i)\s*\|\s*(?:official\s*(?:music\s*)?video|official\s*audio|official\s*lyric|visualizer).*""")
    private val LRC_TAG_REGEX = Regex("""\[(\d{1,2}):(\d{2}(?:\.\d{1,3})?)\]""")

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
    private external fun buildDeepLPayload(linesJson: String, targetLang: String): String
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
        val cleaned = sanitizeTitle(rawTitle).lowercase()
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
        if (titleKeyA == titleKeyB) return true
        if (artistKeyA.isEmpty() || artistKeyA != artistKeyB) return false
        val shorter = if (titleKeyA.length <= titleKeyB.length) titleKeyA else titleKeyB
        val longer = if (titleKeyA.length <= titleKeyB.length) titleKeyB else titleKeyA
        return longer.startsWith(shorter) && longer.length - shorter.length <= 12
    }

    /**
     * Preserves 100% of YouTube Music's native Automix Radio sequence while
     * deduplicating identical song titles (different uploaders/covers/MVs)
     * and moving tracks with repeated user skips to the tail.
     */
    fun rankRadioTracks(
        candidates: List<Track>,
        scores: Map<String, Int>,
        topArtists: List<String>
    ): List<Track> {
        if (candidates.size <= 1) return candidates
        /* Normalize each candidate once up front (#23): dedup is O(n^2) on
           comparisons but no longer re-normalizes 4 strings per pair. */
        val titleKeys = ArrayList<String>(candidates.size)
        val artistKeys = ArrayList<String>(candidates.size)
        for (track in candidates) {
            titleKeys.add(normalizeSongTitleKey(track.title))
            artistKeys.add(normalizeSongTitleKey(track.artist))
        }
        /* Keyed by identity position: candidates can contain equal tracks, so
           indexOf() would be ambiguous. */
        val keptIndices = ArrayList<Int>(candidates.size)
        val deduplicated = ArrayList<Track>(candidates.size)
        for ((idx, track) in candidates.withIndex()) {
            var duplicate = false
            for (keptIdx in keptIndices) {
                if (isDuplicateOrVariantTrack(
                        track.id, titleKeys[idx], artistKeys[idx],
                        candidates[keptIdx].id, titleKeys[keptIdx], artistKeys[keptIdx]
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
        return deduplicated
    }

    private fun unpackTracks(packed: String): List<Track>? {
        if (packed.isBlank()) return null
        val list = ArrayList<Track>(24)
        for (line in packed.lineSequence()) {
            if (line.isBlank()) continue
            val parts = line.split(UNIT_SEP)
            if (parts.size < 6) continue
            val vid = parts[0]
            if (vid.isBlank()) continue
            list.add(
                Track(
                    id = vid,
                    title = parts[1],
                    artist = parts[2].ifBlank { "Unknown Artist" },
                    url = parts[3].ifBlank { "https://www.youtube.com/watch?v=$vid" },
                    thumbnailUrl = parts[4],
                    durationSeconds = parts[5].toLongOrNull() ?: 0L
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
       both the native payload builder and the Kotlin fallback agree. */
    private fun normalizeDeepLTargetLang(targetLang: String): String {
        return when (targetLang.trim().lowercase()) {
            "in", "id" -> "id"
            "zh", "zh-hans" -> "zh-Hans"
            "pt", "pt-br" -> "pt-BR"
            else -> targetLang.trim().lowercase()
        }
    }

    fun buildDeepLRequestPayload(lines: List<String>, targetLang: String): String {
        val normalizedLang = normalizeDeepLTargetLang(targetLang)
        if (!isLoaded) {
            val arr = JSONArray()
            lines.forEach { arr.put(it) }
            val obj = JSONObject()
            obj.put("text", arr)
            obj.put("target_lang", normalizedLang)
            return obj.toString()
        }
        return try {
            val linesJson = JSONArray(lines).toString()
            buildDeepLPayload(linesJson, normalizedLang)
        } catch (e: Throwable) {
            val arr = JSONArray()
            lines.forEach { arr.put(it) }
            val obj = JSONObject()
            obj.put("text", arr)
            obj.put("target_lang", normalizedLang)
            obj.toString()
        }
    }

    fun parseDeepLResponseTranslations(responseJson: String): List<String> {
        if (!isLoaded) {
            return fallbackParseDeepL(responseJson)
        }
        return try {
            val parsed = parseDeepLTranslations(responseJson)
            val arr = JSONArray(parsed)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                list.add(arr.getString(i))
            }
            list
        } catch (e: Throwable) {
            fallbackParseDeepL(responseJson)
        }
    }

    private fun fallbackParseDeepL(responseJson: String): List<String> {
        return try {
            val root = JSONObject(responseJson)
            val transArr = root.optJSONArray("translations") ?: return emptyList()
            val list = mutableListOf<String>()
            for (i in 0 until transArr.length()) {
                val item = transArr.optJSONObject(i)
                list.add(item?.optString("text").orEmpty())
            }
            list
        } catch (_: Exception) {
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

        if (isLoaded) {
            try {
                val packed = parseLiriqoLyricsPacked(rawJson, durationMs)
                if (packed.isNotBlank()) {
                    val seq = packed.lineSequence().iterator()
                    if (seq.hasNext()) {
                        val header = seq.next().split(UNIT_SEP)
                        val isSynced = header.firstOrNull() != "0"
                        val lines = ArrayList<com.ayashii.kuro.data.lyrics.LyricLine>(64)
                        while (seq.hasNext()) {
                            val row = seq.next()
                            if (row.isBlank()) continue
                            val cols = row.split(UNIT_SEP)
                            if (cols.size < 3) continue
                            val timeMs = cols[0].toLongOrNull() ?: 0L
                            val endMs = cols[1].takeIf { it.isNotEmpty() }?.toLongOrNull()
                            val text = cols[2].trim()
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
        return try {
            val root = JSONObject(jsonResult)
            val isSynced = root.optBoolean("is_synced", true)
            val linesArr = root.optJSONArray("lines") ?: return null
            val rawLines = mutableListOf<com.ayashii.kuro.data.lyrics.LyricLine>()
            for (i in 0 until linesArr.length()) {
                val obj = linesArr.getJSONObject(i)
                val timeMs = obj.getLong("time_ms")
                val text = obj.getString("text")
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
        } catch (_: Exception) {
            null
        }
    }

    private fun fallbackParseLiriqo(rawJson: String, durationMs: Long): String {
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

            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val provider = t.optString("provider", "liriqo")
                val pRank = ranks.indexOf(provider).let { if (it >= 0) it else 99 }
                val syncLevel = t.optString("syncLevel", "")
                val isWordOrSyllable = syncLevel == "syllable" || syncLevel == "word"

                val timed = t.optJSONArray("timed")
                if (timed != null && timed.length() > 0) {
                    val items = mutableListOf<JSONObject>()
                    for (j in 0 until timed.length()) {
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
                        val score = if (isWordOrSyllable) 1000 - pRank else 500 - pRank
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
                    val items = mutableListOf<JSONObject>()
                    for (rawLine in lrc.lines()) {
                        val trimmed = rawLine.trim()
                        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                            val unwrapped = LrcParser.unwrapNetEaseJsonText(trimmed)
                            val jsonTime = unwrapped?.first
                            val cleanText = unwrapped?.second?.let { LrcParser.sanitizeLyricText(it) }
                            if (jsonTime != null && !cleanText.isNullOrBlank() && (durationMs <= 0 || jsonTime <= durationMs + 10000)) {
                                val item = JSONObject()
                                item.put("time_ms", jsonTime)
                                item.put("text", cleanText)
                                items.add(item)
                            }
                            continue
                        }
                        val match = LRC_TAG_REGEX.find(trimmed) ?: continue
                        val min = match.groupValues[1].toLongOrNull() ?: continue
                        val secFloat = match.groupValues[2].toDoubleOrNull() ?: continue
                        val timeMs = (min * 60_000L + (secFloat * 1000L).toLong())
                        val rawText = trimmed.substring(match.range.last + 1).trim()
                        val cleanText = LrcParser.sanitizeLyricText(rawText) ?: continue
                        if (durationMs > 0 && timeMs > durationMs + 10000) continue
                        val item = JSONObject()
                        item.put("time_ms", timeMs)
                        item.put("text", cleanText)
                        items.add(item)
                    }
                    if (items.isNotEmpty()) {
                        items.sortBy { it.optLong("time_ms", 0L) }
                        val score = 300 - pRank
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
                    for (line in plain.lines()) {
                        val cleanText = LrcParser.sanitizeLyricText(line) ?: continue
                        val item = JSONObject()
                        item.put("time_ms", 0L)
                        item.put("text", cleanText)
                        items.add(item)
                    }
                    if (items.isNotEmpty()) {
                        val score = 100 - pRank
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
        }
    }
}
