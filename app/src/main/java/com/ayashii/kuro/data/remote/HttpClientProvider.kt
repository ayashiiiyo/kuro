package com.ayashii.kuro.data.remote

import com.ayashii.kuro.data.auth.AuthManager
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.HttpUrl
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

/* Strict URL shape shared by every per-hop allowlist check in this batch
   (run-2 findings 16/42/45, thumbnail primitive): https on the standard
   port with no userinfo. Host allowlists alone would still let a redirect
   probe arbitrary ports on an allowlisted host or smuggle credentials in
   the userinfo. OkHttp reports the default 443 for https URLs without an
   explicit port, so legitimate URLs pass unchanged. */
internal fun HttpUrl.hasStrictHttpsShape(): Boolean =
    scheme == "https" && port == 443 && username.isEmpty() && password.isEmpty()

object HttpClientProvider {

    /* Network interceptor (runs on every redirect hop, unlike an
       application interceptor) enforcing two credential rules:
       1. Run-2 finding 16: a request carrying credentials or account
          identifiers (Cookie, Authorization, any X-Goog-* header such as
          X-Goog-Visitor-Id / X-Goog-AuthUser / X-Goog-PageId, or an
          AuthGenerationTag) must never leave the strict https
          youtube.com/google.com allowlist. The previous strip-and-proceed
          behaviour still leaked X-Goog-Visitor-Id, Referer/Origin and, on
          a 307/308, the resent JSON body (visitorData, query,
          onBehalfOfUser pageId) to the redirect target, so the hop is now
          aborted outright instead of sanitised. This also covers
          https->http downgrades and non-443/userinfo hops on trusted
          hosts. Requests without those markers (stream/artwork/update/
          lyrics fetches, which carry at most Origin/Referer/User-Agent)
          are unaffected, so googlevideo playback keeps working.
       2. Set-Cookie headers are merged back into the stored session only
          for hops that actually carried the cookie to a trusted host,
          tagged with the issuing account generation. */
    private val credentialInterceptor = Interceptor { chain ->
        val request = chain.request()
        val carriesCookie = !request.header("Cookie").isNullOrBlank()
        val carriesCredentials = carriesCookie ||
            !request.header("Authorization").isNullOrBlank() ||
            request.headers.names().any { it.startsWith("X-Goog-", ignoreCase = true) } ||
            request.tag(AuthGenerationTag::class.java) != null
        val url = request.url
        val isStrictAuthUrl = url.hasStrictHttpsShape() && TrustedHosts.isAuthHost(url.host)
        if (carriesCredentials && !isStrictAuthUrl) {
            /* Host only in the message: the full URL may carry tokens. */
            throw IOException(
                "Blocked credentialed request to non-allowlisted host: ${url.host}"
            )
        }
        val response = chain.proceed(request)
        if (carriesCookie && isStrictAuthUrl) {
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
       loader, playback, update check) inherits the per-hop credential
       abort;
       this alias stays for existing call sites. */
    val client: OkHttpClient by lazy { baseClient }
}
