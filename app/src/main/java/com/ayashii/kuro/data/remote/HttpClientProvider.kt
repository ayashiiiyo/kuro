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
import okhttp3.Request
import okhttp3.Response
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
    val declaredLength = contentLength()
    if (declaredLength > maxBytes) {
        throw IOException("Response exceeds $maxBytes bytes")
    }
    /* Presize from the declared length (capped, so a lying
       Content-Length cannot force a huge up-front allocation on a
       low-RAM device) instead of growing from 32 bytes through
       repeated doubling copies; unknown length starts at 8 KB. */
    val initialCapacity = if (declaredLength > 0L) {
        minOf(declaredLength, MAX_PRESIZED_BODY_BYTES).toInt()
    } else {
        8 * 1024
    }
    /* Subclass only to decode straight from the stream's buffer:
       String(buf, 0, count, charset) skips the extra full-size copy
       toByteArray() made before decoding. */
    val out = object : ByteArrayOutputStream(initialCapacity) {
        fun decode(charset: java.nio.charset.Charset): String =
            String(buf, 0, count, charset)
    }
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
    return out.decode(charset)
}

private const val MAX_PRESIZED_BODY_BYTES = 8L * 1024L * 1024L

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

    /* Run-3 potong C (#13/#15/#31/#32/#34/#36): the one derived-client
       helper every bounded API fetch shares, instead of each file
       hand-rolling its own builder. Two properties baseClient cannot
       have, because it also carries long stream playback:
       - callTimeout bounds the whole call (connect, write, server
         processing, full body read). The inherited 15 s read timeout
         only bounds the idle gap between reads, so a slow-drip server
         sending a byte just inside it could pin the calling IO thread
         -- and, for visitorData/token fetches, the single-flight lock
         behind it -- effectively forever under the body byte cap.
       - Automatic redirects are off. OkHttp follows redirects inside
         RetryAndFollowUpInterceptor and only reaches the network
         interceptors after DNS/connect/TLS, so a blocked hop (private,
         cleartext, non-allowlisted host) was still connected to before
         the credential/extractor interceptor aborted it. Callers follow
         hops manually through executeWithValidatedRedirects /
         executeCancellableWithValidatedRedirects below, which validate
         each Location against the caller's allowlist before issuing
         the next request, so a blocked target is never contacted.
       Derived clients share baseClient's connection pool, dispatcher
       and credential interceptor, so building one is cheap. */
    fun derivedApiClient(
        callTimeoutSeconds: Long = API_CALL_TIMEOUT_SECONDS
    ): OkHttpClient = baseClient.newBuilder()
        .callTimeout(callTimeoutSeconds, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /* Direct InnerTube/auth API traffic (MusicRepository, AuthManager):
       30 s total per call is generous for JSON payloads far below the
       8 MB cap on slow networks, while still bounding a slow drip. */
    val apiClient: OkHttpClient by lazy { derivedApiClient() }

    const val API_CALL_TIMEOUT_SECONDS = 30L
}

private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
private const val MAX_VALIDATED_REDIRECTS = 5

/* Next request for a redirect hop, or null when the hop must not be
   followed: missing/unparseable Location, target outside the caller's
   allowlist, hop budget exhausted, or a one-shot body that a 307/308
   would have to replay. Returning null hands the 3xx response itself
   back to the caller, which every existing call site already treats
   as a fetch failure. 301/302/303 turn a body-carrying request into a
   bodyless GET (HEAD stays HEAD), matching OkHttp's own follow-up
   rules; 307/308 preserve method and repeatable body. Validation runs
   before the next request is issued, so a blocked target never sees
   DNS/TCP/TLS contact from this device (run-3 #34). */
private fun validatedRedirectRequest(
    request: Request,
    response: Response,
    redirectsSoFar: Int,
    isAllowedUrl: (HttpUrl) -> Boolean
): Request? {
    if (response.code !in REDIRECT_STATUS_CODES ||
        redirectsSoFar >= MAX_VALIDATED_REDIRECTS
    ) {
        return null
    }
    val location = response.header("Location")?.takeIf { it.isNotBlank() }
        ?: return null
    val nextUrl = request.url.resolve(location) ?: return null
    if (!isAllowedUrl(nextUrl)) return null
    val dropBody = response.code == 303 ||
        ((response.code == 301 || response.code == 302) &&
            request.method != "GET" && request.method != "HEAD")
    if (!dropBody && request.body?.isOneShot() == true) return null
    return request.newBuilder().url(nextUrl).apply {
        if (dropBody) {
            method(if (request.method == "HEAD") "HEAD" else "GET", null)
            removeHeader("Content-Type")
            removeHeader("Content-Length")
        }
    }.build()
}

/* Blocking execute with manually validated redirect hops. The client
   must come from HttpClientProvider.derivedApiClient (or otherwise
   have automatic redirects off); [isAllowedUrl] is checked for the
   initial URL and every hop before connecting. An initial URL outside
   the allowlist throws IOException (host only: URLs may carry tokens),
   matching the abort the network interceptors used to perform. */
fun OkHttpClient.executeWithValidatedRedirects(
    initialRequest: Request,
    isAllowedUrl: (HttpUrl) -> Boolean
): Response {
    if (!isAllowedUrl(initialRequest.url)) {
        throw IOException(
            "Blocked request to non-allowlisted host: ${initialRequest.url.host}"
        )
    }
    var request = initialRequest
    var redirects = 0
    while (true) {
        val response = newCall(request).execute()
        val next = validatedRedirectRequest(request, response, redirects, isAllowedUrl)
            ?: return response
        redirects++
        response.close()
        request = next
    }
}

/* Cancellable twin of executeWithValidatedRedirects: cancelling the
   calling job cancels whichever hop is in flight. */
suspend fun OkHttpClient.executeCancellableWithValidatedRedirects(
    initialRequest: Request,
    isAllowedUrl: (HttpUrl) -> Boolean
): Response {
    if (!isAllowedUrl(initialRequest.url)) {
        throw IOException(
            "Blocked request to non-allowlisted host: ${initialRequest.url.host}"
        )
    }
    var request = initialRequest
    var redirects = 0
    while (true) {
        val response = newCall(request).executeCancellable()
        val next = validatedRedirectRequest(request, response, redirects, isAllowedUrl)
            ?: return response
        redirects++
        response.close()
        request = next
    }
}
