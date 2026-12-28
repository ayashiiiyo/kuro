package com.ayashii.kuro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.widget.RemoteViews
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.ayashii.kuro.data.FavoritesStoreLock
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.player.PlayerQueueManager
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.ayashii.kuro.MainActivity
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.remote.MusicRepository
import com.ayashii.kuro.service.PlaybackService
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val COMMAND_ACTION = "com.ayashii.kuro.widget.COMMAND"
const val WIDGET_SOURCE_URL_KEY = "kuro_source_url"
const val WIDGET_FAVORITES_CHANGED = "com.ayashii.kuro.widget.FAVORITES_CHANGED"
private const val PREFS = "kuro_widget_state"
private const val KEY_TRACK = "track"
private const val KEY_PLAYING = "playing"
private const val KEY_POSITION = "position"
private const val KEY_DURATION = "duration"
private const val KEY_REPEAT_MODE = "repeat_mode"
private const val KEY_ACCOUNT_FP = "account_fp"

/**
 * The one lock serializing writers of the `kuro_widget_state`
 * SharedPreferences against the logout/account-switch clear
 * ([clearKuroWidgetState]), mirroring FavoritesStoreLock for
 * `kuro_favorites`.
 *
 * Run-3 #46: a writer that captured the account generation before
 * going off-main (MusicViewModel.syncWidgetState) must hold [lock]
 * across its final generation recheck and the `apply()` that lands
 * the write. The clear holds the same lock across its `commit()`,
 * so check-and-write is atomic against the clear: the write either
 * lands before the clear (which then wipes it) or observes the new
 * generation inside the lock and writes nothing. Without the shared
 * lock, a write that passed its generation check on IO could land
 * after the clear and resurrect the previous account's widget
 * track, tagged with the new account.
 */
internal object WidgetStateStoreLock {
    val lock: Any = Any()
}

/* Source watch URL for a mediaId, or empty when the id is not a plain
   video id. This is the only URL fallback that may be persisted (into
   fav_list or the widget snapshot) when the source-URL metadata extra
   is absent: MediaItem.localConfiguration.uri is the resolved signed
   stream URL and must never be stored. Mirrors the playback service's
   notification toggle, which likewise never persists it. */
private val VIDEO_ID_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")

internal fun watchUrlForMediaId(mediaId: String): String =
    if (mediaId.matches(VIDEO_ID_PATTERN)) {
        "https://www.youtube.com/watch?v=$mediaId"
    } else {
        ""
    }

/* Reviewer B2 L7: fav_list / persisted-queue prefs are parsed raw at
   startup and on toggles. org.json recurses per nesting level, so a
   corrupt or crafted value (bad restore, hand-edited prefs) could
   overflow the stack -- StackOverflowError is an Error the usual
   catch (Exception) misses, crash-looping service start -- or
   materialize millions of DOM nodes from a flat flood. JsonGuard
   bounds depth and node count before parsing. Legitimate values are
   depth 2 (array of flat track objects, ~13 nodes per entry), so
   depth 16 and 262144 nodes (~20k tracks) are far above any real
   favorites list or queue. Returns an empty array for absent/blank
   input and null for corrupt/over-budget input, so callers can fail
   closed (empty/drop) without mistaking corruption for a deliberate
   empty list. Shared by the ViewModel, playback service and widget
   favorite/queue readers so the budgets cannot drift apart. */
internal const val MAX_PERSISTED_TRACK_ARRAY_NODES = 262_144
private const val MAX_PERSISTED_TRACK_JSON_DEPTH = 16

internal fun parsePersistedTrackArray(
    raw: String?,
    maxNodes: Int = MAX_PERSISTED_TRACK_ARRAY_NODES
): org.json.JSONArray? {
    if (raw.isNullOrBlank()) return org.json.JSONArray()
    if (JsonGuard.exceeds(raw, MAX_PERSISTED_TRACK_JSON_DEPTH, maxNodes)) {
        return null
    }
    return try {
        org.json.JSONArray(raw)
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        /* Defense in depth: the depth scan above should already have
           rejected anything deep enough to overflow. */
        null
    }
}

/* Reviewer B2 L2: snapshots/favorites persisted by older builds can
   still hold a resolved signed googlevideo stream URL (expiring, and
   a credential-bearing URL that must not sit in prefs or be copied
   into fav_list). Drop any googlevideo-host URL at load/copy time,
   replacing it with the watch URL for the mediaId (or empty). Only
   the authority is inspected, so a googlevideo mention in a path or
   query of another host is untouched; userinfo/port tricks resolve
   to the real host.

   Reviewer B4 L1: the host must be decided by a real URL parser, not
   string slicing. A backslash terminates the authority for OkHttp /
   WHATWG parsers, so https://rr1.googlevideo.com\@evil.example/ has
   host rr1.googlevideo.com even though the text after the last '@'
   is evil.example; likewise https:\\host, https:/host, embedded
   tabs, percent-encoded dots and unicode dots all resolve to a
   googlevideo host downstream while evading a naive authority
   slice. OkHttp's HttpUrl is therefore the authority on the host
   (as in TrustedHosts), with a normalized fallback below for the
   scheme-relative / schemeless / malformed-separator forms OkHttp
   rejects but other parsers (WebView, android.net.Uri) accept. */
internal fun sanitizedPersistedTrackUrl(url: String?, mediaId: String): String {
    val candidate = url?.takeIf { it.isNotBlank() } ?: return watchUrlForMediaId(mediaId)
    return if (isGoogleVideoHostUrl(candidate)) watchUrlForMediaId(mediaId) else candidate
}

private fun isGoogleVideoHost(host: String): Boolean {
    val normalized = host.lowercase().trimEnd('.')
    return normalized == "googlevideo.com" || normalized.endsWith(".googlevideo.com")
}

private fun isGoogleVideoHostUrl(url: String): Boolean {
    /* WHATWG parsers trim leading/trailing C0 controls and spaces. */
    val trimmed = url.trim { it <= ' ' }
    if (trimmed.isEmpty()) return false
    trimmed.toHttpUrlOrNull()?.let { return isGoogleVideoHost(it.host) }

    /* WHATWG parsers also remove tab/CR/LF anywhere in the URL, so
       ht<TAB>tps://rr1.googlevideo<TAB>.com/ is a googlevideo URL to
       them. If that reading parses, it decides the host. */
    val tabStripped = trimmed.filterNot { it == '\t' || it == '\r' || it == '\n' }
    if (tabStripped != trimmed) {
        tabStripped.toHttpUrlOrNull()?.let { return isGoogleVideoHost(it.host) }
    }

    /* Remaining forms OkHttp rejects: scheme-relative, schemeless,
       single/backslash separators after the scheme, other C0
       controls or spaces inside the authority, invalid ports,
       percent/unicode-dot hosts it could not canonicalize. Parsers
       disagree on spaces/controls in an authority (terminator vs
       removed), so check every reading and fail closed if any of
       them puts a googlevideo host in the authority. A normal
       watch/non-googlevideo URL reads as non-googlevideo under all
       of them and is kept verbatim. */
    val controlStripped = tabStripped.filterNot { it < ' ' || it == '\u007F' }
    val spaceStripped = controlStripped.filterNot { it == ' ' }
    return listOf(tabStripped, controlStripped, spaceStripped)
        .distinct()
        .any { isGoogleVideoHostUrlFallback(it) }
}

/* Rewrite a scheme-relative / schemeless / malformed-separator URL
   into an https URL with the same authority, or null when the text
   has no authority at all (relative path, opaque scheme such as
   mailto:/data:). Backslashes count as separators exactly as they
   do for special schemes in WHATWG parsing. */
private fun googleVideoAuthorityCandidate(url: String): String? {
    if (url.isEmpty()) return null
    val colon = url.indexOf(':')
    val firstSeparator = url.indexOfFirst { it == '/' || it == '\\' || it == '?' || it == '#' }
    if (colon > 0 && (firstSeparator < 0 || colon < firstSeparator)) {
        val prefix = url.substring(0, colon)
        val rest = url.substring(colon + 1)
        val separators = rest.takeWhile { it == '/' || it == '\\' }.length
        /* Any scheme with a // (or \\, /\, \/) authority, even a
           malformed scheme name: the authority is what matters. */
        if (separators >= 2 && !prefix.contains('@')) {
            return "https://" + rest.drop(separators)
        }
        val cleanedPrefix = prefix.filterNot { it <= ' ' }
        val schemeLike = cleanedPrefix.isNotEmpty() &&
            cleanedPrefix.first().isLetter() &&
            cleanedPrefix.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' } &&
            !cleanedPrefix.contains('.')
        if (schemeLike) {
            val scheme = cleanedPrefix.lowercase()
            return when {
                /* Special schemes accept zero, one or many
                   separators: https:host, https:/host, https:\\host
                   and https:///host all have host as authority. */
                scheme in setOf("http", "https", "ws", "wss", "ftp") ->
                    "https://" + rest.drop(separators)
                /* user:pass@host with no scheme reads as scheme
                   "user" here; an '@' in the first segment means
                   authority form, so fail closed on its real host. */
                rest.takeWhile { it != '/' && it != '\\' && it != '?' && it != '#' }
                    .contains('@') -> "https://$url"
                else -> null
            }
        }
        /* Prefix contains a dot or '@': schemeless host:port or
           user@host:port, handled by the schemeless path below. */
    }
    if (url.length >= 2 && url[0] in "/\\" && url[1] in "/\\") {
        return "https://" + url.trimStart('/', '\\')
    }
    if (url[0] in "/\\?#") return null
    return "https://$url"
}

private fun isGoogleVideoHostUrlFallback(url: String): Boolean {
    val candidate = googleVideoAuthorityCandidate(url) ?: return false
    candidate.toHttpUrlOrNull()?.let { return isGoogleVideoHost(it.host) }
    /* The normalized form still does not parse (invalid port,
       percent/control/unicode tricks in the authority, ...). Slice
       the authority the way a parser would: it ends at the first
       '/', '\', '?', '#', space or control -- crucially a backslash
       ends it before any '@', so googlevideo.com\@evil resolves to
       the googlevideo host -- and the host is after the last '@'. */
    val authority = candidate.substringAfter("://")
        .takeWhile { it != '/' && it != '\\' && it != '?' && it != '#' && it > ' ' && it != '\u007F' }
    if (authority.isEmpty()) return false
    val hostPort = authority.substringAfterLast('@')
    if (hostPort.startsWith("[")) return false
    return isGoogleVideoHost(normalizeHostForDetection(hostPort.substringBefore(':')))
}

/* Canonicalize a raw authority host for comparison only: repeatedly
   percent-decode (so %2e, %252e and %09 cannot hide a dot or a
   control), decode \uXXXX / %uXXXX escapes, map unicode and
   fullwidth dots/letters to ASCII, cut at any decoded separator,
   and drop controls / zero-width characters. Only an exact
   googlevideo.com suffix after all of that counts, so a decoded
   googlevideo.com.evil.example still does not match. */
private fun normalizeHostForDetection(rawHost: String): String {
    var host = rawHost
    repeat(3) {
        host = percentDecodeHost(host)
    }
    host = host.map { ch ->
        when {
            ch == '。' || ch == '．' || ch == '｡' -> '.'
            ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
            else -> ch
        }
    }.joinToString("")
    host = host.takeWhile { it != '/' && it != '\\' && it != '@' && it != '?' && it != '#' && it != ':' }
    host = host.filterNot {
        it <= ' ' || it == '\u007F' || it == '\u00AD' ||
            it in '\u200B'..'\u200D' || it == '\uFEFF'
    }
    return host.lowercase().trim('.')
}

private fun percentDecodeHost(host: String): String {
    if (!host.contains('%') && !host.contains('\\')) return host
    val out = StringBuilder(host.length)
    var i = 0
    while (i < host.length) {
        val unicodeDot = when {
            host.startsWith("%e3%80%82", i, ignoreCase = true) -> '。'
            host.startsWith("%ef%bc%8e", i, ignoreCase = true) -> '．'
            host.startsWith("%ef%bd%a1", i, ignoreCase = true) -> '｡'
            else -> null
        }
        val percentByte = if (host[i] == '%' && i + 2 < host.length) {
            val hi = host[i + 1].digitToIntOrNull(16)
            val lo = host[i + 2].digitToIntOrNull(16)
            if (hi != null && lo != null) hi * 16 + lo else null
        } else {
            null
        }
        val escapedChar = if (i + 5 < host.length &&
            ((host[i] == '\\' && host[i + 1] == 'u') ||
                (host[i] == '%' && (host[i + 1] == 'u' || host[i + 1] == 'U')))
        ) {
            host.substring(i + 2, i + 6).toIntOrNull(16)?.toChar()
        } else {
            null
        }
        when {
            unicodeDot != null -> {
                out.append(unicodeDot)
                i += 9
            }
            escapedChar != null -> {
                out.append(escapedChar)
                i += 6
            }
            percentByte != null -> {
                out.append(percentByte.toChar())
                i += 3
            }
            else -> {
                out.append(host[i])
                i++
            }
        }
    }
    return out.toString()
}

/* Reviewer B4 L2: corrupt-store quarantine copies the raw value into
   a permanent backup key. A legacy value can still contain a signed
   googlevideo URL, which must not be persisted a second time just
   because the store around it broke. Scrub every googlevideo-host
   URL out of the raw text before it is backed up, replacing just
   the URL token with a watch-URL placeholder so the surrounding
   (corrupt) structure -- ids, titles, playlist shape -- stays
   recoverable; the real watch URL can be rebuilt from the track id.
   Only authority-position googlevideo hosts are scrubbed: a
   googlevideo mention in a title, a path segment or a query value
   of another host, and a googlevideo.com.evil.example host, are
   left alone, as is a googlevideo userinfo in front of another
   host. Scheme, scheme-relative, schemeless, userinfo, backslash,
   JSON-escaped (\/, \u002f), percent-encoded and percent/unicode-
   dot forms are all recognized, matching isGoogleVideoHostUrl.
   Reviewer B5: the host labels themselves may be encoded, so there
   is no literal-"googlevideo" substring gate any more. Candidates
   are found by decoding host-label units (see decodeHostUnitAt):
   goog\u006cevideo, google%76ideo, fullwidth letters, a literal
   ℊ (U+210A, normalized to g), zero-width or tab escapes between
   letters, and googlevideo.c\u006fm all match, while the
   authority checks in googleVideoUrlSpanInText
   still keep encoded mentions and encoded other-host forms
   (evilgoog\u006cevideo.com, goog\u006cevideo.com.evil.example,
   goog\u006cevideo.com@evil.example) untouched. The scan only
   attempts a label match at characters that can start an encoded
   'g', so a backup with no candidate costs one linear pass. */
internal fun scrubGoogleVideoUrlsForBackup(raw: String): String {
    val out = StringBuilder(raw.length)
    var copiedUpTo = 0
    var searchFrom = 0
    while (searchFrom < raw.length) {
        var candidate = -1
        var labelEnd = -1
        var i = searchFrom
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == 'g' || ch == 'G' || ch == 'ｇ' || ch == 'Ｇ' ||
                ch == '\u210A' ||
                ch == '\\' || ch == '%' || ch == '&' ||
                ch in '\u24B6'..'\u24E9'
            ) {
                val end = matchEncodedHostLabel(raw, i, "googlevideo")
                if (end != null) {
                    candidate = i
                    labelEnd = end
                    break
                }
            }
            i++
        }
        if (candidate < 0) break
        val span = googleVideoUrlSpanInText(raw, candidate, labelEnd)
        if (span == null || span.first < copiedUpTo) {
            searchFrom = candidate + 1
            continue
        }
        out.append(raw, copiedUpTo, span.first)
        out.append("https://www.youtube.com/watch?v=REDACTED")
        copiedUpTo = span.second
        searchFrom = span.second
    }
    if (copiedUpTo == 0) return raw
    out.append(raw, copiedUpTo, raw.length)
    return out.toString()
}

/* Match [label] at [start] in raw text, where each letter may be
   spelled literally, fullwidth, or as a \uXXXX / %XX / %uXXXX /
   entity / double-encoded unit, and ignored host characters
   (zero-width, tab escapes, ...) may sit between letters.
   Returns the raw index just past the label, or null. */
private fun matchEncodedHostLabel(raw: String, start: Int, label: String): Int? {
    var pos = start
    for (index in label.indices) {
        if (index > 0) pos = skipIgnoredHostChars(raw, pos)
        val unit = decodeHostUnitAt(raw, pos) ?: return null
        if (unit.second.lowercaseChar() != label[index]) return null
        pos += unit.first
    }
    return pos
}

private fun normalizeDecodedHostChar(ch: Char): Char = when {
    ch == '。' || ch == '．' || ch == '｡' -> '.'
    ch in '\uFF01'..'\uFF5E' -> (ch.code - 0xFEE0).toChar()
    ch in '\u24B6'..'\u24CF' -> ('A'.code + (ch.code - 0x24B6)).toChar()
    ch in '\u24D0'..'\u24E9' -> ('a'.code + (ch.code - 0x24D0)).toChar()
    ch == '\u210A' -> 'g'
    else -> ch
}

private fun percentByteAt(raw: String, pos: Int): Int? {
    if (pos + 2 >= raw.length || raw[pos] != '%') return null
    val hi = raw[pos + 1].digitToIntOrNull(16) ?: return null
    val lo = raw[pos + 2].digitToIntOrNull(16) ?: return null
    return hi * 16 + lo
}

private fun hex4At(raw: String, pos: Int): Int? {
    if (pos + 3 >= raw.length) return null
    var value = 0
    for (i in pos until pos + 4) {
        val digit = raw[i].digitToIntOrNull(16) ?: return null
        value = value * 16 + digit
    }
    return value
}

/* The escape body after an encoded backslash (the uXXXX of
   %5cu006c / \u005cu006c, or the t of %5ct), as
   (extra raw length, decoded char), or null. */
private fun escapeAfterEncodedBackslash(raw: String, pos: Int): Pair<Int, Char>? {
    if (pos >= raw.length) return null
    if (raw[pos] == 'u' || raw[pos] == 'U') {
        hex4At(raw, pos + 1)?.let {
            return 5 to normalizeDecodedHostChar(it.toChar())
        }
    }
    val escaped = when (raw[pos]) {
        't' -> '\t'
        'r' -> '\r'
        'n' -> '\n'
        '/' -> '/'
        '\\' -> '\\'
        '.' -> '.'
        'b' -> '\b'
        'f' -> '\u000C'
        '"' -> '"'
        '\'' -> '\''
        else -> null
    } ?: return null
    return 1 to escaped
}

private fun namedEntityChar(body: String): Char? = when (body) {
    "period" -> '.'
    "sol" -> '/'
    "bsol" -> '\\'
    "colon" -> ':'
    "commat" -> '@'
    "quest" -> '?'
    "num" -> '#'
    "semi" -> ';'
    "Tab" -> '\t'
    "NewLine" -> '\n'
    "quot" -> '"'
    "apos" -> '\''
    "lt" -> '<'
    "gt" -> '>'
    "amp" -> '&'
    "percnt" -> '%'
    "equals" -> '='
    "comma" -> ','
    "lpar" -> '('
    "rpar" -> ')'
    "lsqb" -> '['
    "rsqb" -> ']'
    "lcub" -> '{'
    "rcub" -> '}'
    "verbar" -> '|'
    "Hat" -> '^'
    "grave" -> '`'
    "lowbar" -> '_'
    "hyphen" -> '-'
    "ZeroWidthSpace" -> '\u200B'
    else -> null
}

/* One host-text unit at [pos] as (raw length, decoded char), where
   the decoded char is normalized (fullwidth/circled letters and
   unicode dots mapped to ASCII). Recognizes literal characters,
   JSON escapes (\uXXXX, \t, \/, \\, \.), percent encodings (%XX,
   %uXXXX, percent-encoded UTF-8 such as %ef%bd%87 for a fullwidth
   letter or %e2%80%8b for a zero-width space), HTML entities
   (&#108;, &#x6c;, &period;), and one extra layer of encoding of
   the introducer itself (%2576, \\u006c, %5cu006c, %26#108;),
   mirroring the repeated decoding in normalizeHostForDetection.
   This is a detection-only decoding: it decides whether a host
   label spells googlevideo/com and where its boundaries are; the
   raw text outside a scrubbed span is never rewritten. */
private fun decodeHostUnitAt(raw: String, pos: Int, depth: Int = 0): Pair<Int, Char>? {
    if (pos >= raw.length) return null
    when (raw[pos]) {
        '%' -> {
            if (depth < 3 && raw.startsWith("%25", pos, ignoreCase = true)) {
                val synthetic = "%" + raw.substring(pos + 3, minOf(raw.length, pos + 18))
                val decoded = decodeHostUnitAt(synthetic, 0, depth + 1)
                if (decoded != null && decoded.first > 1) {
                    return (decoded.first + 2) to decoded.second
                }
            }
            if (pos + 1 < raw.length && (raw[pos + 1] == 'u' || raw[pos + 1] == 'U')) {
                hex4At(raw, pos + 2)?.let {
                    return 6 to normalizeDecodedHostChar(it.toChar())
                }
            }
            val byte = percentByteAt(raw, pos) ?: return 1 to '%'
            if (byte >= 0xC2) {
                val needed = when {
                    byte < 0xE0 -> 2
                    byte < 0xF0 -> 3
                    byte < 0xF5 -> 4
                    else -> 0
                }
                if (needed > 0) {
                    var codePoint = byte and when (needed) {
                        2 -> 0x1F
                        3 -> 0x0F
                        else -> 0x07
                    }
                    var valid = true
                    for (k in 1 until needed) {
                        val continuation = percentByteAt(raw, pos + 3 * k)
                        if (continuation == null || continuation !in 0x80..0xBF) {
                            valid = false
                            break
                        }
                        codePoint = (codePoint shl 6) or (continuation and 0x3F)
                    }
                    val minCodePoint = when (needed) {
                        2 -> 0x80
                        3 -> 0x800
                        else -> 0x10000
                    }
                    if (valid && codePoint >= minCodePoint && codePoint <= 0xFFFF &&
                        codePoint !in 0xD800..0xDFFF
                    ) {
                        return (3 * needed) to
                            normalizeDecodedHostChar(codePoint.toChar())
                    }
                }
            }
            val decodedChar = byte.toChar()
            if (decodedChar == '\\') {
                escapeAfterEncodedBackslash(raw, pos + 3)?.let {
                    return (3 + it.first) to it.second
                }
            }
            if (decodedChar == '&' && depth < 3) {
                val synthetic = "&" + raw.substring(pos + 3, minOf(raw.length, pos + 15))
                val decoded = decodeHostUnitAt(synthetic, 0, depth + 1)
                if (decoded != null && decoded.first > 1) {
                    return (decoded.first + 2) to decoded.second
                }
            }
            return 3 to normalizeDecodedHostChar(decodedChar)
        }
        '\\' -> {
            if (depth < 3 && pos + 1 < raw.length && raw[pos + 1] == '\\') {
                val decoded = decodeHostUnitAt(raw, pos + 1, depth + 1)
                if (decoded != null && decoded.first > 1) {
                    return (decoded.first + 1) to decoded.second
                }
            }
            if (pos + 1 < raw.length && (raw[pos + 1] == 'u' || raw[pos + 1] == 'U')) {
                hex4At(raw, pos + 2)?.let { value ->
                    val decodedChar = value.toChar()
                    if (decodedChar == '\\') {
                        escapeAfterEncodedBackslash(raw, pos + 6)?.let {
                            return (6 + it.first) to it.second
                        }
                    }
                    return 6 to normalizeDecodedHostChar(decodedChar)
                }
            }
            if (pos + 1 < raw.length) {
                val escaped = when (raw[pos + 1]) {
                    't' -> '\t'
                    'r' -> '\r'
                    'n' -> '\n'
                    '/' -> '/'
                    '\\' -> '\\'
                    '.' -> '.'
                    'b' -> '\b'
                    'f' -> '\u000C'
                    '"' -> '"'
                    '\'' -> '\''
                    else -> null
                }
                if (escaped != null) return 2 to escaped
            }
            return 1 to '\\'
        }
        '&' -> {
            var end = pos + 1
            while (end < raw.length && end < pos + 19 && raw[end] != ';') {
                end++
            }
            if (end < raw.length && raw[end] == ';' && end > pos + 1) {
                val body = raw.substring(pos + 1, end)
                val decoded: Char? = when {
                    body.startsWith("#x") || body.startsWith("#X") ->
                        body.substring(2)
                            .takeIf { digits ->
                                digits.isNotEmpty() && digits.length <= 6 &&
                                    digits.all { it.digitToIntOrNull(16) != null }
                            }
                            ?.toIntOrNull(16)
                            ?.takeIf { it <= 0xFFFF }
                            ?.toChar()
                    body.startsWith("#") ->
                        body.substring(1)
                            .takeIf { digits ->
                                digits.isNotEmpty() && digits.length <= 7 &&
                                    digits.all { it.isDigit() }
                            }
                            ?.toIntOrNull()
                            ?.takeIf { it <= 0xFFFF }
                            ?.toChar()
                    else -> namedEntityChar(body)
                }
                if (decoded != null) {
                    return (end - pos + 1) to normalizeDecodedHostChar(decoded)
                }
            }
            return 1 to '&'
        }
        else -> return 1 to normalizeDecodedHostChar(raw[pos])
    }
}

/* The host-text unit ending at [end] (longest encoded form that
   ends exactly there), or the literal character before it. */
private fun decodeHostUnitEndingAt(raw: String, end: Int): Pair<Int, Char>? {
    if (end <= 0) return null
    /* Fast path: every encoded unit starts with %, \ or &, so with
       no introducer in the window the unit is the literal last
       character. This keeps the backward label/scheme/userinfo
       scans over plain text allocation-light. */
    var hasIntroducer = false
    var i = maxOf(0, end - 16)
    while (i < end - 1) {
        if (raw[i] == '%' || raw[i] == '\\' || raw[i] == '&') {
            hasIntroducer = true
            break
        }
        i++
    }
    if (!hasIntroducer) return 1 to normalizeDecodedHostChar(raw[end - 1])
    var length = minOf(16, end)
    while (length > 1) {
        val decoded = decodeHostUnitAt(raw, end - length)
        if (decoded != null && decoded.first == length) return decoded
        length--
    }
    return 1 to normalizeDecodedHostChar(raw[end - 1])
}

/* Length of a host-label dot at [pos] / ending at [end], in any of
   the spellings a stored URL can carry, or 0. */
private fun dotVariantLengthAt(raw: String, pos: Int): Int {
    val unit = decodeHostUnitAt(raw, pos) ?: return 0
    return if (unit.second == '.') unit.first else 0
}

private fun dotVariantLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (unit.second == '.') unit.first else 0
}

/* Tab/CR/LF, other controls, zero-width characters and encoded
   spaces inside a host: parsers strip or drop them (see
   normalizeHostForDetection), so they cannot be allowed to split
   the host for this scan. A literal space is not ignored: it ends
   a mention in running text. */
private fun isIgnoredHostUnit(unit: Pair<Int, Char>): Boolean {
    val ch = unit.second
    return ch < ' ' || ch == '\u007F' || ch == '\u00AD' ||
        ch in '\u200B'..'\u200D' || ch == '\u2060' || ch == '\uFEFF' ||
        (ch == ' ' && unit.first > 1)
}

private fun ignoredHostCharLengthAt(raw: String, pos: Int): Int {
    val unit = decodeHostUnitAt(raw, pos) ?: return 0
    return if (isIgnoredHostUnit(unit)) unit.first else 0
}

private fun ignoredHostCharLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (isIgnoredHostUnit(unit)) unit.first else 0
}

private fun skipIgnoredHostChars(raw: String, pos: Int): Int {
    var result = pos
    while (true) {
        val length = ignoredHostCharLengthAt(raw, result)
        if (length == 0) return result
        result += length
    }
}

private fun skipIgnoredHostCharsBackward(raw: String, end: Int): Int {
    var result = end
    while (true) {
        val length = ignoredHostCharLengthEndingAt(raw, result)
        if (length == 0) return result
        result -= length
    }
}

/* One authority separator unit ending at [end] -- '/', '\', the
   JSON-escaped '\/', or a percent/unicode/entity encoding of either
   -- as (length, isBackslash), or (0, false). */
private fun separatorUnitEndingAt(raw: String, end: Int): Pair<Int, Boolean> {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0 to false
    return when (unit.second) {
        '/' -> unit.first to false
        '\\' -> unit.first to true
        else -> 0 to false
    }
}

private fun colonUnitLengthAt(raw: String, pos: Int): Int {
    val unit = decodeHostUnitAt(raw, pos) ?: return 0
    return if (unit.second == ':') unit.first else 0
}

private fun colonUnitLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (unit.second == ':') unit.first else 0
}

private fun atUnitLengthEndingAt(raw: String, end: Int): Int {
    val unit = decodeHostUnitEndingAt(raw, end) ?: return 0
    return if (unit.second == '@') unit.first else 0
}

/* Span of the googlevideo-host URL whose (possibly encoded)
   "googlevideo" label starts at [index] and ends at [labelEnd]
   in raw (possibly corrupt) text, or null when that label is not
   a googlevideo authority host in a URL. */
private fun googleVideoUrlSpanInText(raw: String, index: Int, labelEnd: Int): Pair<Int, Int>? {
    /* The label must start a host label: evilgooglevideo.com and
       my-googlevideo.com are other hosts, in any encoding of the
       preceding letter/hyphen/underscore (evil&#108;googlevideo,
       my&#45;googlevideo). An encoded dot before it
       (rr1%2egooglevideo, rr1.\tgooglevideo) still starts the
       label; ignored characters alone do not, because they are
       dropped inside a label (evil\u200bgooglevideo.com is the
       single label evilgooglevideo). */
    var before = index
    while (true) {
        val ignored = ignoredHostCharLengthEndingAt(raw, before)
        if (ignored == 0) break
        before -= ignored
    }
    if (before > 0 && dotVariantLengthEndingAt(raw, before) == 0) {
        val previous = decodeHostUnitEndingAt(raw, before)
        if (previous != null && (previous.second.isLetterOrDigit() ||
                previous.second == '-' || previous.second == '_')
        ) {
            return null
        }
    }

    /* ...googlevideo<dot>com, with a real host terminator after it:
       googlevideo.com.evil.example and googlevideo.comx are other
       hosts, in any encoding of the dot, the com label, or the
       character after it (googlevideo.com\u0078, .com%78); a
       trailing dot or a numeric port still counts. An encoded '@'
       after com is userinfo in front of another host, exactly as
       a literal one is. */
    var pos = skipIgnoredHostChars(raw, labelEnd)
    val dotLength = dotVariantLengthAt(raw, pos)
    if (dotLength == 0) return null
    pos = skipIgnoredHostChars(raw, pos + dotLength)
    val comEnd = matchEncodedHostLabel(raw, pos, "com") ?: return null
    pos = skipIgnoredHostChars(raw, comEnd)
    var hostEnd = pos
    if (pos < raw.length) {
        val next = decodeHostUnitAt(raw, pos)
        if (next != null && (next.second.isLetterOrDigit() ||
                next.second == '-' || next.second == '_' || next.second == '@')
        ) {
            return null
        }
        val trailingDotLength = dotVariantLengthAt(raw, pos)
        if (trailingDotLength > 0) {
            val afterDot = skipIgnoredHostChars(raw, pos + trailingDotLength)
            if (afterDot < raw.length) {
                val after = decodeHostUnitAt(raw, afterDot)
                if (after != null && (after.second.isLetterOrDigit() ||
                        after.second == '-' || after.second == '_')
                ) {
                    return null
                }
            }
            hostEnd = afterDot
            pos = afterDot
        }
        val colonLength = colonUnitLengthAt(raw, pos)
        if (colonLength > 0) {
            var portEnd = skipIgnoredHostChars(raw, pos + colonLength)
            var digits = 0
            while (portEnd < raw.length) {
                val digit = decodeHostUnitAt(raw, portEnd)
                if (digit == null || !digit.second.isDigit()) break
                digits++
                portEnd = skipIgnoredHostChars(raw, portEnd + digit.first)
            }
            if (digits > 0) {
                if (portEnd < raw.length) {
                    val after = decodeHostUnitAt(raw, portEnd)
                    if (after != null && (after.second.isLetterOrDigit() ||
                            after.second == '-' || after.second == '_' ||
                            after.second == '@')
                    ) {
                        return null
                    }
                }
                hostEnd = portEnd
                pos = portEnd
            }
        }
    }

    /* Expand left over subdomain labels (rr1---sn-....googlevideo),
       whose letters, hyphens and dots may likewise be encoded. */
    var hostStart = index
    var labels = 0
    while (labels < 16) {
        /* A stripped tab escape may sit between the dot and the
           label (rr1.\tgooglevideo.com). */
        var dotEnd = hostStart
        while (true) {
            val ignored = ignoredHostCharLengthEndingAt(raw, dotEnd)
            if (ignored == 0) break
            dotEnd -= ignored
        }
        val labelDotLength = dotVariantLengthEndingAt(raw, dotEnd)
        if (labelDotLength == 0) break
        var labelEndBeforeDot = dotEnd - labelDotLength
        while (true) {
            val ignored = ignoredHostCharLengthEndingAt(raw, labelEndBeforeDot)
            if (ignored == 0) break
            labelEndBeforeDot -= ignored
        }
        var labelStart = labelEndBeforeDot
        while (labelStart > 0) {
            val ignored = ignoredHostCharLengthEndingAt(raw, labelStart)
            if (ignored > 0) {
                labelStart -= ignored
                continue
            }
            if (separatorUnitEndingAt(raw, labelStart).first > 0) break
            val unit = decodeHostUnitEndingAt(raw, labelStart) ?: break
            if (unit.second.isLetterOrDigit() || unit.second == '-' ||
                unit.second == '_'
            ) {
                labelStart -= unit.first
            } else {
                break
            }
        }
        if (labelStart == labelEndBeforeDot) {
            /* Leading-dot host (.googlevideo.com): keep the dot in
               the span and let the context check look before it. */
            hostStart = dotEnd - labelDotLength
            break
        }
        hostStart = labelStart
        labels++
    }

    /* URL token end: the signed query must go with the host, but
       JSON structure around the value stays. Quotes, whitespace and
       brackets end the token; a comma ends it only where JSON would
       put a field separator, so a query comma cannot strand a
       signature parameter after it. A backslash continues the token
       (escaped slash, or a backslash path separator) except before
       a quote, which is the string's own escape. */
    var tokenEnd = hostEnd
    while (tokenEnd < raw.length) {
        val ch = raw[tokenEnd]
        if (ch.isWhitespace() || ch == '"' || ch == '\'' || ch == '<' || ch == '>' ||
            ch == '(' || ch == ')' || ch == '[' || ch == ']' || ch == '{' || ch == '}' ||
            ch == '|' || ch == '^' || ch == '`' ||
            ch == '＂' || ch == '＇' || ch == '＜' || ch == '＞' ||
            ch == '（' || ch == '）' || ch == '［' || ch == '］' ||
            ch == '｛' || ch == '｝' || ch == '｜' || ch == '＾' || ch == '｀'
        ) {
            break
        }
        if (ch == ',' || ch == '，') {
            val following = raw.getOrNull(tokenEnd + 1)
            if (following == null || following.isWhitespace() || following == '"' ||
                following == '\'' || following == '}' || following == ']' ||
                following == '＂' || following == '＇' ||
                following == '｝' || following == '］'
            ) {
                break
            }
        }
        if (ch == '\\') {
            val following = raw.getOrNull(tokenEnd + 1)
            if (following == null || following == '"' || following == '＂') break
            tokenEnd += 2
            continue
        }
        tokenEnd++
    }

    /* googlevideo.com:pass@evil.example / googlevideo.com%2f@evil:
       an '@' (in any encoding) before the first path/query/fragment
       delimiter (likewise encoded) means this was userinfo for
       another host, not the authority. */
    var scan = hostEnd
    while (scan < tokenEnd) {
        val unit = decodeHostUnitAt(raw, scan) ?: break
        if (unit.second == '/' || unit.second == '\\' ||
            unit.second == '?' || unit.second == '#'
        ) {
            break
        }
        if (unit.second == '@') return null
        scan += unit.first
    }

    fun tokenTailContains(chars: String): Boolean {
        var tail = hostEnd
        while (tail < tokenEnd) {
            val unit = decodeHostUnitAt(raw, tail) ?: break
            if (unit.second in chars) return true
            tail += unit.first
        }
        return false
    }
    val hasQuery = tokenTailContains("?#;")

    /* Userinfo in front of the host belongs to the URL span.
       Reviewer B6: ignored units directly before the host
       (https://\u200bgooglevideo.com/...?sig, user@\u200bgooglevideo,
       a literal/encoded tab or control there) are dropped inside a
       host, so strip them at prefixEnd before looking for the '@',
       the separators or the scheme colon; otherwise they break the
       authority context and the signed URL escapes the scrub. This
       cannot promote evil\u200bgooglevideo.com to a googlevideo
       host: the label-start check above already rejected a letter,
       hyphen or underscore in front of the ignored run. */
    var prefixEnd = skipIgnoredHostCharsBackward(raw, hostStart)
    val atLength = atUnitLengthEndingAt(raw, prefixEnd)
    if (atLength > 0) {
        var userinfoStart = prefixEnd - atLength
        while (userinfoStart > 0) {
            if (separatorUnitEndingAt(raw, userinfoStart).first > 0) break
            val unit = decodeHostUnitEndingAt(raw, userinfoStart) ?: break
            if (unit.second.isWhitespace() || unit.second == '"' ||
                unit.second == '\'' || unit.second == '<' || unit.second == '>' ||
                unit.second == '/' || unit.second == '\\' ||
                unit.second == '?' || unit.second == '#' ||
                unit.second == '[' || unit.second == ']' ||
                unit.second == '{' || unit.second == '}' ||
                unit.second == ',' || unit.second == ';' ||
                unit.second == '(' || unit.second == ')'
            ) {
                break
            }
            userinfoStart -= unit.first
        }
        prefixEnd = userinfoStart
    }

    /* Authority context before the host (or its userinfo): count
       separator units and an optional scheme colon. Ignored units
       between separator units (https:/\u200b/googlevideo.com) are
       stripped before each unit is read, for the same reason as at
       prefixEnd above; a single path separator in front of them
       (youtube.com/\u200bgooglevideo.com) still counts as one. */
    var separatorStart = prefixEnd
    var separatorCount = 0
    var firstSeparatorIsBackslash = false
    while (true) {
        val stripped = skipIgnoredHostCharsBackward(raw, separatorStart)
        val (unitLength, isBackslash) = separatorUnitEndingAt(raw, stripped)
        if (unitLength == 0) break
        if (separatorCount == 0) firstSeparatorIsBackslash = isBackslash
        separatorCount++
        separatorStart = stripped - unitLength
    }
    /* Ignored units between the scheme colon and the separators
       (https:\u200b//googlevideo.com, https:\u200b/googlevideo.com)
       must not hide the colon either, or the single-separator form
       reads as a path segment of another host. */
    val contextEnd = skipIgnoredHostCharsBackward(raw, separatorStart)

    fun schemeStart(end: Int): Int {
        var start = end
        while (start > 0) {
            val unit = decodeHostUnitEndingAt(raw, start) ?: break
            if (unit.second.isLetterOrDigit() || unit.second == '+' ||
                unit.second == '-' || unit.second == '.'
            ) {
                start -= unit.first
            } else {
                break
            }
        }
        return start
    }

    if (separatorCount >= 2 || (separatorCount == 1 &&
            colonUnitLengthEndingAt(raw, contextEnd) > 0)
    ) {
        /* scheme://host, //host, scheme:/host, https:\\host, and
           their escaped/percent-encoded/fullwidth spellings. */
        val colonLength = colonUnitLengthEndingAt(raw, contextEnd)
        if (colonLength == 0) return separatorStart to tokenEnd
        return schemeStart(contextEnd - colonLength) to tokenEnd
    }
    if (separatorCount == 1) {
        /* A single '/' is a path segment of another host
           (youtube.com/googlevideo.com/...): leave it. A single
           backslash is not valid JSON string content, so a
           backslash-led googlevideo URL in corrupt raw is treated
           as a URL and scrubbed when it carries a query. */
        return if (firstSeparatorIsBackslash && hasQuery) {
            separatorStart to tokenEnd
        } else {
            null
        }
    }

    /* No separators: scheme:host, or a schemeless host at a value
       boundary. Both need a path/query tail so a bare host mention
       in a title or an email-like value is preserved; the schemeless
       form needs a query, which is where the signature lives. */
    val colonLength = colonUnitLengthEndingAt(raw, prefixEnd)
    if (colonLength > 0) {
        if (!tokenTailContains("/\\?#;")) return null
        return schemeStart(prefixEnd - colonLength) to tokenEnd
    }
    if (!hasQuery) return null
    if (prefixEnd == 0) return prefixEnd to tokenEnd
    val previous = decodeHostUnitEndingAt(raw, prefixEnd)?.second
    val atValueBoundary = previous != null && (previous.isWhitespace() ||
        previous == '"' || previous == '\'' || previous == '(' ||
        previous == '[' || previous == '{' || previous == ',' ||
        previous == ';' || previous == '=' || previous == '<' ||
        previous == '>' || previous == '&' || previous == '?' ||
        previous == '#' || previous == '|' || previous == '!' ||
        previous == '.')
    return if (atValueBoundary) prefixEnd to tokenEnd else null
}

/* Sanitize the url field of every entry copied verbatim from a stored
   fav_list, so a legacy signed URL is not re-persisted by a toggle
   that merely carries the other entries over. Non-object entries are
   dropped instead of throwing on copy. */
internal fun sanitizedFavoriteEntries(
    array: org.json.JSONArray,
    excludeIndex: Int = -1
): org.json.JSONArray {
    val next = org.json.JSONArray()
    for (index in 0 until array.length()) {
        if (index == excludeIndex) continue
        val entry = array.optJSONObject(index) ?: continue
        val id = entry.optString("id")
        entry.put("url", sanitizedPersistedTrackUrl(entry.optString("url"), id))
        next.put(entry)
    }
    return next
}

private object WidgetRenderer {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateLock = Any()
    /* Serializes full renders and per-second partial updates: both parcel
       the shared progress bitmap (below), so it must not be redrawn while a
       previous update is still being marshalled to the launcher. */
    private val renderLock = Any()
    @Volatile private var artworkLoadedFor: String? = null
    @Volatile private var artworkLoadInProgressFor: String? = null
    @Volatile private var artworkJob: Job? = null
    /* Batch 4: bumped by clearCachedState() under stateLock. An
       artwork load captures it before fetching and rechecks it
       under the same lock before filling the cache, so a load
       cancelled by logout/account switch -- Coil's blocking
       execute may still return a bitmap -- can never resurrect
       the previous account's artwork into the cleared cache. */
    @Volatile private var artworkGeneration = 0L
    @Volatile private var cachedArtworkBitmap: Bitmap? = null
    @Volatile private var cachedSourceBitmap: Bitmap? = null
    @Volatile private var cachedLargeArtKey: String? = null
    @Volatile private var cachedLargeArtBitmap: Bitmap? = null
    /* Which layout each large-provider widget currently uses. Widgets
       placed before 4.2.2 may still sit at the old 2x2 size; those get
       the compact layout until resized, instead of a squashed large
       layout with clipped controls. Updated on every full render so
       the per-second ticker can pick the same layout without an
       options IPC per tick. */
    private val largeUsesCompactLayout = mutableMapOf<Int, Boolean>()

    /* Finding 29 / run-3 #26: the widget providers are exported, so any
       app can send APPWIDGET_UPDATE broadcasts. External updates are
       coalesced to at most one check per interval (with one trailing
       check so the last state still lands) and never force a render:
       updateInternal renders only when the signature -- playback state,
       manager-derived placed widget IDs, and each widget's options --
       actually changed, so a forged broadcast loop cannot re-render
       every widget (artwork parcels included) once a second. A newly
       placed widget changes the ID set and a resize changes the
       options, so both still render on the provider callback; in-app
       updates use updateNow below. */
    private const val EXTERNAL_UPDATE_MIN_INTERVAL_MS = 1_000L
    /* Efficiency #14: a track change fires several player callbacks in the
       service and the ViewModel, each asking for a full widget render.
       In-app full updates are throttled leading+trailing: the first renders
       immediately, the rest of the burst coalesces into one trailing render
       with the final state. */
    private const val FULL_UPDATE_MIN_INTERVAL_MS = 250L
    /* Efficiency #1: widget IDs are cached instead of two
       getAppWidgetIds IPCs per ticker second (four counting the service's
       has-widgets check). IDs are derived only from AppWidgetManager
       (run-2 #29): provider callbacks merely invalidate the cache, since
       the providers are exported and callback IDs are attacker-supplied.
       The TTL is a safety net for changes made while this process was
       dead. */
    private const val WIDGET_IDS_TTL_MS = 60_000L
    /* Bound on IDs rendered per provider, so even a manager list far
       beyond any real home screen cannot make a render/tick loop over
       unbounded IPCs. */
    private const val MAX_WIDGET_IDS_PER_PROVIDER = 128
    private const val ARTWORK_RETRY_BASE_MS = 5_000L
    private const val ARTWORK_RETRY_MAX_MS = 300_000L
    @Volatile private var lastExternalUpdateMs = 0L
    @Volatile private var pendingExternalUpdateJob: Job? = null
    @Volatile private var lastFullUpdateMs = 0L
    @Volatile private var pendingFullUpdateJob: Job? = null
    @Volatile private var lastRenderedSignature: String? = null
    private var cachedCompactIds: IntArray? = null
    private var cachedSquareIds: IntArray? = null
    private var cachedWidgetIdsAtMs = 0L
    /* One hairline bitmap reused across ticks and shared by every compact
       widget, instead of a fresh 640x28 (72KiB) allocation per widget per
       second. Only touched under renderLock; RemoteViews parceling copies
       the pixels during updateAppWidget, so redrawing it on the next tick
       cannot corrupt what the launcher already received. */
    private var cachedProgressBitmap: Bitmap? = null
    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(64, 255, 255, 255)
    }
    private val progressFilledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val progressKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    @Volatile private var artworkFailureTrackId: String? = null
    @Volatile private var artworkFailureCount = 0
    @Volatile private var artworkNextRetryMs = 0L

    fun update(context: Context) {
        val appContext = context.applicationContext
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = synchronized(stateLock) {
            val elapsed = now - lastExternalUpdateMs
            when {
                elapsed >= EXTERNAL_UPDATE_MIN_INTERVAL_MS -> {
                    lastExternalUpdateMs = now
                    0L
                }
                pendingExternalUpdateJob?.isActive == true -> -1L
                else -> EXTERNAL_UPDATE_MIN_INTERVAL_MS - elapsed
            }
        }
        when {
            /* Run-3 #26: never force from a provider broadcast; the
               signature/placed-ID/options dedupe in updateInternal
               decides whether anything renders. */
            waitMs == 0L -> updateNow(appContext)
            waitMs > 0L -> {
                synchronized(stateLock) {
                    if (pendingExternalUpdateJob?.isActive != true) {
                        pendingExternalUpdateJob = scope.launch {
                            delay(waitMs)
                            synchronized(stateLock) {
                                lastExternalUpdateMs = android.os.SystemClock.elapsedRealtime()
                                pendingExternalUpdateJob = null
                            }
                            updateNow(appContext)
                        }
                    }
                }
            }
            /* else: a trailing update is already scheduled; drop this one */
        }
    }

    /* In-app full update. Leading+trailing throttle (see
       FULL_UPDATE_MIN_INTERVAL_MS): bursts from player callbacks render
       once immediately and once with the settled state, instead of once
       per callback. force is only for genuine in-app actions that must
       render even if the signature is unchanged (the widget volume
       buttons, whose receiver is not exported); provider broadcasts go
       through update() above and never force (run-3 #26) -- a placed or
       resized widget still renders because the placed IDs/options are
       part of the signature. */
    fun updateNow(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (force) {
            synchronized(stateLock) {
                pendingFullUpdateJob?.cancel()
                pendingFullUpdateJob = null
                lastFullUpdateMs = android.os.SystemClock.elapsedRealtime()
            }
            renderNow(appContext, force = true)
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = synchronized(stateLock) {
            val elapsed = now - lastFullUpdateMs
            when {
                lastFullUpdateMs == 0L || elapsed >= FULL_UPDATE_MIN_INTERVAL_MS -> {
                    lastFullUpdateMs = now
                    0L
                }
                pendingFullUpdateJob?.isActive == true -> -1L
                else -> FULL_UPDATE_MIN_INTERVAL_MS - elapsed
            }
        }
        when {
            waitMs == 0L -> renderNow(appContext, force = false)
            waitMs > 0L -> {
                synchronized(stateLock) {
                    if (pendingFullUpdateJob?.isActive != true) {
                        pendingFullUpdateJob = scope.launch(Dispatchers.IO) {
                            delay(waitMs)
                            synchronized(stateLock) {
                                lastFullUpdateMs = android.os.SystemClock.elapsedRealtime()
                                pendingFullUpdateJob = null
                            }
                            renderNow(appContext, force = false)
                        }
                    }
                }
            }
            /* else: a trailing render is already scheduled and will read
               the latest persisted state; drop this one */
        }
    }

    private fun renderNow(context: Context, force: Boolean) {
        synchronized(renderLock) {
            try {
                updateInternal(context, force)
            } catch (_: Exception) {}
        }
    }

    /* Cached widget IDs (see WIDGET_IDS_TTL_MS). Returns copies so callers
       cannot mutate the cache. */
    private fun widgetIds(context: Context): Pair<IntArray, IntArray> {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            val compact = cachedCompactIds
            val square = cachedSquareIds
            if (compact != null && square != null && now - cachedWidgetIdsAtMs < WIDGET_IDS_TTL_MS) {
                return compact.copyOf() to square.copyOf()
            }
        }
        val manager = AppWidgetManager.getInstance(context)
        /* The manager is the only source of truth for widget IDs
           (run-2 #29); callback-supplied IDs never enter the cache. */
        val compact = manager.getAppWidgetIds(ComponentName(context, KuroCompactWidgetProvider::class.java))
            .take(MAX_WIDGET_IDS_PER_PROVIDER).toIntArray()
        val square = manager.getAppWidgetIds(ComponentName(context, KuroSquareWidgetProvider::class.java))
            .take(MAX_WIDGET_IDS_PER_PROVIDER).toIntArray()
        synchronized(stateLock) {
            cachedCompactIds = compact
            cachedSquareIds = square
            cachedWidgetIdsAtMs = now
            /* Evict layout choices for widgets that no longer exist, so
               the map stays bounded by the real square widgets. */
            largeUsesCompactLayout.keys.retainAll(square.toSet())
        }
        return compact.copyOf() to square.copyOf()
    }

    fun hasWidgets(context: Context): Boolean {
        val (compactIds, squareIds) = widgetIds(context)
        return compactIds.isNotEmpty() || squareIds.isNotEmpty()
    }

    /* Run-2 #29: the providers are exported, so any app can send
       APPWIDGET_UPDATE / APPWIDGET_DELETED broadcasts with arbitrary
       appWidgetIds. Callback IDs are therefore never merged into (or
       removed from) the render cache and never re-stamp its TTL: a
       callback only invalidates the cache, and the next widgetIds()
       re-derives the real IDs from AppWidgetManager. That keeps the
       cache bounded by actually-placed widgets no matter how many
       fake IDs a broadcast carries, and a forged deletion cannot stop
       real widgets updating. The coalesced signature check that follows
       a callback pays the two manager IPCs at most once per interval,
       and renders only if the re-derived IDs/options or the playback
       signature changed (run-3 #26). */
    fun onWidgetsUpdated(@Suppress("UNUSED_PARAMETER") compact: Boolean, @Suppress("UNUSED_PARAMETER") ids: IntArray) {
        invalidateWidgetIdsCache()
    }

    fun onWidgetsDeleted(@Suppress("UNUSED_PARAMETER") compact: Boolean, @Suppress("UNUSED_PARAMETER") ids: IntArray) {
        invalidateWidgetIdsCache()
    }

    private fun invalidateWidgetIdsCache() {
        synchronized(stateLock) {
            cachedCompactIds = null
            cachedSquareIds = null
            cachedWidgetIdsAtMs = 0L
        }
    }

    private fun recordArtworkFailure(trackId: String) {
        synchronized(stateLock) {
            artworkFailureCount = if (artworkFailureTrackId == trackId) {
                artworkFailureCount + 1
            } else {
                artworkFailureTrackId = trackId
                1
            }
            val shift = (artworkFailureCount - 1).coerceAtMost(6)
            val backoffMs = (ARTWORK_RETRY_BASE_MS shl shift).coerceAtMost(ARTWORK_RETRY_MAX_MS)
            artworkNextRetryMs = android.os.SystemClock.elapsedRealtime() + backoffMs
        }
    }

    private fun clearArtworkFailure() {
        synchronized(stateLock) {
            artworkFailureTrackId = null
            artworkFailureCount = 0
            artworkNextRetryMs = 0L
        }
    }

    /* Logout / account switch: forget the previous account's artwork so a
       neutral widget never renders it from the in-memory cache, and cancel
       any artwork load still in flight for the old track. */
    fun clearCachedState() {
        artworkJob?.cancel()
        pendingExternalUpdateJob?.cancel()
        pendingExternalUpdateJob = null
        pendingFullUpdateJob?.cancel()
        pendingFullUpdateJob = null
        invalidateFavoriteIdsCache()
        clearArtworkFailure()
        synchronized(stateLock) {
            /* The neutral re-render after a clear must not be throttled or
               signature-deduped away. */
            artworkGeneration += 1
            lastFullUpdateMs = 0L
            lastRenderedSignature = null
            artworkLoadedFor = null
            artworkLoadInProgressFor = null
            cachedArtworkBitmap = null
            cachedSourceBitmap = null
            cachedLargeArtKey = null
            cachedLargeArtBitmap = null
        }
    }

    /* Memory trim (service onTrimMemory): drop the bitmaps that are
       pure cache -- the full source, the large-slot crop derived
       from it, and the reused progress hairline -- while keeping the
       small rounded artwork and artworkLoadedFor, so the compact
       widget keeps its cover and no reload is triggered. The large
       slot falls back to the rounded bitmap (artworkBitmapFor)
       until the next track's artwork loads. References only are
       dropped, never recycled: a RemoteViews already handed to the
       launcher may still parcel them. The progress bitmap is only
       touched under renderLock, exactly like its renders. */
    fun trimMemoryCache() {
        synchronized(stateLock) {
            cachedSourceBitmap = null
            cachedLargeArtKey = null
            cachedLargeArtBitmap = null
        }
        synchronized(renderLock) {
            cachedProgressBitmap = null
        }
    }

    private fun updateInternal(context: Context, force: Boolean) {
        val manager = AppWidgetManager.getInstance(context)
        val (compactIds, squareIds) = widgetIds(context)
        if (compactIds.isEmpty() && squareIds.isEmpty()) {
            /* Run-3 #26: no placed widgets (manager-derived, so a forged
               APPWIDGET_DELETED cannot reach this) -- forget the last
               signature so the next placed widget renders even if the
               playback state and its options match the previous one. */
            synchronized(stateLock) { lastRenderedSignature = null }
            return
        }

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
        val trackRaw = prefs.getString(KEY_TRACK, null)
        val snapshotTrack = if (storedFp != null && storedFp != currentAccountFingerprint()) {
            null
        } else {
            trackRaw?.let(::decodeTrack)
        }
        /* Batch 4: the snapshot's embedded isFavorite goes stale
           when a liked-sync (or another writer) rewrites fav_list
           without touching the widget snapshot. fav_list is the
           truth: override the flag at render time whenever it is
           readable (cachedFavoriteIds is empty, not null, for a
           stale/unknown account, so a previous account's star
           cannot survive either). The resolved flag joins the
           render signature below, so a sync that only changed
           favorites still re-renders. */
        val track = snapshotTrack?.let { snapshot ->
            val favoriteIds = cachedFavoriteIds(context)
            if (favoriteIds == null) {
                snapshot
            } else {
                snapshot.copy(isFavorite = snapshot.id in favoriteIds)
            }
        }
        synchronized(stateLock) {
            if (track != null && artworkLoadedFor != track.id) {
                cachedArtworkBitmap = null
                cachedSourceBitmap = null
                cachedLargeArtKey = null
                cachedLargeArtBitmap = null
            }
        }
        val playing = prefs.getBoolean(KEY_PLAYING, false)
        val position = prefs.getLong(KEY_POSITION, 0)
        val duration = prefs.getLong(KEY_DURATION, 0)
        val repeatMode = prefs.getInt(KEY_REPEAT_MODE, Player.REPEAT_MODE_OFF)
        /* Efficiency #14 / run-3 #26: skip a full render when nothing the
           widget shows has changed since the last one (the service and
           the ViewModel both sync on the same callbacks, and forged
           provider broadcasts must not force one either). Position only
           counts while paused: while playing the per-second partial
           update owns the progress views. The manager-derived placed
           IDs and each widget's options are part of the signature, so a
           newly placed widget or a resize renders on its provider
           callback even when the playback state is unchanged, while a
           repeated broadcast with the same IDs/options/state does not. */
        val artworkInBackoff = track != null && artworkFailureTrackId == track.id &&
            android.os.SystemClock.elapsedRealtime() < artworkNextRetryMs
        val signature = buildString {
            append(storedFp.orEmpty()).append('|')
            append(if (track != null) trackRaw.orEmpty() else "").append('|')
            append(track?.isFavorite == true).append('|')
            append(playing).append('|').append(repeatMode).append('|').append(duration).append('|')
            append(if (playing) 0L else position / 1000L).append('|')
            append(artworkLoadedFor.orEmpty()).append('|').append(artworkInBackoff).append('|')
            append((volumeFraction(context) * 100).toInt()).append('|')
            appendPlacedWidgetsSignature(this, manager, compactIds)
            append('|')
            appendPlacedWidgetsSignature(this, manager, squareIds)
        }
        if (!force && signature == lastRenderedSignature) return
        /* One hairline bitmap shared by every widget in this render. */
        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        val progressBitmap = renderHairlineProgress(fraction)
        compactIds.forEach { id ->
            render(context, manager, id, false, track, playing, position, duration, repeatMode, progressBitmap)
        }
        squareIds.forEach { id ->
            render(context, manager, id, true, track, playing, position, duration, repeatMode, progressBitmap)
        }
        lastRenderedSignature = signature
        track?.let {
            val shouldLoad = synchronized(stateLock) {
                val inBackoff = artworkFailureTrackId == it.id &&
                    android.os.SystemClock.elapsedRealtime() < artworkNextRetryMs
                if (!inBackoff && artworkLoadedFor != it.id && artworkLoadInProgressFor != it.id) {
                    artworkLoadInProgressFor = it.id
                    true
                } else {
                    false
                }
            }
            if (shouldLoad) {
                loadArtwork(context, manager, it)
            }
        }
    }

    /* Run-3 #26: the placed-widget part of the render signature -- each
       manager-derived ID with its current min/max options, so placement,
       removal, and resize all change the signature while a repeated
       provider broadcast does not. An options lookup failure signs as
       "?" (rendering then falls back to default sizes, as widgetSizeDp
       does); a later successful lookup changes the signature and
       re-renders with the real size. */
    private fun appendPlacedWidgetsSignature(
        signature: StringBuilder,
        manager: AppWidgetManager,
        ids: IntArray
    ) {
        for (id in ids) {
            signature.append(id).append(':')
            val options = try {
                manager.getAppWidgetOptions(id)
            } catch (_: Exception) {
                null
            }
            if (options == null) {
                signature.append('?')
            } else {
                signature
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0))
                    .append(',')
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0))
                    .append(',')
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0))
                    .append(',')
                    .append(options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0))
            }
            signature.append(';')
        }
    }

    private fun widgetSizeDp(manager: AppWidgetManager, id: Int, large: Boolean): Pair<Float, Float> {
        val options = try { manager.getAppWidgetOptions(id) } catch (_: Exception) { null }
        val defaultW = if (large) 340 else 340
        val defaultH = if (large) 255 else 160
        val minW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)?.takeIf { it > 0 } ?: defaultW
        val maxW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)?.takeIf { it > 0 } ?: minW
        val minH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)?.takeIf { it > 0 } ?: defaultH
        val maxH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)?.takeIf { it > 0 } ?: minH
        return ((minW + maxW) / 2f) to ((minH + maxH) / 2f)
    }

    /* Large layout only when the widget is actually large; a legacy
       2x2 placement of the large provider falls back to the compact
       layout rather than squashing artwork and clipping controls. */
    private fun usesLargeLayout(manager: AppWidgetManager, id: Int): Boolean {
        val (widthDp, heightDp) = widgetSizeDp(manager, id, large = true)
        val large = widthDp >= 260f && heightDp >= 190f
        synchronized(stateLock) { largeUsesCompactLayout[id] = !large }
        return large
    }

    private fun volumeFraction(context: Context): Float {
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) 0f else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
        } catch (_: Exception) {
            0f
        }
    }

    /* Artwork bitmap for the fixed square compact slot or the weighted
       large slot. The large slot's aspect comes from the widget size,
       and the source is center-cropped into it, never stretched. */
    private fun artworkBitmapFor(trackId: String?, large: Boolean, manager: AppWidgetManager, id: Int): Bitmap? {
        if (trackId == null || artworkLoadedFor != trackId) return null
        if (!large) return cachedArtworkBitmap
        val source = cachedSourceBitmap ?: return cachedArtworkBitmap
        val (widthDp, heightDp) = widgetSizeDp(manager, id, large = true)
        val boxW = (widthDp - 32f) * 0.42f
        val boxH = (heightDp - 32f).coerceAtLeast(80f)
        val aspect = (boxW / boxH).coerceIn(0.45f, 1.6f)
        val bucket = (aspect * 10).toInt()
        val key = "${trackId}_$bucket"
        synchronized(stateLock) {
            val existing = cachedLargeArtBitmap
            if (cachedLargeArtKey == key && existing != null && !existing.isRecycled) return existing
        }
        val widthPx = 320
        val heightPx = (widthPx / aspect).toInt().coerceIn(200, 560)
        val bitmap = roundedBitmap(source, widthPx, heightPx, 36f)
        synchronized(stateLock) {
            cachedLargeArtKey = key
            cachedLargeArtBitmap = bitmap
        }
        return bitmap
    }

    private fun render(context: Context, manager: AppWidgetManager, id: Int, square: Boolean, track: Track?, playing: Boolean, position: Long, duration: Long, repeatMode: Int, progressBitmap: Bitmap?) {
        val large = square && usesLargeLayout(manager, id)
        val views = RemoteViews(context.packageName, if (large) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_EXPAND_PLAYER, true)
        }
        views.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        val title = track?.title?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_title)
        val artist = track?.artist?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_artist)
        views.setTextViewText(R.id.widget_title, title)
        views.setTextViewText(R.id.widget_artist, artist)
        val artwork = artworkBitmapFor(track?.id, large, manager, id)
        if (artwork != null) {
            views.setImageViewBitmap(R.id.widget_artwork, artwork)
        } else {
            views.setImageViewResource(R.id.widget_artwork, R.drawable.widget_artwork_placeholder)
        }
        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap ?: renderHairlineProgress(fraction))
        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
        if (large) {
            views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
            views.setImageViewBitmap(R.id.widget_volume_level, renderHairlineBitmap(volumeFraction(context)))
            views.setContentDescription(R.id.widget_volume_down, context.getString(R.string.widget_volume_down_desc))
            views.setContentDescription(R.id.widget_volume_up, context.getString(R.string.widget_volume_up_desc))
            setAction(context, views, R.id.widget_volume_down, KuroWidgetActionReceiver.ACTION_VOLUME_DOWN, id * 10 + 6)
            setAction(context, views, R.id.widget_volume_up, KuroWidgetActionReceiver.ACTION_VOLUME_UP, id * 10 + 7)
        } else {
            val remaining = (duration - position).coerceAtLeast(0L)
            views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
            views.setImageViewResource(
                R.id.widget_favorite,
                if (track?.isFavorite == true) R.drawable.ic_widget_star_filled else R.drawable.ic_widget_star_outline
            )
            views.setContentDescription(R.id.widget_favorite, context.getString(R.string.widget_favorite_desc))
            setAction(context, views, R.id.widget_favorite, KuroWidgetActionReceiver.ACTION_FAVORITE, id * 10 + 4)
        }
        views.setImageViewResource(R.id.widget_play, if (playing) R.drawable.ic_kuro_pause else R.drawable.ic_kuro_play)
        views.setContentDescription(R.id.widget_play, context.getString(R.string.widget_play_desc))
        views.setContentDescription(R.id.widget_previous, context.getString(R.string.widget_previous_desc))
        views.setContentDescription(R.id.widget_next, context.getString(R.string.widget_next_desc))
        val repeatRes = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
            else -> R.drawable.ic_notif_repeat_off
        }
        views.setImageViewResource(R.id.widget_repeat, repeatRes)
        views.setContentDescription(R.id.widget_repeat, context.getString(R.string.widget_repeat_desc))
        setAction(context, views, R.id.widget_play, KuroWidgetActionReceiver.ACTION_PLAY_PAUSE, id * 10 + 1)
        setAction(context, views, R.id.widget_next, KuroWidgetActionReceiver.ACTION_NEXT, id * 10 + 2)
        setAction(context, views, R.id.widget_previous, KuroWidgetActionReceiver.ACTION_PREVIOUS, id * 10 + 3)
        setAction(context, views, R.id.widget_repeat, KuroWidgetActionReceiver.ACTION_REPEAT, id * 10 + 5)
        manager.updateAppWidget(id, views)
    }

    /* Per-second ticker path: only the progress views change, so send a
       partial update instead of re-parceling the artwork and every
       control each second. Position/duration/playing come from the
       player's in-memory state (efficiency #1): no persisted snapshot is
       read or written per tick, so a process death mid-song restores the
       position from the last play/pause/seek/track-change persist. */
    fun updateProgressOnly(context: Context, positionMs: Long, durationMs: Long, playing: Boolean) {
        synchronized(renderLock) {
            try {
                val (compactIds, squareIds) = widgetIds(context)
                if (compactIds.isEmpty() && squareIds.isEmpty()) return
                val manager = AppWidgetManager.getInstance(context)
                val position = positionMs.coerceAtLeast(0L)
                val duration = durationMs.coerceAtLeast(0L)
                val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
                /* One hairline bitmap shared by every widget. */
                val progressBitmap = renderHairlineProgress(fraction)
                val remaining = (duration - position).coerceAtLeast(0L)
                compactIds.forEach { id ->
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                    views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                    views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
                    manager.partiallyUpdateAppWidget(id, views)
                }
                squareIds.forEach { id ->
                    /* After a process restart the layout-choice cache is
                       empty; resolve it once from widget options instead
                       of assuming the large layout. */
                    val known = synchronized(stateLock) { largeUsesCompactLayout[id] }
                    val compactFallback = known ?: !usesLargeLayout(manager, id)
                    if (compactFallback) {
                        val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                        views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
                        manager.partiallyUpdateAppWidget(id, views)
                    } else {
                        val views = RemoteViews(context.packageName, R.layout.widget_kuro_square)
                        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                        views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
                        manager.partiallyUpdateAppWidget(id, views)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    /* Same hairline look as the progress bar, but a fresh bitmap: the
       volume level must not share the reused progress bitmap, which the
       ticker redraws every second. Only rendered on full updates. */
    private fun renderHairlineBitmap(fraction: Float): Bitmap {
        val width = 480
        val height = 28
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val midY = height / 2f
        val knobRadius = 8f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        canvas.drawLine(startX, midY, endX, midY, progressTrackPaint)
        if (knobX > startX) {
            canvas.drawLine(startX, midY, knobX, midY, progressFilledPaint)
        }
        canvas.drawCircle(knobX, midY, knobRadius, progressKnobPaint)
        return output
    }

    private fun formatWidgetTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0) / 1000L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    /* Hairline progress, Kuro's signature indicator: a thin white line
       with a small knob over a translucent track. Rendered small
       (640x28) and only on the per-second partial update, never with
       the background bitmap. The bitmap and paints are reused across
       ticks (efficiency #1); callers must hold renderLock so the bitmap
       is never redrawn while a previous update is still being
       parcelled. */
    private fun renderHairlineProgress(fraction: Float): Bitmap {
        val width = 640
        val height = 28
        val output = cachedProgressBitmap?.takeIf { !it.isRecycled && it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { cachedProgressBitmap = it }
        output.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(output)
        val midY = height / 2f
        val knobRadius = 8f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        canvas.drawLine(startX, midY, endX, midY, progressTrackPaint)
        if (knobX > startX) {
            canvas.drawLine(startX, midY, knobX, midY, progressFilledPaint)
        }
        canvas.drawCircle(knobX, midY, knobRadius, progressKnobPaint)
        return output
    }

    private fun setAction(context: Context, views: RemoteViews, viewId: Int, action: String, requestCode: Int) {
        val intent = Intent(context, KuroWidgetActionReceiver::class.java).apply {
            this.action = COMMAND_ACTION
            putExtra("widget_command", action)
        }
        views.setOnClickPendingIntent(
            viewId,
            PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    private fun loadArtwork(context: Context, manager: AppWidgetManager, track: Track) {
        artworkJob?.cancel()
        /* Batch 4: bind this load to the artwork generation and
           to the persisted snapshot it was started for. A clear
           (logout/account switch) bumps the generation and wipes
           the snapshot; either signal makes this load stale.
           The old check failed open on a null persisted id --
           exactly the state a clear leaves behind -- so a load
           cancelled by the clear could still fill the cache and
           partially update widgets with the old account's art. */
        val generation = artworkGeneration
        fun isCurrent(): Boolean =
            generation == artworkGeneration &&
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_TRACK, null)?.let(::decodeTrack)?.id == track.id
        fun finishInProgress() {
            synchronized(stateLock) {
                if (generation == artworkGeneration &&
                    artworkLoadInProgressFor == track.id
                ) {
                    artworkLoadInProgressFor = null
                }
            }
        }
        artworkJob = scope.launch(Dispatchers.IO) {
            try {
                val localThumb = com.ayashii.kuro.data.offline.OfflineMusicManager.getInstance(context).getLocalThumbnailUri(track.id)
                /* Findings 47/48: only allowlisted https artwork hosts or
                   this app's own offline thumbnail file, decoded at a
                   bounded 256px instead of the source dimensions. */
                val artworkUrl = ArtworkUrls.sanitizedArtworkUrl(localThumb, context.filesDir)
                    ?: ArtworkUrls.sanitizedArtworkUrl(track.thumbnailUrlForDisplay(256), context.filesDir)
                if (artworkUrl == null) {
                    if (generation == artworkGeneration) {
                        recordArtworkFailure(track.id)
                    }
                    finishInProgress()
                    return@launch
                }
                val request = ImageRequest.Builder(context)
                    .data(artworkUrl)
                    .size(256, 256)
                    .allowHardware(false)
                    .build()
                val result = Coil.imageLoader(context).execute(request) as? SuccessResult
                val bitmap = (result?.drawable as? BitmapDrawable)?.bitmap
                if (bitmap == null || bitmap.width > 1024 || bitmap.height > 1024) {
                    if (generation == artworkGeneration) {
                        recordArtworkFailure(track.id)
                    }
                    finishInProgress()
                    return@launch
                }
                /* Fail closed: a missing snapshot (cleared) or a
                   different track means this bitmap is not the
                   widget's current artwork anymore. */
                if (!isCurrent()) {
                    finishInProgress()
                    return@launch
                }
                val rounded = roundedBitmap(bitmap, 192, 192, 38f)
                /* Recheck the generation under stateLock, the same
                   lock clearCachedState bumps it under, so the
                   cache fill is atomic against the clear. */
                val cached = synchronized(stateLock) {
                    if (generation != artworkGeneration) {
                        false
                    } else {
                        cachedArtworkBitmap = rounded
                        cachedSourceBitmap = bitmap
                        cachedLargeArtKey = null
                        cachedLargeArtBitmap = null
                        artworkLoadedFor = track.id
                        true
                    }
                }
                if (!cached || !isCurrent()) {
                    finishInProgress()
                    return@launch
                }
                clearArtworkFailure()
                val (compactIds, squareIds) = widgetIds(context)
                compactIds.forEach { id ->
                    if (!isCurrent()) return@forEach
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(R.id.widget_artwork, rounded)
                    manager.partiallyUpdateAppWidget(id, views)
                }
                squareIds.forEach { id ->
                    if (!isCurrent()) return@forEach
                    val large = usesLargeLayout(manager, id)
                    val views = RemoteViews(context.packageName, if (large) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(
                        R.id.widget_artwork,
                        artworkBitmapFor(track.id, large, manager, id) ?: rounded
                    )
                    manager.partiallyUpdateAppWidget(id, views)
                }
                finishInProgress()
            } catch (e: CancellationException) {
                /* A newer load owns artworkLoadInProgressFor now;
                   clearing it here could admit a duplicate load. */
                throw e
            } catch (_: Exception) {
                if (generation == artworkGeneration) {
                    recordArtworkFailure(track.id)
                }
                finishInProgress()
            }
        }
    }
    /* Center-crop the source into a rounded-rect bitmap of the exact
       slot size, so artwork is cropped, never stretched. */
    private fun roundedBitmap(source: Bitmap, width: Int, height: Int, radius: Float): Bitmap {
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val shader = android.graphics.BitmapShader(source, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
        val scale = maxOf(width.toFloat() / source.width, height.toFloat() / source.height)
        val dx = (width.toFloat() - source.width * scale) * 0.5f
        val dy = (height.toFloat() - source.height * scale) * 0.5f
        val matrix = android.graphics.Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radius, radius, paint)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(38, 255, 255, 255)
        }
        canvas.drawRoundRect(
            RectF(0.75f, 0.75f, width - 0.75f, height - 0.75f),
            (radius - 0.75f).coerceAtLeast(0f),
            (radius - 0.75f).coerceAtLeast(0f),
            borderPaint
        )
        return output
    }
}

class KuroCompactWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetRenderer.onWidgetsUpdated(compact = true, ids)
        WidgetRenderer.update(context)
    }
    override fun onDeleted(context: Context, ids: IntArray) = WidgetRenderer.onWidgetsDeleted(compact = true, ids)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: android.os.Bundle) {
        WidgetRenderer.onWidgetsUpdated(compact = true, intArrayOf(id))
        WidgetRenderer.update(context)
    }
}

class KuroSquareWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetRenderer.onWidgetsUpdated(compact = false, ids)
        WidgetRenderer.update(context)
    }
    override fun onDeleted(context: Context, ids: IntArray) = WidgetRenderer.onWidgetsDeleted(compact = false, ids)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: android.os.Bundle) {
        WidgetRenderer.onWidgetsUpdated(compact = false, intArrayOf(id))
        WidgetRenderer.update(context)
    }
}

class KuroWidgetActionReceiver : android.content.BroadcastReceiver() {
    companion object {
        private const val TAG = "KuroWidgetReceiver"
        const val ACTION_PLAY_PAUSE = "com.ayashii.kuro.widget.PLAY_PAUSE"
        const val ACTION_NEXT = "com.ayashii.kuro.widget.NEXT"
        const val ACTION_PREVIOUS = "com.ayashii.kuro.widget.PREVIOUS"
        const val ACTION_FAVORITE = "com.ayashii.kuro.widget.FAVORITE"
        const val ACTION_REPEAT = "com.ayashii.kuro.widget.REPEAT"
        const val ACTION_VOLUME_DOWN = "com.ayashii.kuro.widget.VOLUME_DOWN"
        const val ACTION_VOLUME_UP = "com.ayashii.kuro.widget.VOLUME_UP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("widget_command") ?: intent.action
        if (command == null) return

        val appContext = context.applicationContext
        /* Volume buttons act on the system music stream directly; no
           playback controller needed, and they work while paused. */
        if (command == ACTION_VOLUME_DOWN || command == ACTION_VOLUME_UP) {
            try {
                val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audio.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (command == ACTION_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    0
                )
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Widget volume command failed: ${e.message}")
            }
            WidgetRenderer.updateNow(appContext, force = true)
            return
        }
        /* Batch 4: a transport tap must start the service, not
           merely bind to it. From a dead process the old
           bind-only path let controller.play() kick off an
           async restore/resolve, then released the controller
           350 ms later; unbinding the only client destroyed
           the service and cancelled the restore mid-resolve,
           so the widget play silently never sounded. Starting
           foreground first (a widget tap is an Android 12+
           background-FGS exemption: user interaction with a
           widget) makes the service started+foreground -- the
           service answers with its placeholder notification
           until Media3's media notification replaces it -- so
           it survives the receiver finishing and the restore
           can complete. The intent carries no transport
           command the service would execute; the command still
           goes through the authenticated controller below.
           Favorite/repeat do not start playback and do not
           start the service. If the start is refused anyway
           (OEM restriction), fall through to the old bind-only
           path rather than dropping the tap. */
        if (command == ACTION_PLAY_PAUSE ||
            command == ACTION_NEXT ||
            command == ACTION_PREVIOUS
        ) {
            runCatching {
                androidx.core.content.ContextCompat.startForegroundService(
                    appContext,
                    Intent(appContext, PlaybackService::class.java).apply {
                        action = PlaybackService.ACTION_PLAY_CURRENT
                    }
                )
            }.onFailure {
                android.util.Log.w(
                    TAG,
                    "Widget foreground start refused: ${it.javaClass.simpleName}"
                )
            }
        }
        val pendingResult = goAsync()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun finishOnce() {
            if (!finished.compareAndSet(false, true)) return
            try {
                WidgetRenderer.updateNow(appContext)
            } catch (_: Exception) {}
            try {
                pendingResult.finish()
            } catch (_: Exception) {}
        }

        val future = try {
            val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
            MediaController.Builder(appContext, token).buildAsync()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Unable to build MediaController: ${e.message}")
            finishOnce()
            return
        }

        /* Cold bind on a low-end device (process start, service
           onCreate, session connect) can exceed the old 2.5 s
           budget and silently drop the tap; the service is
           already started foreground above, so waiting longer
           here only holds the broadcast result, bounded well
           inside the goAsync window. */
        handler.postDelayed({
            try {
                MediaController.releaseFuture(future)
            } catch (_: Exception) {}
            finishOnce()
        }, 8000L)

        future.addListener({
            try {
                val controller = future.get()
                when (command) {
                    ACTION_PLAY_PAUSE -> {
                        if (controller.playWhenReady) controller.pause() else controller.play()
                    }
                    ACTION_NEXT -> {
                        if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)) {
                            controller.seekToNextMediaItem()
                        } else {
                            controller.seekToNext()
                        }
                    }
                    ACTION_PREVIOUS -> {
                        if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)) {
                            controller.seekToPreviousMediaItem()
                        } else {
                            controller.seekToPrevious()
                        }
                    }
                    ACTION_FAVORITE -> toggleFavorite(appContext, controller)
                    ACTION_REPEAT -> {
                        controller.sendCustomCommand(
                            SessionCommand(PlaybackService.CUSTOM_ACTION_REPEAT, Bundle.EMPTY),
                            Bundle.EMPTY
                        )
                    }
                }
                persist(appContext, controller)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Widget command '$command' failed: ${e.message}")
            } finally {
                handler.postDelayed({
                    handler.removeCallbacksAndMessages(null)
                    try {
                        MediaController.releaseFuture(future)
                    } catch (_: Exception) {}
                    finishOnce()
                }, 350L)
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(appContext))
    }

    private fun toggleFavorite(context: Context, controller: MediaController) {
        /* Bind the whole toggle (local read/write and the deferred
           remote write) to the account session that was current when
           the user tapped, not whichever account is current later. */
        val generation = runCatching {
            com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        /* Run-3 #48: an unavailable fingerprint (AuthManager not
           initialized / failed) is "unknown", not "anonymous".
           Fail closed without reading, deleting or rewriting
           fav_list: treating unknown as a logged-out session could
           drop a still-logged-in account's favorites as stale, or
           retag them as anonymous. A known-anonymous session
           (fingerprint null, state known) toggles as before. */
        val fingerprintState = currentAccountFingerprintState()
        if (generation == null || !fingerprintState.isKnown) return
        val fingerprint = fingerprintState.fingerprint
        val persisted = loadPersistedTrack(context)
        val metadata = controller.currentMediaItem?.mediaMetadata
        val id = controller.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() } ?: persisted?.id ?: return
        val prefs = context.getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)
        /* The whole read-modify-write runs under FavoritesStoreLock,
           the lock the ViewModel's logout clear and favorites writer
           also hold. The generation/fingerprint recheck inside the
           lock is therefore atomic against that clear: this toggle
           either lands before the clear (which removes it) or sees
           the new session and writes nothing -- it can no longer
           apply() the previous account's list after the clear. */
        val isNowLiked = synchronized(FavoritesStoreLock.lock) {
            if (!isSessionCurrent(generation, fingerprint)) return
            /* Run-2 #30: a stale fav_list tagged with a previous
               account's fingerprint is deleted and treated as empty,
               never imported into (and retagged as) this account's
               favorites. */
            val array = readFavoritesArray(prefs)
            val match = (0 until array.length()).firstOrNull { array.optJSONObject(it)?.optString("id") == id }
            val liked = match == null
            val next = if (match != null) {
                sanitizedFavoriteEntries(array, excludeIndex = match)
            } else {
                org.json.JSONArray().apply {
                    put(org.json.JSONObject().apply {
                        put("id", id)
                        /* Never localConfiguration.uri: that is the
                           resolved signed stream URL. Source extra,
                           persisted source URL, else the watch URL
                           derived from the mediaId (or empty). L2: a
                           legacy snapshot's signed googlevideo URL is
                           likewise dropped by the sanitizer. */
                        put("url", sanitizedPersistedTrackUrl(
                            metadata?.extras?.getString(WIDGET_SOURCE_URL_KEY)
                                ?.takeIf { it.isNotBlank() }
                                ?: persisted?.url?.takeIf { it.isNotBlank() },
                            id
                        ))
                        put("title", metadata?.title?.toString() ?: persisted?.title.orEmpty())
                        put("artist", metadata?.artist?.toString() ?: persisted?.artist.orEmpty())
                        put("thumbnailUrl", metadata?.artworkUri?.toString() ?: persisted?.thumbnailUrl.orEmpty())
                        put("durationSeconds", (controller.duration.takeIf { it > 0 }?.div(1000L)) ?: persisted?.durationSeconds ?: 0L)
                    })
                    val carried = sanitizedFavoriteEntries(array)
                    for (index in 0 until carried.length()) {
                        put(carried.getJSONObject(index))
                    }
                }
            }
            /* Recheck immediately before the write, still under the
               lock, so a switch during preparation cannot land this
               account's toggle (and fingerprint) in the next one. */
            if (!isSessionCurrent(generation, fingerprint)) return
            prefs.edit().putString("fav_list", next.toString())
                .putString("fav_account_fp", fingerprint.orEmpty()).apply()
            invalidateFavoriteIdsCache()
            liked
        }
        if (persisted != null && persisted.id == id) {
            /* Under WidgetStateStoreLock, re-reading the snapshot:
               if the account clear wiped it (or a newer track
               replaced it) since the toggle started, writing the
               captured track back would resurrect it. */
            synchronized(WidgetStateStoreLock.lock) {
                val widgetPrefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val currentTrack = widgetPrefs.getString(KEY_TRACK, null)
                    ?.let(::decodeTrack)
                if (currentTrack?.id == id) {
                    widgetPrefs.edit()
                        .putString(
                            KEY_TRACK,
                            encodeTrack(currentTrack.copy(isFavorite = isNowLiked))
                        )
                        .apply()
                }
            }
        }
        context.sendBroadcast(Intent(WIDGET_FAVORITES_CHANGED).setPackage(context.packageName))
        WidgetRenderer.scope.launch(Dispatchers.IO) {
            MusicRepository.getInstance(context)
                .setTrackLikeStatus(id, isLiked = isNowLiked, expectedGeneration = generation)
        }
    }
}

internal fun persist(context: Context, controller: Player) {
    /* Bind this snapshot to the session current before anything is read
       from the controller: generation first, then fingerprint. A logout
       or account switch after this capture moves the generation, and
       the recheck under WidgetStateStoreLock below then drops the whole
       editor instead of applying the previous account's track,
       fingerprint, position, playing and repeat state after the clear
       wiped them. */
    val generation = runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance()
            .currentAccountGeneration()
    }.getOrNull()
    val fingerprintState = currentAccountFingerprintState()
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val item = controller.currentMediaItem
    val metadata = item?.mediaMetadata
    /* ExoPlayer duration is TIME_UNSET until the timeline is ready, which
       used to persist 0 and pin widget progress at empty even though the
       track metadata already knows the duration. Fall back to that. */
    val metadataDurationMs = metadata?.extras?.getLong("duration_ms", 0L) ?: 0L
    val durationMs = controller.duration.takeIf { it > 0 }
        ?: metadataDurationMs.takeIf { it > 0 }
        ?: 0L
    val editor = prefs.edit()
    /* Run-3 #48: while the account fingerprint is unknown, do not
       (re)tag the snapshot -- writing an empty fingerprint would
       retag a possibly logged-in account's track as anonymous. The
       playback fields below then land only if the session recheck
       passes with a known fingerprint; with no capturable generation
       nothing is written at all. */
    if (item != null && metadata != null && fingerprintState.isKnown) {
        val track = Track(
            id = item.mediaId,
            /* Never localConfiguration.uri (signed stream URL) in the
               persisted widget snapshot; watch URL from the mediaId
               instead when the source extra is absent. */
            url = sanitizedPersistedTrackUrl(
                metadata.extras?.getString(WIDGET_SOURCE_URL_KEY)
                    ?.takeIf { it.isNotBlank() },
                item.mediaId
            ),
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            thumbnailUrl = metadata.artworkUri?.toString().orEmpty(),
            durationSeconds = durationMs / 1000L,
            isFavorite = isFavorite(context, item.mediaId)
        )
        editor.putString(KEY_TRACK, encodeTrack(track))
            .putString(KEY_ACCOUNT_FP, fingerprintState.fingerprint.orEmpty())
    }
    val positionMs = controller.currentPosition.coerceAtLeast(0)
    editor.putBoolean(KEY_PLAYING, controller.playWhenReady)
        .putLong(KEY_POSITION, if (durationMs > 0) positionMs.coerceAtMost(durationMs) else positionMs)
        .putLong(KEY_DURATION, durationMs)
        .putInt(KEY_REPEAT_MODE, PlayerQueueManager.repeatMode.value)
    /* Run-3 #46: land the write under the same lock the account clear
       holds, so it cannot interleave with that clear, and recheck the
       captured generation/fingerprint inside that lock immediately
       before apply(): the lock alone only serialized the write, it did
       not stop an editor built for the previous account from landing
       after the clear. The editor was built above (isFavorite reads
       favorites prefs under their own lock) so no lock nesting is
       introduced. */
    synchronized(WidgetStateStoreLock.lock) {
        if (isSessionCurrent(generation, fingerprintState.fingerprint)) {
            editor.apply()
        }
    }
    invalidatePersistedTrackPresenceCache()
}

internal fun hasKuroWidgets(context: Context): Boolean = WidgetRenderer.hasWidgets(context)

/* Efficiency #8: the favorite ID set is parsed once and cached, instead
   of re-parsing the whole fav_list JSON on every track transition,
   notification layout build, and widget persist. The cache is keyed by
   the raw fav_list string: SharedPreferences replaces that string object
   on every write (ViewModel, widget, or notification toggle), so any
   favorites change invalidates it automatically; toggle sites also call
   invalidateFavoriteIdsCache() explicitly. Returns null when there is no
   stored list or it is unreadable, so callers can fall back to the
   track's own isFavorite flag. */
private val favoriteIdsLock = Any()
private var cachedFavoriteRaw: String? = null
private var cachedFavoriteIdSet: Set<String>? = null
private var favoriteIdsCached = false

internal fun invalidateFavoriteIdsCache() {
    synchronized(favoriteIdsLock) {
        cachedFavoriteRaw = null
        cachedFavoriteIdSet = null
        favoriteIdsCached = false
    }
}

/* Run-3 #48: the account fingerprint with its availability kept
   distinct. A known null fingerprint means a genuinely anonymous /
   logged-out session; an unknown state means AuthManager could not
   be reached at all (not initialized, or its stored-session load
   failed), so the real session may still be logged in. Destructive
   or rewriting favorites paths must fail closed on unknown --
   hide the list, never delete or retag it -- instead of treating
   unknown as anonymous. */
private class AccountFingerprintState(
    val isKnown: Boolean,
    val fingerprint: String?
)

private fun currentAccountFingerprintState(): AccountFingerprintState =
    runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance()
            .currentAccountFingerprint()
    }.fold(
        onSuccess = { AccountFingerprintState(isKnown = true, fingerprint = it) },
        onFailure = { AccountFingerprintState(isKnown = false, fingerprint = null) }
    )

/* Whether the session a write was bound to (favorite toggle, widget
   persist) is still the current one. Generation is authoritative; the
   fingerprint must also still match. Run-3 #48: a write whose
   generation could not be captured, or whose fingerprint is now
   unknown, is never current -- fail closed instead of treating
   unknown as the anonymous session it may not be. Callers recheck
   this under the relevant store lock immediately before writing. */
private fun isSessionCurrent(generation: Long?, fingerprint: String?): Boolean {
    if (generation == null) return false
    val state = currentAccountFingerprintState()
    if (!state.isKnown || state.fingerprint != fingerprint) return false
    return runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance()
            .isCurrentAccountGeneration(generation)
    }.getOrDefault(false)
}

/* Run-2 #30: favorites tagged with a different (or since logged-out)
   account's fingerprint are not this session's to display, merge, or
   retag, mirroring MusicViewModel.loadStoredFavorites. A mismatched
   list is deleted before it can be read or rewritten; untagged rows
   are anonymous/local favorites and stay. Run-3 #48: when the
   current fingerprint is unknown, nothing is deleted -- the caller
   hides the list (UNKNOWN) and the stored favorites survive until
   the auth state is known again. */
private enum class StaleFavoritesCheck {
    CURRENT,
    DROPPED_STALE,
    UNKNOWN
}

private fun dropStaleFavorites(
    prefs: android.content.SharedPreferences
): StaleFavoritesCheck {
    /* Under the shared favorites lock, comparing against the
       fingerprint current at removal time -- never one captured
       earlier. A caller bound to a previous account therefore
       cannot delete the next account's freshly written list; it can
       only drop a list that is stale for the session current now. */
    return synchronized(FavoritesStoreLock.lock) {
        val state = currentAccountFingerprintState()
        if (!state.isKnown) {
            StaleFavoritesCheck.UNKNOWN
        } else {
            val storedFp = prefs.getString("fav_account_fp", null)
                ?.takeIf { it.isNotBlank() }
            if (storedFp == null || storedFp == state.fingerprint) {
                StaleFavoritesCheck.CURRENT
            } else {
                prefs.edit().remove("fav_list").remove("fav_account_fp").commit()
                invalidateFavoriteIdsCache()
                StaleFavoritesCheck.DROPPED_STALE
            }
        }
    }
}

private fun readFavoritesArray(
    prefs: android.content.SharedPreferences
): org.json.JSONArray {
    /* DROPPED_STALE: list is gone. UNKNOWN (#48): hide it without
       deleting or rewriting fav_list. Either way, empty here. */
    if (dropStaleFavorites(prefs) != StaleFavoritesCheck.CURRENT) {
        return org.json.JSONArray()
    }
    /* L7: guarded parse; corrupt/over-budget fails closed to empty. */
    return parsePersistedTrackArray(prefs.getString("fav_list", "[]"))
        ?: org.json.JSONArray()
}

internal fun cachedFavoriteIds(context: Context): Set<String>? {
    val prefs = context.getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)
    /* Run-2 #30: never expose a previous account's favorite IDs (the
       notification and widget star read through here). Empty set, not
       null, so callers do not fall back to a stale track flag.
       Run-3 #48: UNKNOWN likewise hides the IDs, but the stored
       list is left untouched until the auth state is known. */
    if (dropStaleFavorites(prefs) != StaleFavoritesCheck.CURRENT) {
        return emptySet()
    }
    val raw = prefs.getString("fav_list", null)
    synchronized(favoriteIdsLock) {
        if (favoriteIdsCached && (raw === cachedFavoriteRaw || raw == cachedFavoriteRaw)) {
            return cachedFavoriteIdSet
        }
    }
    /* L7: guarded parse; corrupt/over-budget stays null so callers
       fall back to the track's own flag, as before. */
    val parsed: Set<String>? = raw?.let {
        parsePersistedTrackArray(it)?.let { array ->
            val ids = HashSet<String>(array.length())
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.optString("id")?.takeIf(String::isNotBlank)?.let(ids::add)
            }
            ids
        }
    }
    synchronized(favoriteIdsLock) {
        cachedFavoriteRaw = raw
        cachedFavoriteIdSet = parsed
        favoriteIdsCached = true
    }
    return parsed
}

private fun isFavorite(context: Context, id: String): Boolean =
    cachedFavoriteIds(context)?.contains(id) == true

private fun encodeTrack(track: Track) = org.json.JSONObject().apply {
    /* L2: the snapshot never stores a signed googlevideo URL. */
    put("id", track.id); put("url", sanitizedPersistedTrackUrl(track.url, track.id))
    put("title", track.title); put("artist", track.artist)
    put("thumbnailUrl", track.thumbnailUrl); put("durationSeconds", track.durationSeconds); put("isFavorite", track.isFavorite)
}.toString()

/* L7: the persisted snapshot is parsed on widget render and service
   start; guard depth/node count (a legitimate snapshot is one flat
   object, ~15 nodes) and catch StackOverflowError so a corrupt value
   drops to null instead of crash-looping. L2: a legacy snapshot's
   signed googlevideo URL is replaced by the watch URL on load, so it
   is never copied into fav_list or re-persisted. */
private fun decodeTrack(raw: String): Track? {
    if (raw.isBlank() ||
        JsonGuard.exceeds(raw, MAX_PERSISTED_TRACK_JSON_DEPTH, MAX_WIDGET_SNAPSHOT_JSON_NODES)
    ) {
        return null
    }
    return try {
        val data = org.json.JSONObject(raw)
        val id = data.getString("id")
        Track(id, sanitizedPersistedTrackUrl(data.optString("url"), id), data.optString("title"), data.optString("artist"), data.optString("thumbnailUrl"), data.optLong("durationSeconds"), isFavorite = data.optBoolean("isFavorite"))
    } catch (_: Exception) {
        null
    } catch (_: StackOverflowError) {
        null
    }
}

private const val MAX_WIDGET_SNAPSHOT_JSON_NODES = 1_024

/* In-app updates (playback state, logout) render immediately; only the
   exported providers' broadcasts go through the coalescing update(). */
fun updateKuroWidgets(context: Context) = WidgetRenderer.updateNow(context)

/* Per-second progress refresh from the playback ticker: partial update of
   the progress views only, from in-memory player state, so neither the
   artwork background nor a persisted snapshot is involved. */
fun updateKuroWidgetProgress(context: Context, positionMs: Long, durationMs: Long, playing: Boolean) =
    WidgetRenderer.updateProgressOnly(context, positionMs, durationMs, playing)

internal fun currentAccountFingerprint(): String? = runCatching {
    com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountFingerprint()
}.getOrNull()

/* Logout / account switch: wipe the persisted widget track and refresh all
   widgets to their neutral placeholder state. Run-3 #46: the clear
   holds WidgetStateStoreLock, the same lock off-main widget writers
   hold across their generation recheck + write, so a stale snapshot
   cannot land after this clear. Returns false when the clear could not
   be committed even after one retry: the in-memory state is gone and
   the render guards hide the snapshot from other accounts, but the
   stored copy could reappear if the same account signs back in, so
   the failure is logged and reported instead of silently claimed. */
fun clearKuroWidgetState(context: Context): Boolean {
    val cleared = synchronized(WidgetStateStoreLock.lock) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        runCatching { prefs.edit().clear().commit() }.getOrDefault(false) ||
            runCatching { prefs.edit().clear().commit() }.getOrDefault(false)
    }
    if (!cleared) {
        android.util.Log.e(
            "KuroWidget",
            "Widget state could not be cleared on logout/account switch"
        )
    }
    invalidatePersistedTrackPresenceCache()
    WidgetRenderer.clearCachedState()
    updateKuroWidgets(context)
    return cleared
}

/* Service onTrimMemory entry point; see WidgetRenderer.trimMemoryCache. */
internal fun trimKuroWidgetMemoryCache() = WidgetRenderer.trimMemoryCache()

/* Cached existence of the persisted widget snapshot, for the
   playback service's isCommandAvailable: controllers poll that on
   every state change, and answering it with loadPersistedTrack
   re-parsed the snapshot JSON and re-hashed the account
   fingerprint per call. The answer is computed once and reused
   while its inputs are provably unchanged:
   - the raw snapshot and stored fingerprint strings are the same
     objects SharedPreferences handed out last time (any write --
     persist(), clearKuroWidgetState(), the ViewModel's direct
     snapshot write, a favorite toggle rewriting the snapshot --
     replaces the string object), and
   - the signed-in account object is the same instance (login,
     logout, switch, profile refresh and cookie merges all replace
     it, and the fingerprint is a pure function of its cookie, so
     same instance means same fingerprint).
   persist() and clearKuroWidgetState() also invalidate explicitly.
   When the auth manager is unreachable the account is unknown, so
   nothing is cached and the answer is computed directly, as
   before. */
private val persistedTrackPresenceLock = Any()
private var cachedPresenceRaw: String? = null
private var cachedPresenceStoredFp: String? = null
private var cachedPresenceAccount: Any? = null
private var cachedPersistedTrackPresence: Boolean? = null

internal fun invalidatePersistedTrackPresenceCache() {
    synchronized(persistedTrackPresenceLock) {
        cachedPresenceRaw = null
        cachedPresenceStoredFp = null
        cachedPresenceAccount = null
        cachedPersistedTrackPresence = null
    }
}

internal fun hasPersistedTrack(context: Context): Boolean {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val raw = prefs.getString(KEY_TRACK, null)
    val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)
    val account: Any? = try {
        com.ayashii.kuro.data.auth.AuthManager.getInstance().authState.value
    } catch (_: Throwable) {
        return loadPersistedTrack(context) != null
    }
    synchronized(persistedTrackPresenceLock) {
        val cached = cachedPersistedTrackPresence
        if (cached != null &&
            raw === cachedPresenceRaw &&
            storedFp === cachedPresenceStoredFp &&
            account === cachedPresenceAccount
        ) {
            return cached
        }
    }
    val present = loadPersistedTrack(context) != null
    synchronized(persistedTrackPresenceLock) {
        cachedPresenceRaw = raw
        cachedPresenceStoredFp = storedFp
        cachedPresenceAccount = account
        cachedPersistedTrackPresence = present
    }
    return present
}

fun loadPersistedTrack(context: Context): Track? {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    /* A track persisted under a different (or since logged-out) account is
       not this session's to restore or act on. Untagged legacy rows are
       still returned; the logout/switch clear removes them going forward. */
    val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
    if (storedFp != null && storedFp != currentAccountFingerprint()) return null
    return prefs.getString(KEY_TRACK, null)?.let(::decodeTrack)
}
