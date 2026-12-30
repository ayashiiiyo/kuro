package com.ayashii.kuro.ui.theme

import com.ayashii.kuro.data.model.Track

/**
 * Tiga bucket ukuran artwork untuk seluruh UI (audit efisiensi #17).
 *
 * Sebelumnya slot yang mirip meminta varian 120/144/160/192/256/512/768,
 * jadi artwork yang sama diunduh dan di-cache Coil berkali-kali dalam
 * ukuran berbeda. Sekarang hanya ada tiga varian server:
 *
 * - [SMALL] 160px: baris list, mini player, tile, avatar (slot <= 72dp).
 * - [MEDIUM] 320px: kartu persegi ~144dp dan collage besar.
 * - [LARGE] 640px: artwork FullPlayer, hero playlist, kartu lebar.
 *
 * Di HP low-end (density ~2) bucket ini masih >= 2x ukuran slotnya;
 * di layar density tinggi artwork besar bisa sedikit lebih lembut
 * dibanding varian 768 lama, ditukar dengan cache yang jauh lebih
 * sering hit dan unduhan yang lebih kecil.
 */
enum class ArtworkBucket(val pixels: Int) {
    SMALL(160),
    MEDIUM(320),
    LARGE(640)
}

private val ARTWORK_WH_REGEX = Regex("=w\\d+-h\\d+[^&?]*")
private val ARTWORK_S_REGEX = Regex("=s\\d+[^&?]*")
private val ARTWORK_TRAILING_PARAM_REGEX = Regex("=[^=&?]*$")

/**
 * URL artwork lagu untuk [bucket]. Untuk ytimg, slot kecil memakai
 * `mqdefault` (320x180) alih-alih `hqdefault` (480x360) yang selalu
 * dipakai [Track.thumbnailUrlForDisplay]; mqdefault aman karena selalu
 * tersedia untuk video yang punya hqdefault, dan tinggi 180px masih
 * cukup untuk crop persegi slot <= 72dp. Bucket lebih besar tetap
 * hqdefault (mqdefault akan ter-upscale).
 */
fun Track.artworkUrl(bucket: ArtworkBucket): String {
    val sized = thumbnailUrlForDisplay(bucket.pixels)
    /* maxresdefault (1280x720) tidak boleh bocor ke slot kecil/sedang:
       SMALL -> mqdefault, MEDIUM -> hqdefault, LARGE tetap maxres. */
    return when (bucket) {
        ArtworkBucket.SMALL -> sized
            .replace("/maxresdefault.jpg", "/mqdefault.jpg")
            .replace("/maxresdefault.webp", "/mqdefault.webp")
            .replace("/hqdefault.jpg", "/mqdefault.jpg")
            .replace("/hqdefault.webp", "/mqdefault.webp")
        ArtworkBucket.MEDIUM -> sized
            .replace("/maxresdefault.jpg", "/hqdefault.jpg")
            .replace("/maxresdefault.webp", "/hqdefault.webp")
        ArtworkBucket.LARGE -> sized
    }
}

/**
 * Varian [bucket] dari URL artwork mentah (hero playlist, avatar section)
 * yang tidak melewati [Track.thumbnailUrlForDisplay]. Hanya host
 * googleusercontent/ggpht (parameter ukuran `=w..-h..` / `=s..`) dan
 * ytimg yang ditulis ulang; URL lain (termasuk file offline) dikembalikan
 * apa adanya. Pemanggil tetap wajib memvalidasi URL lebih dulu
 * (ArtworkUrls) sebelum memuatnya.
 */
fun String?.artworkUrl(bucket: ArtworkBucket): String? {
    val url = this?.trim().orEmpty()
    if (url.isEmpty()) return this
    /* Run-3 finding 45: normalize like the validator
       (ArtworkUrls.isAllowedRemoteArtworkHost) -- a trailing-dot host
       must still match the suffix checks, and any #fragment is
       stripped before rewriting so the size parameter is not
       appended inside the fragment (which OkHttp never sends,
       defeating downsizing). Non-Google/ytimg URLs keep returning
       exactly as given. */
    val host = try {
        java.net.URI(url).host?.lowercase(java.util.Locale.ROOT)?.removeSuffix(".").orEmpty()
    } catch (_: Exception) {
        ""
    }
    val noFragment = url.substringBefore('#')
    if (host == "ytimg.com" || host.endsWith(".ytimg.com")) {
        return when (bucket) {
            ArtworkBucket.SMALL -> noFragment
                .replace("/maxresdefault.jpg", "/mqdefault.jpg")
                .replace("/maxresdefault.webp", "/mqdefault.webp")
                .replace("/hqdefault.jpg", "/mqdefault.jpg")
                .replace("/hqdefault.webp", "/mqdefault.webp")
            ArtworkBucket.MEDIUM -> noFragment
                .replace("/maxresdefault.jpg", "/hqdefault.jpg")
                .replace("/maxresdefault.webp", "/mqdefault.webp")
            ArtworkBucket.LARGE -> noFragment
        }
    }
    val isGoogleHost = host == "googleusercontent.com" || host.endsWith(".googleusercontent.com") ||
        host == "ggpht.com" || host.endsWith(".ggpht.com")
    if (!isGoogleHost) return url

    val queryIdx = noFragment.indexOf('?')
    val pathPart = if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
    val queryPart = if (queryIdx >= 0) noFragment.substring(queryIdx) else ""
    val sizeParam = "=w${bucket.pixels}-h${bucket.pixels}-l90-rj"
    val resizedPath = when {
        pathPart.contains(ARTWORK_WH_REGEX) -> pathPart.replace(ARTWORK_WH_REGEX, sizeParam)
        pathPart.contains(ARTWORK_S_REGEX) -> pathPart.replace(ARTWORK_S_REGEX, sizeParam)
        pathPart.contains("=") -> pathPart.replace(ARTWORK_TRAILING_PARAM_REGEX, sizeParam)
        else -> "$pathPart$sizeParam"
    }
    return resizedPath + queryPart
}
