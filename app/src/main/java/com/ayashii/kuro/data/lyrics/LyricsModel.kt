package com.ayashii.kuro.data.lyrics

data class LyricLine(
    val timeMs: Long,
    val text: String,
    var translation: String? = null,
    val endTimeMs: Long? = null
)

private val INTRO_STATIC_SET = setOf("♪", "♫", "🎶", "(instrumental)", "[instrumental]", "(intro)", "[intro]", "intro", "...", "---", "--", "null")

/* Linear scan equivalent to the old regex
   ^[♪♫🎶\s\-\.\(\)\[\]]*(instrumental|intro|music)?[♪♫🎶\s\-\.\(\)\[\]]*$
   The two adjacent ambiguous quantifier groups backtracked quadratically on
   a long run of token characters ending in a non-matching character
   (finding 32); this scan is O(n) with no backtracking. */
internal fun isIntroToken(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return true
    val lower = trimmed.lowercase(java.util.Locale.ROOT)
    if (lower in INTRO_STATIC_SET) {
        return true
    }
    fun isTokenChar(c: Char): Boolean =
        c == '♪' || c == '♫' || c == '-' || c == '.' || c == '(' || c == ')' ||
            c == '[' || c == ']' || c.isWhitespace() ||
            c == '\uD83C' || c == '\uDFB6' /* 🎶 surrogate pair */
    var i = 0
    while (i < lower.length && isTokenChar(lower[i])) i++
    for (word in arrayOf("instrumental", "intro", "music")) {
        if (lower.startsWith(word, i)) {
            i += word.length
            break
        }
    }
    while (i < lower.length && isTokenChar(lower[i])) i++
    return i == lower.length
}

data class LyricsData(
    val trackId: String,
    val title: String,
    val artist: String,
    val lines: List<LyricLine>,
    val isSynced: Boolean = true,
    /* Musixmatch commontrack_id when the lyrics came from (or were
       matched by) Musixmatch, so translation can fetch crowd
       translations directly instead of searching again. Null for
       lyrics from the legacy providers. */
    val musixmatchId: Long? = null,
    /* Track duration known at fetch time (0 = unknown), persisted so
       translation candidate matching keeps the duration signal on the
       base-cache and translateLyrics() paths, not just fresh fetches. */
    val durationSeconds: Long = 0L,
    /* Musixmatch has_translations flag for [musixmatchId]; false means
       crowd translation is known-absent and must not be requested.
       Null when unknown (legacy providers / older cache entries). */
    val musixmatchHasTranslations: Boolean? = null
) {
    fun getCurrentLineIndex(positionMs: Long): Int {
        if (!isSynced || lines.isEmpty()) return -1

        val effectivePos = positionMs.coerceAtLeast(0L)
        val firstLine = lines[0]

        if (effectivePos < firstLine.timeMs) {
            return -1
        }

        if (firstLine.timeMs == 0L) {
            if (isIntroToken(firstLine.text)) {
                val nextTime = if (lines.size > 1) lines[1].timeMs else Long.MAX_VALUE
                if (effectivePos < nextTime) {
                    return -1
                }
            }
            if (positionMs < 0L) {
                return -1
            }
            if (isIntroToken(firstLine.text) && lines.size > 1 && lines[1].timeMs >= 3000L && effectivePos < minOf(lines[1].timeMs / 2, 2000L)) {
                return -1
            }
        }

        var left = 0
        var right = lines.size - 1
        var result = -1

        while (left <= right) {
            val mid = (left + right) / 2
            if (lines[mid].timeMs <= effectivePos) {
                result = mid
                left = mid + 1
            } else {
                right = mid - 1
            }
        }

        if (result == 0 && lines[0].timeMs == 0L && isIntroToken(lines[0].text)) {
            return -1
        }

        if (result >= 0) {
            val activeLine = lines[result]
            val end = activeLine.endTimeMs
            val nextLineStart = if (result + 1 < lines.size) lines[result + 1].timeMs else Long.MAX_VALUE
            if (end != null && nextLineStart - end > 5000L && effectivePos > end) {
                return -1
            }
            if (activeLine.text.isBlank()) {
                return -1
            }
        }

        return result
    }
}
