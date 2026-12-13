package com.ayashii.kuro.data.remote

import android.content.Context
import android.os.Looper
import okhttp3.Cache
import okhttp3.ConnectionPool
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

    /* Volatile + swappable: an instance created cache-less via
       getInstance() before any context was available (cold-start
       service/widget race) must still gain its http_cache when
       init(context) later runs, instead of staying cache-less for
       the process lifetime. execute() captures the current client
       in a local, so a swap never disturbs in-flight calls. */
    @Volatile
    private var client: OkHttpClient = HttpClientProvider.baseClient.newBuilder()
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
        val reqBuilder = okhttp3.Request.Builder().url(url)

        headers.forEach { (name, values) ->
            /* Extractor-supplied credential headers must never ride along
               to a host outside the https youtube/google allowlist. */
            if ((name.equals("Cookie", ignoreCase = true) ||
                    name.equals("Authorization", ignoreCase = true)) &&
                (parsedUrl == null || !TrustedHosts.isAuthUrl(parsedUrl))
            ) {
                return@forEach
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
                    }
                }
            }
        } catch (_: Exception) {}

        val requestBody = if (httpMethod == "POST" || httpMethod == "PUT") {
            (dataToSend ?: ByteArray(0)).toRequestBody(null)
        } else null

        reqBuilder.method(httpMethod, requestBody)

        val activeClient = client
        return activeClient.newCall(reqBuilder.build()).execute().use { response ->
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
