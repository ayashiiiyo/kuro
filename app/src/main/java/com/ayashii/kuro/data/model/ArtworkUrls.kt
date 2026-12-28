package com.ayashii.kuro.data.model

import java.io.File
import java.net.URI

/**
 * Single validation point for artwork/avatar URLs before they reach Coil
 * (security audit findings 38, 42, 43, 45, 47, 48).
 *
 * Every remote artwork/avatar source in the codebase is YouTube/Google:
 * track thumbnails come from YouTube Music / NewPipe responses
 * (googleusercontent.com, ytimg.com), channel and account avatars from
 * ggpht.com / googleusercontent.com. LRCLIB is only used for lyrics text
 * and never supplies a cover URL, and no other cover provider exists, so
 * the allowlist below covers all legitimate remote artwork. The trade-off
 * is deliberate: a future non-Google cover source must be added here
 * explicitly instead of being fetched silently.
 *
 * The only legitimate local artwork is the offline thumbnail this app
 * itself downloaded into filesDir/offline_thumbs (see
 * OfflineMusicManager.getLocalThumbnailUri). Arbitrary file:// and all
 * content:// values are rejected, so remote metadata cannot point the
 * image loader at local files or content providers.
 */
object ArtworkUrls {

    private val ALLOWED_REMOTE_HOST_SUFFIXES = listOf(
        "googleusercontent.com",
        "ytimg.com",
        "ggpht.com"
    )

    private val OFFLINE_THUMB_NAME = Regex("[A-Za-z0-9._-]+\\.jpg")

    /** True only for https artwork hosts this app actually loads from. */
    fun isAllowedRemoteArtworkHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(java.util.Locale.ROOT)?.removeSuffix(".") ?: return false
        if (normalized.isEmpty()) return false
        return ALLOWED_REMOTE_HOST_SUFFIXES.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    /**
     * Returns [raw] unchanged (protocol-relative URLs upgraded to https)
     * when it is an https URL on an allowlisted artwork host, else null.
     * Rejects other schemes, userinfo, non-standard ports and IP-literal /
     * private / loopback hosts (none of them can match the allowlist).
     * Redirect targets are re-checked by the image loader's network
     * interceptor in KuroApp, since validation here only sees the first URL.
     */
    fun sanitizedRemoteArtworkUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val candidate = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
        val uri = try {
            URI(candidate)
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.userInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        if (!isAllowedRemoteArtworkHost(uri.host)) return null
        return candidate
    }

    /**
     * Remote artwork, or this app's own offline thumbnail file.
     *
     * When [localFilesDir] is known (service/widget), the file must live
     * directly under filesDir/offline_thumbs. Without a context (model/UI
     * layer) only the app-private path shape
     * ".../files/offline_thumbs/<name>.jpg" is accepted; that directory is
     * inside the app sandbox, so a remote-supplied path matching it can at
     * most reference a thumbnail this app already downloaded.
     */
    fun sanitizedArtworkUrl(raw: String?, localFilesDir: File? = null): String? {
        sanitizedRemoteArtworkUrl(raw)?.let { return it }
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        if (!uri.scheme.equals("file", ignoreCase = true)) return null
        val host = uri.host
        if (!host.isNullOrEmpty() && !host.equals("localhost", ignoreCase = true)) return null
        if (uri.query != null || uri.fragment != null) return null
        // URI.path is percent-decoded, so encoded traversal (%2e%2e, %2f)
        // shows up here as literal segments and is rejected below.
        val path = uri.path ?: return null
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size < 3) return null
        if (segments.any { it == "." || it == ".." }) return null
        val fileName = segments.last()
        if (!OFFLINE_THUMB_NAME.matches(fileName) || fileName.contains("..")) return null
        if (segments[segments.size - 2] != "offline_thumbs") return null
        if (localFilesDir != null) {
            val expectedDir = File(localFilesDir, "offline_thumbs")
            val actualDir = File(path).parentFile ?: return null
            val matches = try {
                actualDir.canonicalFile == expectedDir.canonicalFile
            } catch (_: Exception) {
                false
            }
            if (!matches) return null
        } else if (segments[segments.size - 3] != "files") {
            return null
        }
        return trimmed
    }
}
