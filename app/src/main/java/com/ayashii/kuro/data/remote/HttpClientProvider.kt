package com.ayashii.kuro.data.remote

import com.ayashii.kuro.data.auth.AuthManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit

/* OkHttp request tag carrying the account-session generation that was
   current when the session cookie was attached. The interceptor below
   forwards it to AuthManager.mergeResponseCookies so Set-Cookie rotations
   from a request issued under a previous account are dropped instead of
   landing in the next account's session. Requests that carry a Cookie
   header without this tag never merge response cookies (fail closed);
   every in-app path that attaches the cookie now tags the request. */
class AuthGenerationTag(val generation: Long)

/* Reads a response body as text with a hard byte cap instead of
   body.string() buffering unboundedly. Counting decompressed bytes also
   bounds gzip amplification. Throws IOException past the cap, which the
   existing callers already handle as a fetch failure. Returns null only
   when there is no body. */
fun ResponseBody?.readStringCapped(maxBytes: Long): String? {
    if (this == null) return null
    if (contentLength() > maxBytes) {
        throw IOException("Response exceeds $maxBytes bytes")
    }
    val out = ByteArrayOutputStream()
    byteStream().use { input ->
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                throw IOException("Response exceeds $maxBytes bytes")
            }
            out.write(buf, 0, read)
        }
    }
    val charset = contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    return String(out.toByteArray(), charset)
}

/* Blocking execute() bound to coroutine cancellation (efficiency #3):
   cancelling the calling job cancels the OkHttp Call, so a superseded
   search/suggestion request stops using the network and its IO thread
   instead of running to completion and being discarded. The call still
   blocks the current (IO) thread while in flight. Callers must let
   CancellationException propagate instead of catching it as a fetch
   failure. */
suspend fun Call.executeCancellable(): okhttp3.Response =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        try {
            val response = execute()
            if (continuation.isActive) {
                continuation.resume(response)
            } else {
                /* Cancelled in the race window after execute() returned:
                   nobody will read this response, so close it instead of
                   leaking the connection. */
                response.close()
            }
        } catch (e: Exception) {
            /* When the job was cancelled, execute() throws IOException
               ("Canceled") and the continuation is already cancelled;
               resuming it would be a no-op, so only report real failures. */
            if (continuation.isActive) {
                continuation.resumeWithException(e)
            }
        }
    }

object HttpClientProvider {

    /* Network interceptor (runs on every redirect hop, unlike an
       application interceptor) enforcing two credential rules:
       1. A manually set Cookie header is not stripped by OkHttp on
          cross-host redirects the way Authorization is, so strip Cookie /
          Authorization / X-Goog-* whenever a hop leaves the https
          youtube.com/google.com allowlist (including https->http
          downgrades on a trusted host).
       2. Set-Cookie headers are merged back into the stored session only
          for hops that actually carried the cookie to a trusted host,
          tagged with the issuing account generation. */
    private val credentialInterceptor = Interceptor { chain ->
        var request = chain.request()
        val carriesCookie = !request.header("Cookie").isNullOrBlank()
        if (carriesCookie && !TrustedHosts.isAuthUrl(request.url)) {
            request = request.newBuilder()
                .removeHeader("Cookie")
                .removeHeader("Authorization")
                .removeHeader("X-Goog-AuthUser")
                .removeHeader("X-Goog-PageId")
                .build()
        }
        val response = chain.proceed(request)
        if (carriesCookie && TrustedHosts.isAuthUrl(request.url)) {
            val generation = request.tag(AuthGenerationTag::class.java)?.generation
            val setCookies = response.headers("Set-Cookie")
            if (generation != null && setCookies.isNotEmpty()) {
                runCatching {
                    AuthManager.getInstance().mergeResponseCookies(
                        setCookies,
                        expectedGeneration = generation,
                        responseHost = request.url.host
                    )
                }
            }
        }
        response
    }

    val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .addNetworkInterceptor(credentialInterceptor)
            .build()
    }

    /* Authenticated InnerTube traffic. The credential rules live on
       baseClient so every derived client (extractor downloader, image
       loader, playback, update check) inherits the redirect stripping;
       this alias stays for existing call sites. */
    val client: OkHttpClient by lazy { baseClient }
}
