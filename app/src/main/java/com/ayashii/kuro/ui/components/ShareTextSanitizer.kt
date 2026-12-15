package com.ayashii.kuro.ui.components

import com.ayashii.kuro.data.model.Track

/* Shared share-text sanitization (audit run-3 #25/#40/#44).
   Remote title/artist/playlist text is placed in an ACTION_SEND message
   under the user's identity, and receiving apps linkify URL-like tokens.
   So shared fields must not carry their own links: strip scheme URLs,
   www. hosts, bare domains with ANY TLD (not an allowlist), IP-literal
   links and e-mail-shaped tokens, plus bidi/control/format characters
   that could disguise the real content, then cap the length. The one
   legitimate link is rebuilt canonically from a validated id, never
   taken from a stored/remote Track.url. Only the shared text is
   sanitized; displayed titles are untouched. Normal titles without
   link-like tokens pass through unchanged apart from whitespace
   collapsing and the length cap. */

private val SHARE_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{6,20}$")
private val SHARE_PLAYLIST_ID_REGEX = Regex("^[A-Za-z0-9_-]{2,128}$")
private val SHARE_CHANNEL_ID_REGEX = Regex("^UC[A-Za-z0-9_-]{10,64}$")

/* Order matters: scheme/www forms first so their whole token goes, then
   bracketed IPv6, then bare domains (any alphabetic TLD of 2+ letters,
   optional userinfo/port/path/query/fragment), then IPv4 literals.
   The TLD must not be followed by a letter/digit/hyphen, so version or
   file-like text such as "4.3.1" or "song.mp3" is not stripped, and a
   dot followed by a space ("feat. Someone", "Vol. 2") never matches. */
private val SHARE_LINK_REGEX = Regex(
    """(?i)(?:[a-z][a-z0-9+.-]*://\S+""" +
        """|(?:mailto|tel|sms|javascript|data|file|content|intent|market|blob):\S+""" +
        """|www\.\S+""" +
        """|\[[0-9a-f:]+\](?::\d+)?(?:/\S*)?""" +
        """|(?:[^\s@]+@)?(?:[\p{L}\p{M}\p{N}_-]+[.．])+\p{L}{2,}""" +
        """(?![\p{L}\p{N}-])(?::\d+)?(?:[/?#]\S*)?""" +
        """|\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?(?:[/?#]\S*)?)"""
)

private val SHARE_WHITESPACE_REGEX = Regex("\\s+")

/* Bound the work before regex stripping: a stored title from old data
   is not length-capped at this layer, and anything past the final cap
   is discarded anyway. */
private const val MAX_SHARE_INPUT_CHARS = 2_000

internal fun sanitizeShareText(raw: String, maxLength: Int, fallback: String): String {
    val bounded = raw.take(MAX_SHARE_INPUT_CHARS)
    val withoutControls = buildString(bounded.length) {
        for (ch in bounded) {
            when {
                ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                ch.isISOControl() ||
                    ch == '\u00AD' || // soft hyphen
                    ch == '\u061C' || // arabic letter mark
                    ch == '\u180E' || // mongolian vowel separator
                    ch in '\u200B'..'\u200F' && ch != '\u200C' && ch != '\u200D' ||
                    ch in '\u202A'..'\u202E' || // bidi embeddings/overrides
                    ch in '\u2060'..'\u2069' || // word joiner, bidi isolates
                    ch in '\u206A'..'\u206F' || // deprecated format chars
                    ch == '\uFEFF' ||
                    ch in '\uFFF9'..'\uFFFB' -> Unit
                else -> append(ch)
            }
        }
    }
    /* ZWNJ/ZWJ above are kept: they are required by some scripts and by
       emoji sequences, and a domain broken up by them is not linkified
       by receiving apps either. Bidi controls are stripped BEFORE link
       stripping so a disguised domain becomes plain and is removed. */
    val withoutLinks = SHARE_LINK_REGEX.replace(withoutControls, " ")
    val collapsed = withoutLinks.replace(SHARE_WHITESPACE_REGEX, " ").trim()
    var capped = collapsed.take(maxLength).trim()
    if (capped.lastOrNull()?.isHighSurrogate() == true) {
        capped = capped.dropLast(1).trim()
    }
    return capped.ifBlank { fallback }
}

internal fun canonicalVideoShareUrl(videoId: String?): String? =
    videoId?.takeIf { SHARE_VIDEO_ID_REGEX.matches(it) }
        ?.let { "https://www.youtube.com/watch?v=$it" }

/* Accepts a bare playlist id or its VL-prefixed browse form. Callers
   passing a browseId must gate on the VL prefix themselves: other
   browse ids (MPRE album, UC channel) are not playlist list ids. */
internal fun canonicalPlaylistShareUrl(playlistId: String?): String? {
    val shareId = playlistId?.removePrefix("VL") ?: return null
    return shareId.takeIf { SHARE_PLAYLIST_ID_REGEX.matches(it) }
        ?.let { "https://music.youtube.com/playlist?list=$it" }
}

internal fun canonicalChannelShareUrl(browseId: String?): String? {
    val channelId = browseId?.removePrefix("MPLA") ?: return null
    return channelId.takeIf { SHARE_CHANNEL_ID_REGEX.matches(it) }
        ?.let { "https://music.youtube.com/channel/$it" }
}

/* Canonical share link for a track, rebuilt from validated ids only.
   A track whose own id IS its playlist/browse id is a collection or
   artist entry and shares that page; any other track shares its watch
   page. Returns null when no id validates (e.g. a crafted or legacy
   id with separators), in which case the caller must not share. */
internal fun canonicalTrackShareUrl(track: Track): String? {
    val browseId = track.browseId
    val playlistId = track.playlistId
    if (track.id == browseId || track.id == playlistId) {
        canonicalChannelShareUrl(browseId ?: track.id)?.let { return it }
        return canonicalPlaylistShareUrl(playlistId ?: browseId ?: track.id)
    }
    canonicalVideoShareUrl(track.id)?.let { return it }
    /* Collection identity carried only in the id itself. */
    if (track.id.startsWith("VL") || track.id.startsWith("PL") ||
        track.id.startsWith("RD") || track.id.startsWith("OLAK")
    ) {
        return canonicalPlaylistShareUrl(track.id)
    }
    return canonicalChannelShareUrl(track.id)
}
