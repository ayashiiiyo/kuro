package com.ayashii.kuro.data.lyrics

import com.ayashii.kuro.data.JsonGuard

object LrcParser {

    /* Bounds against crafted lyric payloads (findings 2/11): a real song has
       far fewer lines, repeats a line at only a handful of timestamps, and
       no single line approaches this length. Caps truncate rather than
       reject so legitimate long lyrics still display. */
    const val MAX_LYRIC_LINES = 2_000
    const val MAX_TIMESTAMPS_PER_LINE = 16
    const val MAX_LYRIC_TEXT_LENGTH = 2_000

    /* Aggregate budget (run-3 finding 7): the per-line and per-song
       caps above multiply to ~4M chars, which was retained whole,
       written to the disk cache, and uploaded to up to three
       translation endpoints on every play. A normal song's text is
       tens of KB at most, so 256K chars is still an order of
       magnitude of headroom. Text and translation get separate
       budgets in sanitizeLines: exhausting the translation budget
       drops further translations but never the lyric lines
       themselves, so re-sanitizing a translated set cannot truncate
       the displayed lyrics. */
    const val MAX_TOTAL_LYRIC_TEXT_LENGTH = 256 * 1024

    /* Pre-parse bound for a JSON-shaped (NetEase) lyric line, matching the
       Rust LRC path's 16 KiB line cap. JSONObject materializes the whole
       DOM before the token/text caps below can run, so without this a
       single line of ~1.3M empty c tokens (within the 4 MB body cap)
       becomes >1M JSONObject/HashMap instances and OOMs (X-3da4eafc82).
       16K chars is 8x the MAX_LYRIC_TEXT_LENGTH output cap and still
       allows ~1,400 minimal single-character tokens ({"tx":"x"}), far
       beyond any real sung line, while bounding the worst-case DOM to
       ~5.5K empty objects. */
    const val MAX_NETEASE_JSON_LINE_LENGTH = 16 * 1024

    /* [h:mm:ss] with up to 3-digit hours, or [mmm:ss] with up to
       4-digit minutes: long mixes/concerts past 99:59 (and past
       999 minutes) must not silently lose their later lines.
       Seconds, and minutes beside hours, stay < 60. */
    private val TIME_TAG_REGEX = Regex("""\[\s*(?:(\d{1,3}):([0-5]\d)|(\d{1,4})):([0-5]\d)(?:[.:](\d{1,3}))?\s*\]""")
    private val OFFSET_TAG_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*\]""", RegexOption.IGNORE_CASE)

    fun unwrapNetEaseJsonText(raw: String): Pair<Long?, String>? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
        /* Reject over-long lines before JSONObject materializes them
           (X-3da4eafc82); same empty result as a parse failure, so the
           crafted line is dropped instead of OOMing on every replay. */
        if (trimmed.length > MAX_NETEASE_JSON_LINE_LENGTH) return null to ""
        /* JsonGuard rejects over-nested lines before org.json's recursive
           parser can overflow the stack (F-b79dfab150) and turns a parse
           failure into the same empty result as the catch below, so the
           crafted line is dropped instead of crashing on every replay. */
        val obj = JsonGuard.parseObjectOrNull(trimmed) ?: return null to ""
        return try {
            val timeMs = if (obj.has("t")) obj.optLong("t", -1L).takeIf { it >= 0L } else null
            val cArr = obj.optJSONArray("c")
            if (cArr != null) {
                val sb = StringBuilder()
                for (i in 0 until minOf(cArr.length(), MAX_LYRIC_LINES)) {
                    if (sb.length >= MAX_LYRIC_TEXT_LENGTH) break
                    val token = cArr.optJSONObject(i)
                    if (token != null) {
                        sb.append(token.optString("tx", ""))
                    }
                }
                timeMs to sb.toString().trim()
            } else {
                timeMs to ""
            }
        } catch (_: Exception) {
            null to ""
        }
    }

    fun isJunkOrCreditLine(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        val unwrapped = unwrapNetEaseJsonText(t)
        if (unwrapped != null) {
            val inner = unwrapped.second
            if (inner.isEmpty()) return true
            return isJunkOrCreditLine(inner)
        }
        if ((t.startsWith("{") && t.endsWith("}")) || t.contains("\"tx\":") || t.contains("\"c\":[")) {
            return true
        }
        val lower = t.lowercase(java.util.Locale.ROOT)
        if (lower.startsWith("——") || lower.startsWith("···")) return true
        if (lower.contains("纯音乐") ||
            lower.contains("请欣赏") ||
            lower.contains("无歌词") ||
            lower.contains("純音樂") ||
            lower.contains("instrumental") ||
            lower.contains("translation provided") ||
            lower.contains("版权所有") ||
            lower.contains("lirik tidak tersedia")
        ) {
            return true
        }
        return lower.startsWith("written by") ||
            lower.startsWith("produced by") ||
            lower.startsWith("composed by") ||
            lower.startsWith("arranged by") ||
            lower.startsWith("lyrics by") ||
            lower.startsWith("lyricist") ||
            lower.startsWith("composer") ||
            lower.startsWith("arranger") ||
            lower.startsWith("penulis lirik") ||
            lower.startsWith("komposer") ||
            lower.startsWith("aransemen") ||
            lower.startsWith("produser") ||
            lower.startsWith("作词") ||
            lower.startsWith("作詞") ||
            lower.startsWith("作曲") ||
            lower.startsWith("编曲") ||
            lower.startsWith("編曲") ||
            lower.startsWith("词曲") ||
            lower.startsWith("制作人") ||
            lower.startsWith("製作人") ||
            lower.startsWith("和声") ||
            lower.startsWith("混音") ||
            lower.startsWith("母带") ||
            lower.startsWith("录音") ||
            lower.startsWith("吉他") ||
            lower.startsWith("贝斯") ||
            lower.startsWith("鼓") ||
            lower.startsWith("弦乐") ||
            lower.startsWith("演唱") ||
            lower.startsWith("原唱") ||
            lower.startsWith("出品") ||
            lower.startsWith("发行") ||
            lower.startsWith("词:") ||
            lower.startsWith("词：") ||
            lower.startsWith("曲:") ||
            lower.startsWith("曲：") ||
            lower.startsWith("编:") ||
            lower.startsWith("编：")
    }

    fun sanitizeLyricText(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val unwrapped = unwrapNetEaseJsonText(trimmed)
        val candidate = unwrapped?.second ?: trimmed
        if (candidate.isEmpty() || isJunkOrCreditLine(candidate)) return null
        return candidate.take(MAX_LYRIC_TEXT_LENGTH)
    }

    fun sanitizeLines(lines: List<LyricLine>): List<LyricLine> {
        if (lines.isEmpty()) return emptyList()
        val cleaned = mutableListOf<LyricLine>()
        var totalTextChars = 0
        var totalTranslationChars = 0
        for (line in lines) {
            if (cleaned.size >= MAX_LYRIC_LINES) break
            val cleanText = sanitizeLyricText(line.text) ?: continue
            /* Finding 7: stop retaining lines once the aggregate
               text budget is spent, instead of keeping up to
               MAX_LYRIC_LINES x MAX_LYRIC_TEXT_LENGTH chars. */
            if (totalTextChars + cleanText.length > MAX_TOTAL_LYRIC_TEXT_LENGTH) break
            totalTextChars += cleanText.length
            val candidateTrans = line.translation?.let { trans ->
                val unwrappedTrans = unwrapNetEaseJsonText(trans)?.second ?: trans.trim()
                if (unwrappedTrans.isEmpty() || isJunkOrCreditLine(unwrappedTrans)) null
                else unwrappedTrans.take(MAX_LYRIC_TEXT_LENGTH)
            }
            /* Separate translation budget: past it the line is kept
               untranslated rather than dropped. */
            val cleanTrans = if (candidateTrans != null &&
                totalTranslationChars + candidateTrans.length <= MAX_TOTAL_LYRIC_TEXT_LENGTH
            ) {
                totalTranslationChars += candidateTrans.length
                candidateTrans
            } else {
                null
            }
            cleaned.add(line.copy(text = cleanText, translation = cleanTrans))
        }
        return cleaned
    }

    fun parse(lrcContent: String): List<LyricLine> {
        val offsetMatch = OFFSET_TAG_REGEX.find(lrcContent)
        val offsetMs = if (offsetMatch != null) {
            val rawOffset = offsetMatch.groupValues[1].trim()
            val sign = if (rawOffset.startsWith("-")) -1L else 1L
            /* Clamp before multiplying: an offset near Long.MAX_VALUE
               used to wrap negative and clamp every line to 0. A
               real offset is well under a day. */
            /* More digits than a Long holds is still a huge offset,
               not zero: clamp it like any other out-of-range value
               instead of dropping the shift entirely. */
            val digits = rawOffset.removePrefix("+").removePrefix("-")
                .trimStart('0')
            val num = if (digits.length > 18) 86_400_000L
                else (digits.toLongOrNull() ?: 0L).coerceAtMost(86_400_000L)
            sign * num
        } else {
            0L
        }

        val rawLines = mutableListOf<LyricLine>()

        for (line in lrcContent.lineSequence()) {
            if (rawLines.size >= MAX_LYRIC_LINES) break
            val trimmed = line.trim()
            if (trimmed.isNotBlank()) {
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    val unwrapped = unwrapNetEaseJsonText(trimmed)
                    val jsonTime = unwrapped?.first
                    val cleanText = unwrapped?.second?.let { sanitizeLyricText(it) }
                    if (jsonTime != null && !cleanText.isNullOrBlank()) {
                        /* Saturate: a crafted NetEase t near Long.MAX
                           plus a positive offset must not wrap
                           negative and collapse the line to 0. */
                        val shifted = jsonTime.coerceAtMost(Long.MAX_VALUE - 86_400_000L) + offsetMs
                        rawLines.add(LyricLine(timeMs = shifted.coerceAtLeast(0L), text = cleanText))
                    }
                    continue
                }
                /* Keep only the first MAX_TIMESTAMPS_PER_LINE matches for
                   expansion, but still track the last one so the lyric text
                   is taken after every tag. Storing all matches (and one
                   full-text LyricLine per match) let a line with tens of
                   thousands of tags amplify quadratically. */
                val matches = mutableListOf<MatchResult>()
                var lastMatch: MatchResult? = null
                var matchCount = 0
                for (match in TIME_TAG_REGEX.findAll(trimmed)) {
                    /* A line with this many tags is crafted, not a chorus
                       repeat: stop scanning and drop the line. */
                    if (++matchCount > 64) break
                    if (matches.size < MAX_TIMESTAMPS_PER_LINE) matches.add(match)
                    lastMatch = match
                }
                if (matchCount > 64) continue
                if (matches.isNotEmpty() && lastMatch != null) {
                    val rawText = trimmed.substring(lastMatch.range.last + 1).trim()
                    val cleanText = if (rawText.isBlank()) "" else (sanitizeLyricText(rawText) ?: continue)
                    for (match in matches) {
                        if (rawLines.size >= MAX_LYRIC_LINES) break
                        /* [h:mm:ss] and [mmm:ss] both parse; seconds
                           (and minutes beside hours) must be < 60,
                           so [03:99] is dropped instead of becoming
                           279 s. */
                        val hours = match.groupValues[1].toLongOrNull()
                        val min = (match.groupValues[2].toLongOrNull()
                            ?: match.groupValues[3].toLongOrNull()) ?: continue
                        val sec = match.groupValues[4].toLongOrNull() ?: continue
                        val msStr = match.groupValues[5]
                        val ms = when (msStr.length) {
                            1 -> msStr.toLong() * 100
                            2 -> msStr.toLong() * 10
                            3 -> msStr.toLong()
                            else -> 0L
                        }
                        val timeMs = ((hours ?: 0L) * 3_600_000L + min * 60_000L + sec * 1_000L + ms + offsetMs).coerceAtLeast(0L)
                        rawLines.add(LyricLine(timeMs = timeMs, text = cleanText))
                    }
                }
            }
        }

        val sorted = rawLines.sortedBy { it.timeMs }
        val result = mutableListOf<LyricLine>()
        for (line in sorted) {
            if (line.text.isBlank()) {
                if (result.isNotEmpty() && result.last().endTimeMs == null) {
                    val prev = result.removeAt(result.size - 1)
                    result.add(prev.copy(endTimeMs = line.timeMs))
                }
            } else {
                result.add(line)
            }
        }

        return result
    }

    fun parsePlain(plainContent: String, durationMs: Long = 0L): List<LyricLine> {
        val lines = plainContent.lineSequence()
            .mapNotNull { sanitizeLyricText(it) }
            .filter { it.isNotBlank() }
            .take(MAX_LYRIC_LINES)
            .toList()

        if (lines.isEmpty()) return emptyList()

        return lines.map { text ->
            LyricLine(timeMs = -1L, text = text)
        }
    }
}
