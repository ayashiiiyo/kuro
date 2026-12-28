package com.ayashii.kuro.data.model

import androidx.compose.runtime.Immutable

private val THUMB_WH_REGEX = Regex("=w\\d+-h\\d+[^&?]*")
private val THUMB_WH_CHECK_REGEX = Regex("=w\\d+-h\\d+")
private val THUMB_S_REGEX = Regex("=s\\d+[^&?]*")
private val THUMB_S_CHECK_REGEX = Regex("=s\\d+")
private val THUMB_EQ_REGEX = Regex("=[^=]*$")

@Immutable
data class Track(
    val id: String,
    val url: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String,
    val durationSeconds: Long = 0,
    val streamUrl: String? = null,
    val mimeType: String? = null,
    val isFavorite: Boolean = false,
    val browseId: String? = null,
    val playlistId: String? = null,
    /* Channel/artist browse id (UC.../MPLAUC...) captured from the
       artist run of a song row. Kept apart from browseId so a song
       never reads as an artist profile; used to synthesize an
       Artists-tab entry when the filtered artist search is empty
       for a small artist who plainly has songs (user feedback:
       searching the playing artist under Artists showed empty). */
    val artistBrowseId: String? = null
) {
    val isCollection: Boolean
        get() {
            if (isArtistProfile) return false
            val b = browseId.orEmpty()
            val p = playlistId.orEmpty()
            if (b.startsWith("VL") || b.startsWith("PL") || b.startsWith("MPRE") || b.startsWith("OLAK") || b.startsWith("FEmusic_")) {
                return true
            }
            if (p.startsWith("RDCLAK") || p.startsWith("RDTMAK") || p.startsWith("RDAMPL") || p.startsWith("PL") || p.startsWith("OLAK") || p.startsWith("VL")) {
                return true
            }
            return durationSeconds <= 0L && (b.isNotBlank() || (p.isNotBlank() && !p.startsWith("RDAMVM")))
        }

    val isArtistProfile: Boolean
        get() {
            val b = browseId.orEmpty()
            return b.startsWith("UC") || b.startsWith("MPLAUC")
        }

    val highResThumbnailUrl: String
        get() {
            /* Findings 42/43: only allowlisted https artwork hosts and this
               app's own offline thumbnail file may reach the image loader.
               Anything else (file/content from remote metadata, arbitrary
               hosts, LAN/loopback) renders as no artwork. */
            val u = ArtworkUrls.sanitizedArtworkUrl(thumbnailUrl) ?: return ""
            /* Run-3 findings 9/45: mirror ArtworkUrls host
               normalization (trailing dot) and strip any #fragment
               before rewriting, otherwise the size parameter lands
               inside the fragment (never sent) or resizing is skipped
               entirely and small slots fetch the full-size original.
               ggpht uses the same =w..-h.. sizing as
               googleusercontent (as ArtworkSizes already assumes). */
            val host = try {
                java.net.URI(u).host?.lowercase(java.util.Locale.ROOT)?.removeSuffix(".").orEmpty()
            } catch (_: Exception) {
                ""
            }
            val noFragment = u.substringBefore('#')
            val isGoogleHost = host == "googleusercontent.com" ||
                host.endsWith(".googleusercontent.com") ||
                host == "ggpht.com" || host.endsWith(".ggpht.com")
            if (isGoogleHost) {
                val queryIdx = noFragment.indexOf('?')
                val pathPart = if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
                val queryPart = if (queryIdx >= 0) noFragment.substring(queryIdx) else ""
                val resizedPath = if (pathPart.contains(THUMB_WH_CHECK_REGEX)) {
                    pathPart.replace(THUMB_WH_REGEX, "=w1080-h1080-l90-rj")
                } else if (pathPart.contains(THUMB_S_CHECK_REGEX)) {
                    pathPart.replace(THUMB_S_REGEX, "=w1080-h1080-l90-rj")
                } else if (pathPart.contains("=")) {
                    pathPart.replace(THUMB_EQ_REGEX, "=w1080-h1080-l90-rj")
                } else {
                    "$pathPart=w1080-h1080-l90-rj"
                }
                return resizedPath + queryPart
            }
            if (host == "ytimg.com" || host.endsWith(".ytimg.com")) {
                return noFragment
                    .replace("/default.jpg", "/hqdefault.jpg")
                    .replace("/default.webp", "/hqdefault.webp")
                    .replace("/mqdefault.jpg", "/hqdefault.jpg")
                    .replace("/mqdefault.webp", "/hqdefault.webp")
            }
            return u
        }

    /** Returns a server-sized artwork URL for small UI slots to avoid downloading full artwork. */
    fun thumbnailUrlForDisplay(maxPixels: Int): String {
        val boundedSize = maxPixels.coerceIn(96, 1080)
        val highRes = highResThumbnailUrl
        /* Run-3 finding 9: same ggpht/fragment/trailing-dot-aware
           normalization as ArtworkSizes.artworkUrl. highResThumbnailUrl
           already normalizes google/ggpht URLs to =w1080-h1080, but
           downsizing must not silently depend on that: rewrite any
           =w..-h.. / =s.. / trailing parameter, or append one. */
        val noFragment = highRes.substringBefore('#')
        val host = try {
            java.net.URI(noFragment).host?.lowercase(java.util.Locale.ROOT)?.removeSuffix(".").orEmpty()
        } catch (_: Exception) {
            ""
        }
        val isGoogleHost = host == "googleusercontent.com" ||
            host.endsWith(".googleusercontent.com") ||
            host == "ggpht.com" || host.endsWith(".ggpht.com")
        if (!isGoogleHost) return highRes
        val queryIdx = noFragment.indexOf('?')
        val pathPart = if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
        val queryPart = if (queryIdx >= 0) noFragment.substring(queryIdx) else ""
        val sizeParam = "=w$boundedSize-h$boundedSize-l90-rj"
        val resizedPath = when {
            pathPart.contains(THUMB_WH_CHECK_REGEX) ->
                pathPart.replace(THUMB_WH_REGEX, sizeParam)
            pathPart.contains(THUMB_S_CHECK_REGEX) ->
                pathPart.replace(THUMB_S_REGEX, sizeParam)
            pathPart.contains("=") -> pathPart.replace(THUMB_EQ_REGEX, sizeParam)
            else -> "$pathPart$sizeParam"
        }
        return resizedPath + queryPart
    }

    val formattedDuration: String
        get() {
            if (durationSeconds <= 0) return "--:--"
            val minutes = durationSeconds / 60
            val seconds = durationSeconds % 60
            return String.format("%02d:%02d", minutes, seconds)
        }
}

enum class HomeSectionType {
    COMPACT_COLUMNS,
    SPOTLIGHT_HERO,
    SPEED_DIAL,
    SIMILAR_TO,
    WIDE_CARDS,
    SQUARE_CAROUSEL
}

@Immutable
data class HomeSection(
    val title: String,
    val subtitle: String = "",
    val tracks: List<Track>,
    val layoutType: HomeSectionType = HomeSectionType.SQUARE_CAROUSEL,
    val headerAvatarUrl: String? = null,
    val browseId: String? = null
)

@Immutable
data class PlaylistBrowseDetails(
    val title: String,
    val subtitle: String,
    val description: String = "",
    val thumbnailUrl: String = "",
    val tracks: List<Track> = emptyList(),
    val browseId: String? = null,
    val playlistId: String? = null
)

@Immutable
data class YtmComment(
    val id: String,
    val authorName: String,
    val authorAvatarUrl: String,
    val publishedTimeText: String,
    val text: String,
    val likeCountText: String = "",
    val isHearted: Boolean = false
)

@Immutable
data class CommentsResult(
    val comments: List<YtmComment> = emptyList(),
    val commentCountText: String = "",
    val createCommentParams: String? = null
)
