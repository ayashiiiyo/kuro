package com.ayashii.kuro.data.remote

import android.content.Context
import android.os.Looper
import okhttp3.Cache
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class KuroDownloader private constructor(context: Context? = null) : Downloader() {

    /* Throttle guard for cache eviction (see clearHttpCache below).*/
    @Volatile
    private var lastCacheClearMs: Long = 0L

    fun clearHttpCache() {
        val now = android.os.SystemClock.elapsedRealtime()
        /* Skip when invoked repeatedly in a short burst (e.g. multi-cache clear).*/
        if (now - lastCacheClearMs < 2_000L) return
        lastCacheClearMs = now
        runCatching { client.cache?.evictAll() }
    }

    /* Run-2 finding 45: the extractor only ever talks to YouTube/Google
       (ServiceList.YouTube is the sole service), so every URL it hands us
       -- initial request and every redirect hop -- must be strict https
       (port 443, no userinfo) on one of these public Google hosts.
       Anything else (cleartext, LAN/loopback/link-local literals or
       names, arbitrary hosts from a compromised upstream response) is
       rejected instead of fetched from inside the user's network:
       - youtube.com / google.com: watch/music pages, InnerTube on
         www/music.youtube.com, consent/accounts/suggestqueries.
       - youtubei.googleapis.com (exact host only): InnerTube API host
         some extractor clients use; other googleapis.com hosts are not
         needed and stay blocked.
       - googlevideo.com: signed stream/manifest URLs.
       - ytimg.com / googleusercontent.com / ggpht.com: thumbnail,
         storyboard and avatar artwork the extractor may fetch.
       - youtu.be: short links, which redirect to youtube.com. */
    private fun isAllowedExtractorUrl(url: HttpUrl): Boolean {
        if (!url.hasStrictHttpsShape()) return false
        val host = url.host.lowercase().trimEnd('.')
        if (host == "youtubei.googleapis.com") return true
        return ALLOWED_EXTRACTOR_HOST_SUFFIXES.any { suffix ->
            host == suffix || host.endsWith(".$suffix")
        }
    }

    /* Body-carrying methods (InnerTube POSTs, whose payload can hold
       visitorData/account context) get the narrow list: auth hosts plus
       the exact InnerTube API host. A 307/308 redirect that tries to
       replay the body to a stream/artwork host is aborted here, and the
       base client's credential interceptor additionally aborts any hop
       carrying Cookie/Authorization/X-Goog-* off the auth allowlist. */
    private fun isAllowedExtractorBodyUrl(url: HttpUrl): Boolean {
        if (!url.hasStrictHttpsShape()) return false
        val host = url.host.lowercase().trimEnd('.')
        return host == "youtubei.googleapis.com" || TrustedHosts.isAuthHost(host)
    }

    /* Network interceptor backstop: re-validates every request that
       reaches the network. Run-3 #34 moved the primary check earlier:
       automatic redirects are off on the client below and execute()
       follows hops manually through executeWithValidatedRedirects,
       which validates each Location before issuing the next request,
       so a blocked hop is never connected to. This interceptor stays
       as defense in depth for any path that bypasses that helper. */
    private val extractorHostInterceptor = Interceptor { chain ->
        val request = chain.request()
        val url = request.url
        val hasBody = request.method == "POST" || request.method == "PUT" ||
            request.method == "PATCH"
        val allowed = if (hasBody) {
            isAllowedExtractorBodyUrl(url)
        } else {
            isAllowedExtractorUrl(url)
        }
        if (!allowed) {
            /* Host only: the full URL may carry signed parameters. */
            throw IOException("Blocked extractor request to non-allowlisted host: ${url.host}")
        }
        chain.proceed(request)
    }

    /* Volatile + swappable: an instance created cache-less via
       getInstance() before any context was available (cold-start
       service/widget race) must still gain its http_cache when
       init(context) later runs, instead of staying cache-less for
       the process lifetime. execute() captures the current client
       in a local, so a swap never disturbs in-flight calls. */
    @Volatile
    private var client: OkHttpClient = HttpClientProvider.baseClient.newBuilder()
        /* Reviewer B L6 (run-2): overall deadline per extractor call,
           covering connect, request write, server processing and the
           whole response-body read. The inherited 15 s read timeout
           only bounds the idle gap between reads, so a slow-drip
           server sending a byte just inside it could hold the calling
           thread -- and, during a batch download, one of the two
           batch permits -- effectively forever under the 32 MB body
           cap. callTimeout aborts such a call outright (the socket
           read fails), which is also the only thing that can stop an
           extractor resolution abandoned by the download deadline in
           OfflineMusicManager, since blocking extractor code ignores
           coroutine cancellation. This bounds each individual call;
           an extractor flow making several sequential calls can still
           take a multiple of it in total. Inherited by the
           ensureHttpCache rebuild (newBuilder copies timeouts). */
        .callTimeout(EXTRACTOR_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        /* Run-3 #34: no automatic redirects. execute() follows hops
           manually after validating each Location against the
           extractor allowlist, so a redirect to a blocked host is
           refused before DNS/connect/TLS instead of after it (the
           network interceptor below only runs post-connect).
           Inherited by the ensureHttpCache rebuild (newBuilder copies
           redirect settings), so this cannot be lost on swap. */
        .followRedirects(false)
        .followSslRedirects(false)
        /* Inherited by the ensureHttpCache rebuild (newBuilder copies
           interceptors), so the per-hop check cannot be lost on swap. */
        .addNetworkInterceptor(extractorHostInterceptor)
        .apply {
            context?.let { ctx ->
                val cacheDir = File(ctx.cacheDir, "http_cache")
                cache(Cache(cacheDir, 30L * 1024 * 1024))
            }
        }
        .build()

    @Volatile
    private var hasHttpCache: Boolean = context != null

    fun ensureHttpCache(context: Context) {
        if (hasHttpCache) return
        synchronized(this) {
            if (hasHttpCache) return
            val cacheDir = File(context.applicationContext.cacheDir, "http_cache")
            client = client.newBuilder()
                .cache(Cache(cacheDir, 30L * 1024 * 1024))
                .build()
            hasHttpCache = true
        }
    }

    override fun execute(request: Request): Response {
        /* execute() is a blocking network call; surface misuse on the main thread*/
        /* loudly instead of silently ANRing the app.*/
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IllegalStateException(
                "KuroDownloader.execute() called on the main thread — run it on a background dispatcher."
            )
        }
        val httpMethod = request.httpMethod()
        val url = request.url()
        val headers = request.headers()
        val dataToSend = request.dataToSend()

        val parsedUrl = url.toHttpUrlOrNull()
        /* Run-2 finding 45: reject before building the request so an
           extractor-supplied cleartext/private/arbitrary URL never reaches
           the network; the network interceptor re-checks redirect hops.
           IOException is what extractor callers already handle as a fetch
           failure. Host only in the message (URLs may be signed). */
        val hasBody = httpMethod == "POST" || httpMethod == "PUT" || httpMethod == "PATCH"
        val parsed = parsedUrl ?: throw IOException(
            "Blocked extractor request to non-allowlisted host: unparseable"
        )
        val initialAllowed = if (hasBody) {
            isAllowedExtractorBodyUrl(parsed)
        } else {
            isAllowedExtractorUrl(parsed)
        }
        if (!initialAllowed) {
            throw IOException(
                "Blocked extractor request to non-allowlisted host: ${parsed.host}"
            )
        }
        val reqBuilder = okhttp3.Request.Builder().url(parsed)
        /* Run-3 #35: set when a Cookie/Authorization header actually
           rides on this request (extractor-supplied on an auth host,
           or the liked-playlist cookie attached below). Such
           requests bypass http_cache entirely -- see the
           Cache-Control applied before the request is built. */
        var carriesCredentials = false

        headers.forEach { (name, values) ->
            /* Extractor-supplied credential headers must never ride along
               to a host outside the https youtube/google allowlist. This
               includes X-Goog-* (visitor id etc.), not just Cookie /
               Authorization; stripping here also keeps a legitimate
               stream/artwork fetch from tripping the base client's
               credential abort. */
            if ((name.equals("Cookie", ignoreCase = true) ||
                    name.equals("Authorization", ignoreCase = true) ||
                    name.startsWith("X-Goog-", ignoreCase = true)) &&
                !TrustedHosts.isAuthUrl(parsed)
            ) {
                return@forEach
            }
            if ((name.equals("Cookie", ignoreCase = true) ||
                    name.equals("Authorization", ignoreCase = true)) &&
                values.any { it.isNotBlank() }
            ) {
                carriesCredentials = true
            }
            values.forEach { value ->
                reqBuilder.addHeader(name, value)
            }
        }

        if (headers["User-Agent"] == null && headers["user-agent"] == null) {
            reqBuilder.header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:128.0) Gecko/20100101 Firefox/128.0"
            )
        }

        /*
         * Only attach user cookies to explicit liked-playlist browse calls,
         * never to /youtubei/v1/player stream extraction where cookies without poToken trigger HTTP 403 / Sabr throttling.
         * The URL is parsed and must be https on a youtube.com host with an
         * exact list=LL query parameter; a substring check would happily
         * send the session cookie to any host whose URL merely contains
         * "list=LL" somewhere.
         */
        try {
            val isLikedPlaylistCall = parsedUrl != null &&
                parsedUrl.scheme == "https" &&
                TrustedHosts.isYouTubeHost(parsedUrl.host) &&
                !parsedUrl.encodedPath.contains("/youtubei/v1/player") &&
                parsedUrl.queryParameter("list") == "LL"
            if (isLikedPlaylistCall) {
                val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
                val cookieAndGeneration = auth.cookieWithGeneration()
                if (cookieAndGeneration != null) {
                    if (headers["Cookie"] == null && headers["cookie"] == null) {
                        reqBuilder.header("Cookie", cookieAndGeneration.first)
                        auth.tagAuthGeneration(reqBuilder, cookieAndGeneration.second)
                        carriesCredentials = true
                    }
                }
            }
        } catch (_: Exception) {}

        /* Run-3 #35: a credential-bearing response (above all the
           liked-playlist GET with the session cookie) must never be
           stored in the shared http_cache, nor served from it: the
           cache is keyed by URL alone, so a stored response could be
           replayed to the next account on a shared device, and
           logout/switch eviction alone would leave a window (and
           depends on every clear path remembering). no-cache forces
           a network fetch instead of a cached replay; no-store
           keeps OkHttp from writing the response to the cache.
           Whether YouTube marks this response cacheable was not
           second-checked, so this does not rely on it. The header
           survives manual redirect hops (request.newBuilder copies
           headers), and MusicRepository.invalidateHomeCache also
           evicts the cache on account change to purge older
           entries. Non-credentialed extractor traffic keeps using
           the cache unchanged. */
        if (carriesCredentials) {
            reqBuilder.header("Cache-Control", "no-cache, no-store")
        }

        val requestBody = if (httpMethod == "POST" || httpMethod == "PUT") {
            (dataToSend ?: ByteArray(0)).toRequestBody(null)
        } else null

        reqBuilder.method(httpMethod, requestBody)

        val activeClient = client
        /* Manual validated hops (run-3 #34): body-carrying calls keep
           the narrow body allowlist for every hop, even after a
           301/302/303 drops the body, so a redirect can never widen
           where the payload's context may be replayed. A blocked hop
           returns the unfollowed 3xx response, which extractor
           callers already handle as a fetch failure. */
        return activeClient.executeWithValidatedRedirects(reqBuilder.build()) { hopUrl ->
            if (hasBody) isAllowedExtractorBodyUrl(hopUrl)
            else isAllowedExtractorUrl(hopUrl)
        }.use { response ->
            val responseBody = readBodyCapped(response.body)
            val responseHeaders = response.headers.toMultimap()
            Response(
                response.code,
                response.message,
                responseHeaders,
                responseBody,
                response.request.url.toString()
            )
        }
    }

    /* Streams the extractor response with a hard cap (finding 14) instead
       of body.string() buffering unboundedly. 32 MB is far above any real
       Innertube/page payload; counting decompressed bytes also bounds
       gzip amplification. Throws IOException, which extractor callers
       already handle as a fetch failure. */
    private fun readBodyCapped(body: okhttp3.ResponseBody?): String {
        if (body == null) return ""
        if (body.contentLength() > MAX_RESPONSE_BYTES) {
            throw IOException("Extractor response exceeds $MAX_RESPONSE_BYTES bytes")
        }
        val out = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > MAX_RESPONSE_BYTES) {
                    throw IOException("Extractor response exceeds $MAX_RESPONSE_BYTES bytes")
                }
                out.write(buf, 0, read)
            }
        }
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        return String(out.toByteArray(), charset)
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 32L * 1024L * 1024L

        /* Reviewer B L6 (run-2) per-call extractor deadline (see the
           client builder). Legitimate InnerTube/page payloads are far
           below the 32 MB cap and normally arrive in seconds; 60 s is
           generous headroom for slow networks while still bounding a
           slow-drip response. */
        private const val EXTRACTOR_CALL_TIMEOUT_SECONDS = 60L

        /* See isAllowedExtractorUrl for why each host is allowed. */
        private val ALLOWED_EXTRACTOR_HOST_SUFFIXES = listOf(
            "youtube.com",
            "google.com",
            "googlevideo.com",
            "ytimg.com",
            "googleusercontent.com",
            "ggpht.com",
            "youtu.be"
        )
        @Volatile
        private var instance: KuroDownloader? = null

        fun init(context: Context? = null): KuroDownloader {
            val existing = instance
            if (existing != null) {
                /* A cache-less instance created before any context
                   existed gains its http_cache now. */
                if (context != null) existing.ensureHttpCache(context)
                return existing
            }
            return synchronized(this) {
                instance?.also { if (context != null) it.ensureHttpCache(context) }
                    ?: KuroDownloader(context).also { instance = it }
            }
        }

        fun getInstance(): KuroDownloader = init()
    }
}
