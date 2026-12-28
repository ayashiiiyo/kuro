package com.ayashii.kuro.data.remote

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/* Central allowlists for every place a URL arrives from somewhere less
   trusted than a hardcoded constant: InnerTube/player responses, extractor
   stream info, the login WebView, profile payloads, update metadata.

   Rules that matter:
   - Scheme must be https. Plain http never carries credentials and never
     supplies media/avatar content.
   - Host matching is exact-or-subdomain on the parsed host, never a
     substring check, so "music.youtube.com.evil.example" and
     "https://music.youtube.com@evil.example" do not pass.
   - Session cookies go only to youtube.com / google.com hosts. In
     particular googlevideo.com (signed stream URLs) never receives the
     session cookie. */
object TrustedHosts {

    private fun hostMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    fun isAuthHost(host: String?): Boolean {
        val h = host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.') ?: return false
        return hostMatches(h, "youtube.com") || hostMatches(h, "google.com")
    }

    fun isYouTubeHost(host: String?): Boolean {
        val h = host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.') ?: return false
        return hostMatches(h, "youtube.com")
    }

    fun isAuthUrl(url: HttpUrl): Boolean =
        url.scheme == "https" && isAuthHost(url.host)

    fun isAuthUrl(url: String?): Boolean {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
        return isAuthUrl(parsed)
    }

    /* Direct InnerTube/auth API calls and every redirect hop they may
       follow (run-3 #34/#36): strict https shape (port 443, no
       userinfo) on a youtube.com/google.com host. Anonymous requests
       get the same list as credentialed ones, so a compromised
       endpoint cannot bounce either kind to a cleartext, private or
       arbitrary host. */
    fun isInnerTubeUrl(url: HttpUrl): Boolean =
        url.hasStrictHttpsShape() && isAuthHost(url.host)

    /* Thumbnail existence probe (maxresdefault HEAD): strict https on
       a ytimg.com host only, initial URL and every redirect hop. */
    fun isThumbnailProbeUrl(url: HttpUrl): Boolean =
        url.hasStrictHttpsShape() &&
            hostMatches(url.host.lowercase(java.util.Locale.ROOT).trimEnd('.'), "ytimg.com")

    /* Playback-tracking pings come from the player response body, so they
       get the narrowest list: https on a youtube.com host only. */
    fun isTrackingUrl(url: String?): Boolean {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "https" && isYouTubeHost(parsed.host)
    }

    /* Resolved audio/video stream URLs. Real YouTube streams are served
       from *.googlevideo.com; youtube.com hosts are kept as a fallback for
       manifest-style URLs the extractor may return. */
    fun isStreamUrl(url: String?): Boolean {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https") return false
        val host = parsed.host.lowercase(java.util.Locale.ROOT).trimEnd('.')
        return hostMatches(host, "googlevideo.com") || hostMatches(host, "youtube.com")
    }

    /* Account avatars are only ever served from Google's user-content
       hosts. Anything else is dropped instead of being handed to the image
       loader, which would fetch it from the device. */
    fun isAvatarUrl(url: String?): Boolean {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
        if (parsed.scheme != "https") return false
        val host = parsed.host.lowercase(java.util.Locale.ROOT).trimEnd('.')
        return hostMatches(host, "googleusercontent.com") || hostMatches(host, "ggpht.com")
    }

    /* Musixmatch mobile API. The request URL carries the anonymous user
       token as a query parameter, so this is the narrowest possible list:
       https on the exact API host only, no subdomains. */
    fun isMusixmatchUrl(url: HttpUrl): Boolean =
        url.scheme == "https" &&
            url.port == 443 &&
            url.host.lowercase(java.util.Locale.ROOT).trimEnd('.') == "apic-appmobile.musixmatch.com"

    fun isMusixmatchUrl(url: String?): Boolean {
        val parsed = url?.trim()?.toHttpUrlOrNull() ?: return false
        return isMusixmatchUrl(parsed)
    }
}
