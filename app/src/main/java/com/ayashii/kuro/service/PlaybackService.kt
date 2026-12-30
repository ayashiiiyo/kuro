package com.ayashii.kuro.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.ayashii.kuro.data.remote.YoutubeChunkedDataSource
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.ayashii.kuro.widget.WIDGET_FAVORITES_CHANGED
import com.google.common.util.concurrent.Futures
import org.json.JSONArray
import org.json.JSONObject
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.ayashii.kuro.MainActivity
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.player.PlayerQueueManager
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import com.ayashii.kuro.data.FavoritesStoreLock
import com.ayashii.kuro.data.auth.AuthManager
import com.ayashii.kuro.data.cache.HistoryStore
import com.ayashii.kuro.data.offline.OfflineMusicManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import com.ayashii.kuro.data.remote.HttpClientProvider
import com.ayashii.kuro.data.remote.MusicRepository
import com.ayashii.kuro.data.remote.TrustedHosts
import com.ayashii.kuro.data.remote.hasStrictHttpsShape
import com.ayashii.kuro.data.settings.SettingsManager
import com.ayashii.kuro.widget.WIDGET_SOURCE_URL_KEY
import com.ayashii.kuro.widget.cachedFavoriteIds
import com.ayashii.kuro.widget.clearKuroWidgetState
import com.ayashii.kuro.widget.invalidateFavoriteIdsCache
import com.ayashii.kuro.widget.hasKuroWidgets
import com.ayashii.kuro.widget.hasPersistedTrack
import com.ayashii.kuro.widget.trimKuroWidgetMemoryCache
import com.ayashii.kuro.widget.loadPersistedTrack
import com.ayashii.kuro.widget.parsePersistedTrackArray
import com.ayashii.kuro.widget.persist
import com.ayashii.kuro.widget.sanitizedFavoriteEntries
import com.ayashii.kuro.widget.sanitizedPersistedTrackUrl
import com.ayashii.kuro.widget.updateKuroWidgetProgress
import com.ayashii.kuro.widget.updateKuroWidgets
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
private class KuroNotificationBitmapLoader(
    private val context: Context,
    private val scope: CoroutineScope
) : BitmapLoader {

    private val is64Bit = try { android.os.Process.is64Bit() } catch (_: Throwable) { true }

    /* Efficiency #12: cap by bytes, not entry count. Ten 512x512 ARGB
       bitmaps retained ~10 MiB; the budget is now 3 MiB on 64-bit and
       2 MiB on 32-bit (where bitmaps are RGB_565, half the bytes).
       LruCache maxSize is in KiB here via sizeOf. */
    private val bitmapCache = object : LruCache<String, Bitmap>(
        if (is64Bit) 3 * 1024 else 2 * 1024
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun clearCache() {
        synchronized(bitmapCache) {
            bitmapCache.evictAll()
        }
    }

    /* Bug 4.3.0: DefaultMediaNotificationProvider keeps the previous
       track's bitmap on screen while a new artwork load is pending and
       forever when that load fails (the future completes exceptionally,
       so nothing replaces the old large icon). Returning a neutral
       placeholder instead clears the stale artwork; it is deliberately
       not put in bitmapCache, so a later load of the same URL retries
       the network rather than serving the placeholder as artwork. */
    private val placeholderBitmap: Bitmap by lazy {
        Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(0xFF181818.toInt())
        }
    }
    private val inFlightRequests = HashMap<String, ListenableFuture<Bitmap>>()

    private companion object {
        const val MAX_EMBEDDED_ARTWORK_BYTES = 8 * 1024 * 1024
        /* Run-2 #51: remote notification artwork gets a hard byte cap
           and a total call deadline, like the image loader's artwork
           client. 4 MiB is far above a real 512px thumbnail (hundreds
           of KB); a huge or slow-drip allowlisted response can no
           longer consume unbounded data/time or hold the in-flight
           entry for that track forever. */
        const val MAX_REMOTE_ARTWORK_BYTES = 4 * 1024 * 1024
        const val ARTWORK_CALL_TIMEOUT_SECONDS = 15L
        const val MAX_ARTWORK_DIMENSION = 16_384
        const val MAX_ARTWORK_DECODE_PX = 512
    }

    /* Run-2 #51: dedicated bounded client for remote artwork. The
       network interceptor re-validates every redirect hop (strict
       https shape: port 443, no userinfo, on an allowlisted artwork
       host), and callTimeout bounds the whole call including
       redirects and slow drips inside the read timeout. Derived from
       baseClient, so the credential-abort interceptor is inherited;
       no credentials are ever attached here. */
    private val remoteArtworkClient: OkHttpClient by lazy {
        HttpClientProvider.baseClient.newBuilder()
            .callTimeout(ARTWORK_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (!url.hasStrictHttpsShape() ||
                    !ArtworkUrls.isAllowedRemoteArtworkHost(url.host)
                ) {
                    throw IOException(
                        "Blocked artwork redirect to non-allowlisted host: ${url.host}"
                    )
                }
                chain.proceed(chain.request())
            }
            .build()
    }

    override fun supportsMimeType(mimeType: String): Boolean = true

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        scope.launch(Dispatchers.IO) {
            try {
                /* Finding 39: embedded artwork is attacker-influencable.
                   Cap the input bytes, read bounds first, and sample down
                   to the 512px the notification actually uses so a
                   huge-dimension image cannot OOM the service. */
                if (data.isEmpty() || data.size > MAX_EMBEDDED_ARTWORK_BYTES) {
                    future.set(placeholderBitmap)
                    return@launch
                }
                val bmp = decodeSampledArtwork(data)
                if (bmp != null) {
                    future.set(bmp)
                } else {
                    future.set(placeholderBitmap)
                }
            } catch (t: Throwable) {
                future.set(placeholderBitmap)
            }
        }
        return future
    }

    /* Bounds-first sampled decode shared by embedded and remote
       artwork: dimensions are capped before any pixel allocation and
       the decoded max dimension is <= MAX_ARTWORK_DECODE_PX. */
    private fun decodeSampledArtwork(data: ByteArray): Bitmap? {
        if (data.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 ||
            bounds.outWidth > MAX_ARTWORK_DIMENSION ||
            bounds.outHeight > MAX_ARTWORK_DIMENSION
        ) {
            return null
        }
        /* Sample by the larger dimension so extreme aspect ratios
           are bounded too, not just square images. The old
           condition (max/(sample*2) >= 512) left a 1023px image
           at sampleSize 1, decoding ~1023px for a 512px slot;
           now the decoded max dimension is <= 512. */
        var sampleSize = 1
        val maxDimension = maxOf(bounds.outWidth, bounds.outHeight)
        while (maxDimension / sampleSize > MAX_ARTWORK_DECODE_PX) {
            sampleSize *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            /* Honor the 32-bit RGB_565 tier instead of forcing
               ARGB_8888 (efficiency #12). */
            inPreferredConfig = if (is64Bit) {
                Bitmap.Config.ARGB_8888
            } else {
                Bitmap.Config.RGB_565
            }
        }
        return BitmapFactory.decodeByteArray(data, 0, data.size, decodeOptions)
    }

    /* Run-2 #51: bounded remote artwork fetch. The body is counted
       as it streams (a lying or absent Content-Length cannot bypass
       the cap) and the call carries the client's total deadline.
       Blocking; called on Dispatchers.IO from loadBitmap. */
    private fun fetchRemoteArtwork(url: String): Bitmap? {
        val request = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
            )
            .get()
            .build()
        remoteArtworkClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val body = response.body ?: return null
            val contentLength = body.contentLength()
            if (contentLength > MAX_REMOTE_ARTWORK_BYTES) return null
            /* Presize from a valid Content-Length so the stream does
               not pay repeated doubling copies; the streaming cap
               check below still bounds a lying/absent length. */
            val out = if (contentLength in 1..MAX_REMOTE_ARTWORK_BYTES.toLong()) {
                ByteArrayOutputStream(contentLength.toInt())
            } else {
                ByteArrayOutputStream(32 * 1024)
            }
            body.byteStream().use { input ->
                val buffer = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    total += read
                    if (total > MAX_REMOTE_ARTWORK_BYTES) return null
                    out.write(buffer, 0, read)
                }
            }
            return decodeSampledArtwork(out.toByteArray())
        }
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val future = SettableFuture.create<Bitmap>()
        /* Finding 38: artworkUri comes from remote track metadata (or a
           controller-set media item). Only allowlisted https artwork
           hosts and this app's own offline thumbnail file may be loaded;
           file/content/LAN/loopback targets are rejected. Redirect hops
           are re-checked by the image loader in KuroApp. */
        val url = ArtworkUrls.sanitizedArtworkUrl(uri.toString(), context.filesDir)
        if (url.isNullOrBlank()) {
            future.set(placeholderBitmap)
            return future
        }
        synchronized(bitmapCache) {
            bitmapCache.get(url)?.let { cached ->
                if (!cached.isRecycled) {
                    future.set(cached)
                    return future
                }
            }
            inFlightRequests[url]?.let { existing ->
                if (!existing.isDone) {
                    return existing
                }
            }
            inFlightRequests[url] = future
        }
        scope.launch(Dispatchers.IO) {
            try {
                val loaded = fetchBitmapWithFallback(url)
                if (loaded != null) {
                    synchronized(bitmapCache) {
                        bitmapCache.put(url, loaded)
                        inFlightRequests.remove(url)
                    }
                    future.set(loaded)
                } else {
                    synchronized(bitmapCache) {
                        inFlightRequests.remove(url)
                    }
                    future.set(placeholderBitmap)
                }
            } catch (t: Throwable) {
                synchronized(bitmapCache) {
                    inFlightRequests.remove(url)
                }
                future.set(placeholderBitmap)
            }
        }
        return future
    }

    private suspend fun fetchBitmapWithFallback(primaryUrl: String): Bitmap? {
        val loader = Coil.imageLoader(context)
        val candidates = mutableListOf(primaryUrl)
        if (primaryUrl.contains("maxresdefault") || primaryUrl.contains("sddefault") || primaryUrl.contains("hq720")) {
            candidates.add(
                primaryUrl
                    .replace("maxresdefault.jpg", "hqdefault.jpg")
                    .replace("maxresdefault.webp", "hqdefault.jpg")
                    .replace("sddefault.jpg", "hqdefault.jpg")
                    .replace("hq720.jpg", "hqdefault.jpg")
            )
        } else if (primaryUrl.contains("=w1080-h1080")) {
            candidates.add(primaryUrl.replace("=w1080-h1080", "=w512-h512"))
        } else if (primaryUrl.contains("=w512-h512")) {
            candidates.add(primaryUrl.replace("=w512-h512", "=w300-h300"))
        }

        for (candidate in candidates.distinct()) {
            if (ArtworkUrls.sanitizedArtworkUrl(candidate, context.filesDir) == null) continue
            try {
                if (ArtworkUrls.sanitizedRemoteArtworkUrl(candidate) != null) {
                    /* Cache first: the in-app UI usually already holds
                       this artwork in Coil's memory/disk cache, so a
                       READ_ONLY lookup with the network disabled
                       serves the notification with no second download
                       at all. Only a cache miss pays the bounded
                       fetch (run-2 #51: byte cap + call deadline +
                       per-hop allowlist); Coil never fetches remote
                       artwork over the network here. Candidate order
                       is unchanged, so the primary URL still wins
                       over its lower-resolution fallback. */
                    loadArtworkViaCoil(loader, candidate, cacheOnly = true)
                        ?.let { return it }
                    fetchRemoteArtwork(candidate)?.let { return it }
                } else {
                    /* This app's own offline thumbnail file: no
                       network is involved, so the Coil path is
                       exactly as before. */
                    loadArtworkViaCoil(loader, candidate, cacheOnly = false)
                        ?.let { return it }
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    private suspend fun loadArtworkViaCoil(
        loader: coil.ImageLoader,
        candidate: String,
        cacheOnly: Boolean
    ): Bitmap? {
        val req = ImageRequest.Builder(context)
            .data(candidate)
            .size(512, 512)
            .allowHardware(false)
            .bitmapConfig(
                if (is64Bit) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
            )
            .memoryCachePolicy(
                if (cacheOnly) CachePolicy.READ_ONLY else CachePolicy.ENABLED
            )
            .diskCachePolicy(
                if (cacheOnly) CachePolicy.READ_ONLY else CachePolicy.ENABLED
            )
            .networkCachePolicy(
                if (cacheOnly) CachePolicy.DISABLED else CachePolicy.ENABLED
            )
            .build()
        val res = loader.execute(req)
        val bmp = (res as? SuccessResult)?.let { (it.drawable as? BitmapDrawable)?.bitmap }
        return bmp?.takeIf { !it.isRecycled }
    }

}

class PlaybackService : MediaSessionService() {

    private var player: Player? = null
    private var mediaSession: MediaSession? = null
    private var notificationBitmapLoader: KuroNotificationBitmapLoader? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    /* Lazy with the service as context: a cold start straight into
       the service (widget/notification, no ViewModel ever created)
       must still give the repository a context so
       ensureExtractorReady can run NewPipe init. Lazy because a
       Service's applicationContext is null until attach, which
       happens after construction but before any repository use. */
    private val repository by lazy { MusicRepository.getInstance(this) }

    /* Atomic guard for session restore: compareAndSet prevents the two entry paths*/
    /* (forwardingPlayer.play() and CUSTOM_ACTION_PLAY_CURRENT) from both resolving+playing.*/
    private val restoringSessionGuard = AtomicBoolean(false)
    private var pendingPlayCurrentRequest = false
    private var streamSimpleCache: SimpleCache? = null
    private var pauseTimeoutJob: Job? = null
    /* Run-3 #38: true after the pause timeout detached the
       foreground notification while a paused item stays loaded.
       A forged media-button startForegroundService in that state
       must re-enter foreground explicitly or the framework kills
       the process for missing the FGS deadline. */
    @Volatile private var foregroundNotificationDetached = false
    private var widgetProgressJob: Job? = null
    private var pendingSyncJob: Job? = null
    private var lastSyncMs = 0L
    private var lastNotificationLayoutSignature: String? = null
    private val powerManager: PowerManager? by lazy {
        getSystemService(Context.POWER_SERVICE) as? PowerManager
    }
    private var queuePersistJob: Job? = null
    /* Run-3 #22: favorite toggles from trusted controllers are
       single-flight with one coalesced trailing toggle (see
       toggleCurrentTrackFavoriteFromNotification). Main-thread only:
       onCustomCommand is dispatched on the application thread. */
    private var favoriteToggleJob: Job? = null
    private var queuedFavoriteToggle: FavoriteToggleRequest? = null
    /* Run-2 #24: serializes a queue persist's commit against the auth
       collector's logout/switch clear, so the two can never interleave
       into a resurrected previous-account queue. */
    private val queuePersistLock = Any()
    private var servicePlayJob: Job? = null
    /* Batch 2 playback intent: an explicit pause/stop/clear from any
       controller must win over async work that started earlier
       (stream resolve, radio fetch, error fallback). Main-thread
       only, like the player callbacks that read it. */
    private var userPauseIntent = false
    private var playRequestGeneration = 0L
    /* Generation whose item is actually loaded in Exo. ENDED/error
       for any other generation is stale (skip target resolving,
       duplicate ids, replay) and must not advance or be blamed. */
    private var loadedGeneration = -1L
    private var exoPlayerRef: ExoPlayer? = null
    private var playbackSuccessJob: Job? = null
    private var lastFallbackTriedTrackId: String? = null
    private var lastRequestedPlayTrackId: String? = null
    private val radioAppendLock = Any()
    @Volatile private var queuePopulatedThisProcess = false
    private val favSyncReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WIDGET_FAVORITES_CHANGED) {
                updateNotificationCustomLayout()
            }
        }
    }

    companion object {
        private const val TAG = "KuroPlaybackService"
        private const val PAUSE_TIMEOUT_MS = 5 * 60 * 1000L
        const val CHANNEL_ID = "kuro_playback_channel"
        const val NOTIFICATION_ID = 1001
        const val ACTION_PLAY_PAUSE = "com.ayashii.kuro.ACTION_PLAY_PAUSE"
        const val ACTION_PLAY_CURRENT = "com.ayashii.kuro.ACTION_PLAY_CURRENT"
        const val ACTION_NEXT = "com.ayashii.kuro.ACTION_NEXT"
        const val ACTION_PREV = "com.ayashii.kuro.ACTION_PREV"
        const val CUSTOM_ACTION_PLAY_CURRENT = "com.ayashii.kuro.CUSTOM_ACTION_PLAY_CURRENT"
        const val CUSTOM_ACTION_FAVORITE = "com.ayashii.kuro.CUSTOM_ACTION_FAVORITE"
        const val CUSTOM_ACTION_REPEAT = "com.ayashii.kuro.CUSTOM_ACTION_REPEAT"
        const val ACTION_PLAYBACK_STALLED = "com.ayashii.kuro.ACTION_PLAYBACK_STALLED"
        private const val QUEUE_PREFS = "kuro_playback_queue"
        private const val KEY_QUEUE = "queue"
        private const val KEY_QUEUE_INDEX = "queue_index"
        private const val KEY_QUEUE_REPEAT = "queue_repeat"
        private const val KEY_QUEUE_SHUFFLE = "queue_shuffle"
        private const val KEY_QUEUE_ACCOUNT_FP = "queue_account_fp"
        private const val QUEUE_PERSIST_DEBOUNCE_MS = 800L
        /* Efficiency #9: radio-grown queue cap. History before the
           current track is trimmed only as far as needed to fit new
           radio tracks under the cap, always keeping at least this
           many previous tracks for prev-navigation. This cap applies
           to radio additions only — never to a user queue. */
        private const val MAX_QUEUE_SIZE = 200
        private const val MIN_QUEUE_HISTORY_KEEP = 50
        /* Restore bound for the persisted queue: a user queue restores
           whole up to this size (a large playlist must not lose its
           upcoming tracks to the 200 radio cap on cold start). Only a
           persisted queue beyond this — far past any real playlist —
           restores as a window around the current track, keeping the
           upcoming side. Radio additions stay capped at
           MAX_QUEUE_SIZE, so a restored 1000-track queue simply gets
           no radio until history can be trimmed under the cap. */
        private const val MAX_RESTORE_QUEUE_SIZE = 1000
        /* Efficiency #14: one track change fires several player callbacks,
           each syncing notification + widgets. Leading+trailing throttle:
           first sync immediate, the rest coalesce into one trailing sync
           with the settled state. */
        private const val SYNC_MIN_INTERVAL_MS = 200L
        /* While the screen is off or no widget is placed, the progress
           ticker only re-checks this often instead of every second. */
        private const val WIDGET_TICKER_IDLE_RECHECK_MS = 3_000L
        /* Run-3 #22: minimum spacing between applied favorite
           toggles, so a trusted controller cannot churn the
           fav_list JSON rewrite or authenticated like writes. */
        private const val FAVORITE_TOGGLE_MIN_INTERVAL_MS = 1_000L
        /* Low-RAM tier threshold on total physical memory (3.5 GiB):
           the 2-3 GB device class reports well under this, while
           4 GB devices report above it. Combined with
           ActivityManager.isLowRamDevice in onCreate. */
        private const val LOW_RAM_TOTAL_MEM_BYTES = 7L * 512L * 1024L * 1024L
        /* Hoisted: streamCustomCacheKey runs per track resolve and
           must not recompile these patterns each call. */
        private val UNSAFE_CACHE_KEY_TRACK_CHARS = Regex("[^A-Za-z0-9_-]")
        private val UNSAFE_CACHE_KEY_MIME_CHARS = Regex("[^A-Za-z0-9/_+.-]")
    }

    /* Snapshot of one favorite-toggle request, captured on the main
       thread at command time so a coalesced trailing toggle still
       applies to the track/session it was requested for. */
    private class FavoriteToggleRequest(
        val id: String,
        val generation: Long?,
        val fingerprint: String?,
        val url: String,
        val title: String,
        val artist: String,
        val thumbnailUrl: String,
        val durationSeconds: Long
    )

    private class PersistedQueue(
        val tracks: List<Track>,
        val index: Int,
        val repeatMode: Int,
        val shuffle: Boolean
    )

    /**
     * Finding 8: the service is exported so the system (media notification,
     * Bluetooth/media-button routing, Android Auto) can reach it, but that
     * must not hand full playback + favorite control to any installed app.
     *
     * - Own UID (app UI, widgets, Media3's internal fallback controller):
     *   full commands, as before.
     * - Trusted controllers (ControllerInfo.isTrusted: system UI/media
     *   controls, Bluetooth and other holders of media-control trust) and
     *   the system UID: transport + the notification custom actions only.
     *   They cannot set/change media items, so they cannot make Kuro play
     *   an arbitrary http/file/content URI. The favorite/repeat custom
     *   actions stay available here because the media notification's
     *   buttons are dispatched by the trusted system controller.
     * - Everyone else: rejected in onGetSession/onConnect.
     */
    @OptIn(UnstableApi::class)
    private fun isOwnController(controller: MediaSession.ControllerInfo): Boolean =
        controller.uid == android.os.Process.myUid() ||
            (controller.packageName == packageName && controller.isTrusted)

    @OptIn(UnstableApi::class)
    private fun isTrustedSystemController(controller: MediaSession.ControllerInfo): Boolean =
        controller.isTrusted || controller.uid == android.os.Process.SYSTEM_UID

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val streamHttpClient = com.ayashii.kuro.data.remote.HttpClientProvider.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            /* Run-2 #53: re-validate every redirect hop, not just the
               resolved URL. A network interceptor runs again for each
               hop, so an allowlisted googlevideo/youtube endpoint
               cannot bounce playback to an arbitrary, private,
               loopback or cleartext URL (strict https shape: port
               443, no userinfo). Legitimate googlevideo-to-
               googlevideo and youtube manifest hops stay inside
               TrustedHosts.isStreamUrl. Local/offline files never
               reach OkHttp. */
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (!url.hasStrictHttpsShape() ||
                    !TrustedHosts.isStreamUrl(url.toString())
                ) {
                    /* Host only: stream URLs are signed. */
                    throw IOException(
                        "Blocked stream redirect to non-allowlisted host: ${url.host}"
                    )
                }
                chain.proceed(chain.request())
            }
            .addInterceptor { chain ->
                val orig = chain.request()
                val urlStr = orig.url.toString()
                /* NOTE: keep this UA mapping in sync with*/
                /* OfflineMusicManager.resolveStreamUserAgent() (same client/versions).*/
                val matchedUa = when {
                    urlStr.contains("c=IOS", ignoreCase = true) ->
                        "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1 like Mac OS X;)"
                    urlStr.contains("c=ANDROID_VR", ignoreCase = true) ->
                        "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
                    urlStr.contains("c=ANDROID_MUSIC", ignoreCase = true) ->
                        "com.google.android.apps.youtube.music/7.27.52 (Linux; U; Android 14) gzip"
                    urlStr.contains("c=ANDROID", ignoreCase = true) ->
                        "com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip"
                    else ->
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                }
                val b = orig.newBuilder()
                    .header("User-Agent", matchedUa)
                    .header("Origin", "https://www.youtube.com")
                    .header("Referer", "https://www.youtube.com/")
                chain.proceed(b.build())
            }
            .build()

        val httpDataSourceFactory = OkHttpDataSource.Factory(streamHttpClient)
            .setUserAgent("com.google.android.youtube/19.44.38 (Linux; U; Android 14) gzip")

        val extractorsFactory = androidx.media3.extractor.DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setMp4ExtractorFlags(androidx.media3.extractor.mp4.Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)
            .setFragmentedMp4ExtractorFlags(androidx.media3.extractor.mp4.FragmentedMp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS)

        /* Efficiency #10: low-RAM tier. Devices the platform flags
           isLowRamDevice, and any device with at most 3.5 GiB of
           total physical memory (the 2-3 GB class, some of which
           the platform flag misses), get the smaller stream cache
           and buffer window below; everyone else keeps the
           previous sizes. An unreadable/zero totalMem never
           downgrades a device on its own. */
        val lowRamTier = runCatching {
            val activityManager =
                getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    ?: return@runCatching false
            if (activityManager.isLowRamDevice) {
                true
            } else {
                val memoryInfo = android.app.ActivityManager.MemoryInfo()
                activityManager.getMemoryInfo(memoryInfo)
                memoryInfo.totalMem in 1..LOW_RAM_TOTAL_MEM_BYTES
            }
        }.getOrDefault(false)

        val streamCacheDir = File(cacheDir, "exo_stream_cache").apply { mkdirs() }
        val streamCache = SimpleCache(
            streamCacheDir,
            LeastRecentlyUsedCacheEvictor(
                if (lowRamTier) 48L * 1024L * 1024L else 128L * 1024L * 1024L
            ),
            StandaloneDatabaseProvider(this)
        )
        streamSimpleCache = streamCache
        val cacheDataSourceFactory = CacheDataSource.Factory()
            .setCache(streamCache)
            .setUpstreamDataSourceFactory(
                DataSource.Factory { YoutubeChunkedDataSource(httpDataSourceFactory.createDataSource()) }
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

        val defaultDataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(this, cacheDataSourceFactory)
        val mediaSourceFactory = DefaultMediaSourceFactory(defaultDataSourceFactory, extractorsFactory)

        /* Low-RAM: 15-60 s buffer window instead of 30-120 s. Start/
           rebuffer thresholds are unchanged so playback start latency
           and stall recovery behave the same; only how far ahead the
           player hoards audio (RAM + write-through cache churn) drops.
           The 10 MB chunked-range anti-throttle upstream is untouched. */
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (lowRamTier) 15_000 else 30_000,
                if (lowRamTier) 60_000 else 120_000,
                500,
                1_500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val exoPlayer = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        exoPlayerRef = exoPlayer
        exoPlayer.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                /* Run-3 #37: never log the throwable or its message;
                   Media3 data-source causes embed the signed stream
                   URI. The numeric error code is enough to triage. */
                Log.e(TAG, "ExoPlayer error code=${error.errorCode}")
                if (loadedGeneration != playRequestGeneration) return
                playbackSuccessJob?.cancel()
                playbackSuccessJob = null
                val current = PlayerQueueManager.currentTrack.value
                /* Only drop the cached stream URL when the URL itself is unusable*/
                /* (HTTP 403/404/410, expired source). Transient network I/O errors*/
                /* keep the cached URL so a retry can reuse it.*/
                if (current != null && isStreamUrlInvalidError(error)) {
                    try {
                        repository.evictStreamUrl(current.url)
                    } catch (_: Throwable) {}
                }
                val failedTrackId = current?.id
                /* Remember where playback died. Re-resolving the stream used to*/
                /* reload the item at 0:00, which looked like the song restarting.*/
                val resumePositionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                val knownDurationMs = exoPlayer.duration.takeIf { it > 0L }
                    ?: ((current?.durationSeconds ?: 0L) * 1000L)
                val diedNearEnd = knownDurationMs > 0L && resumePositionMs >= knownDurationMs - 4_000L
                servicePlayJob?.cancel()
                servicePlayJob = serviceScope.launch {
                    val isLocalSource = current?.streamUrl?.let {
                        it.startsWith("file://") || it.startsWith("content://")
                    } == true
                    if (current != null && diedNearEnd) {
                        /* The stream broke in the last seconds: go to
                           the next song, but count it. Uncounted, a
                           queue of streams dying near the end looped
                           forever without ever notifying stalled. */
                        val failureCount = PlayerQueueManager.recordPlaybackFailure()
                        if (failureCount < 5) {
                            advanceToNextTrack(
                                userInitiated = false,
                                isErrorRecovery = true
                            )
                        } else {
                            notifyPlaybackStalled()
                        }
                        return@launch
                    }
                    if (current != null &&
                        current.streamUrl != null &&
                        !isLocalSource &&
                        lastFallbackTriedTrackId != failedTrackId
                    ) {
                        lastFallbackTriedTrackId = failedTrackId
                        val fallbackUrl = withContext(Dispatchers.IO) {
                            runCatching { repository.getFallbackStreamUrl(current.url) }.getOrNull()
                        }
                        if (fallbackUrl != null &&
                            fallbackUrl != current.streamUrl &&
                            PlayerQueueManager.currentTrack.value?.id == failedTrackId
                        ) {
                            val fallbackTrack = current.copy(streamUrl = fallbackUrl, mimeType = null)
                            PlayerQueueManager.updateCurrentTrack(fallbackTrack)
                            val item = MediaItem.Builder()
                                .setMediaId(fallbackTrack.id)
                                .setUri(fallbackUrl)
                                .setMediaMetadata(buildTrackMediaMetadata(fallbackTrack))
                                .apply {
                                    setCustomCacheKey(
                                        streamCustomCacheKey(fallbackTrack.id, fallbackUrl, null)
                                    )
                                }
                                .build()
                            exoPlayer.setMediaItem(item, resumePositionMs)
                            exoPlayer.prepare()
                            /* Batch 2: a pause pressed while the
                               fallback resolved stays paused. */
                            exoPlayer.playWhenReady = !userPauseIntent
                            syncNotificationAndWidgets()
                            return@launch
                        }
                    }

                    val retryBackoff = errorRetryBackoffMs(PlayerQueueManager.consecutiveErrors.value)
                    delay(retryBackoff)
                    if (PlayerQueueManager.currentTrack.value?.id == failedTrackId &&
                        exoPlayer.playbackState == Player.STATE_IDLE && !exoPlayer.isPlaying
                    ) {
                        val failureCount = PlayerQueueManager.recordPlaybackFailure()
                        if (failureCount < 5) {
                            advanceToNextTrack(userInitiated = false, isErrorRecovery = true)
                        } else {
                            notifyPlaybackStalled()
                        }
                    }
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    /* Batch 2: READY alone is not success. A stream
                       that reaches READY then errors seconds later
                       used to reset the failure counter every time,
                       so the 5-failure bound never tripped. Only
                       sustained playing progress resets it. */
                    val readyMediaId = exoPlayer.currentMediaItem?.mediaId
                    val readyPositionMs = exoPlayer.currentPosition
                    playbackSuccessJob?.cancel()
                    playbackSuccessJob = serviceScope.launch {
                        delay(5_000L)
                        val stillSameItem =
                            exoPlayer.currentMediaItem?.mediaId == readyMediaId
                        val progressed =
                            exoPlayer.currentPosition - readyPositionMs >= 4_000L
                        if (stillSameItem && exoPlayer.isPlaying && progressed) {
                            PlayerQueueManager.recordPlaybackSuccess()
                        }
                    }
                    syncNotificationAndWidgets()
                } else if (playbackState == Player.STATE_ENDED) {
                    val current = PlayerQueueManager.currentTrack.value
                    /* Batch 2 double-advance guard: a manual skip
                       near the end moves the queue to the target
                       while the old item is still loaded/resolving.
                       The old item reaching ENDED must not advance
                       again past the skip target, nor record the
                       target as played. Only the item that is still
                       the queue current may end the track. */
                    val endedMediaId = exoPlayer.currentMediaItem?.mediaId
                    if (current == null || endedMediaId != current.id ||
                        loadedGeneration != playRequestGeneration
                    ) {
                        return
                    }
                    if (current != null) {
                        HistoryStore.getInstance(this@PlaybackService).recordTrackPlayed(current)
                    }
                    if (PlayerQueueManager.consumeSleepTimerEndOfTrack()) {
                        userPauseIntent = true
                        exoPlayer.pause()
                        syncNotificationAndWidgets()
                        updatePauseTimeout(exoPlayer)
                        return
                    }
                    val nextTrack = PlayerQueueManager.getNextTrack(userInitiated = false)
                    if (nextTrack != null) {
                        playTrack(nextTrack)
                    } else {
                        advanceToNextTrack(userInitiated = false)
                    }
                }
                updatePauseTimeout(exoPlayer)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                syncNotificationAndWidgets()
                updatePauseTimeout(exoPlayer)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                /* Batch 2: repeat-one never reaches STATE_ENDED (the
                   player loops internally), so the end-of-track
                   sleep timer is consumed on the repeat transition
                   instead of letting the track loop all night. */
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT &&
                    PlayerQueueManager.consumeSleepTimerEndOfTrack()
                ) {
                    userPauseIntent = true
                    exoPlayer.pause()
                    updatePauseTimeout(exoPlayer)
                }
                syncNotificationAndWidgets()
            }

            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
                syncNotificationAndWidgets()
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                /* Seek is a persist point for the widget snapshot now that
                   the per-second ticker no longer writes it (efficiency
                   #1); other discontinuities ride along with the track
                   transition / state callbacks above. */
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    syncNotificationAndWidgets()
                }
            }
        })

        val forwardingPlayer = object : androidx.media3.common.ForwardingPlayer(exoPlayer) {
            /* Batch 2: explicit transport intent from any controller
               (UI, notification, Bluetooth, Android Auto) is recorded
               so async resolve/radio/fallback completions cannot
               resurrect playback against it. */
            override fun pause() {
                userPauseIntent = true
                playRequestGeneration += 1
                super.pause()
            }

            override fun stop() {
                userPauseIntent = true
                playRequestGeneration += 1
                servicePlayJob?.cancel()
                super.stop()
            }

            override fun clearMediaItems() {
                userPauseIntent = true
                playRequestGeneration += 1
                servicePlayJob?.cancel()
                super.clearMediaItems()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (playWhenReady) {
                    userPauseIntent = false
                } else {
                    userPauseIntent = true
                    playRequestGeneration += 1
                }
                super.setPlayWhenReady(playWhenReady)
            }

            /* Batch 2: repeat/shuffle belong to the queue, not the
               single loaded MediaItem. Translating external
               controller writes here stops Android Auto/headunit
               REPEAT_ALL from looping one item forever while the
               queue/UI keep showing the old mode. */
            override fun setRepeatMode(repeatMode: Int) {
                PlayerQueueManager.setRepeatMode(repeatMode)
                syncExoRepeatMode()
            }

            override fun getRepeatMode(): Int =
                PlayerQueueManager.repeatMode.value

            override fun setShuffleModeEnabled(shuffleModeEnabled: Boolean) {
                PlayerQueueManager.setShuffle(shuffleModeEnabled)
                super.setShuffleModeEnabled(false)
            }

            override fun getShuffleModeEnabled(): Boolean =
                PlayerQueueManager.isShuffle.value

            override fun play() {
                userPauseIntent = false
                if (mediaItemCount == 0) {
                    restoreLastSessionAndPlay()
                    return
                }
                /* Loaded item is not the queue current (pause during
                   resolve cancelled the target): resolve current
                   instead of replaying the stale item. */
                if (loadedGeneration != playRequestGeneration ||
                    PlayerQueueManager.currentTrack.value?.id !=
                    currentMediaItem?.mediaId
                ) {
                    requestPlayCurrent()
                    return
                }
                if (playbackState == Player.STATE_IDLE) {
                    prepare()
                }
                super.play()
            }

            override fun isCommandAvailable(command: Int): Boolean {
                return when (command) {
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> {
                        PlayerQueueManager.hasNext() ||
                            mediaItemCount > 0 ||
                            PlayerQueueManager.currentTrack.value != null ||
                            hasPersistedTrack(this@PlaybackService)
                    }
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> {
                        PlayerQueueManager.hasPrevious() ||
                            mediaItemCount > 0 ||
                            PlayerQueueManager.currentTrack.value != null ||
                            hasPersistedTrack(this@PlaybackService)
                    }
                    else -> super.isCommandAvailable(command)
                }
            }

            override fun getAvailableCommands(): Player.Commands {
                return super.getAvailableCommands().buildUpon()
                    .add(Player.COMMAND_SEEK_TO_NEXT)
                    .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                    .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                    .build()
            }

            override fun hasNextMediaItem(): Boolean = true

            override fun hasPreviousMediaItem(): Boolean = true

            override fun seekToNext() {
                PlayerQueueManager.resetErrorCount()
                advanceToNextTrack(userInitiated = true)
            }

            override fun seekToNextMediaItem() {
                seekToNext()
            }

            override fun seekToPrevious() {
                PlayerQueueManager.resetErrorCount()
                handlePreviousOrRestart()
            }

            override fun seekToPreviousMediaItem() {
                seekToPrevious()
            }
        }

        player = forwardingPlayer

        /* Batch 2: minute sleep timer is owned by PlayerQueueManager
           (survives ViewModel clearing on recents swipe); the
           service supplies the real playing state and pause. */
        PlayerQueueManager.setSleepTimerHooks(
            isPlaying = { player?.playWhenReady == true },
            onExpired = {
                serviceScope.launch {
                    userPauseIntent = true
                    player?.pause()
                    syncNotificationAndWidgets()
                }
            }
        )

        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_EXPAND_PLAYER, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notificationProvider = DefaultMediaNotificationProvider.Builder(this)
            .setChannelId(CHANNEL_ID)
            .setChannelName(R.string.app_name)
            .setNotificationId(NOTIFICATION_ID)
            .build()
        notificationProvider.setSmallIcon(R.drawable.ic_notification)

        setMediaNotificationProvider(notificationProvider)

        mediaSession = MediaSession.Builder(this, forwardingPlayer)
            .setSessionActivity(pendingIntent)
            .setBitmapLoader(KuroNotificationBitmapLoader(this, serviceScope).also { notificationBitmapLoader = it })
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    val own = isOwnController(controller)
                    if (!own && !isTrustedSystemController(controller)) {
                        Log.w(TAG, "Rejecting untrusted media controller: ${controller.packageName}")
                        return MediaSession.ConnectionResult.reject()
                    }
                    val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(SessionCommand(CUSTOM_ACTION_PLAY_CURRENT, Bundle.EMPTY))
                        .add(SessionCommand(CUSTOM_ACTION_FAVORITE, Bundle.EMPTY))
                        .add(SessionCommand(CUSTOM_ACTION_REPEAT, Bundle.EMPTY))
                        .build()
                    val playerCommands = if (own) {
                        MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                            .add(Player.COMMAND_SEEK_TO_NEXT)
                            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                            .build()
                    } else {
                        /* Trusted system controllers get transport only:
                           no COMMAND_SET_MEDIA_ITEM / CHANGE_MEDIA_ITEMS /
                           SET_PLAYLIST_METADATA, so they cannot inject
                           arbitrary URIs or rewrite the queue. Run-2 #54:
                           also no COMMAND_GET_CURRENT_MEDIA_ITEM /
                           GET_TIMELINE / SEEK_TO_MEDIA_ITEM — the playing
                           MediaItem carries the resolved signed stream URI
                           and cache key in localConfiguration, and whether
                           Media3 strips that for remote controllers is not
                           something to rely on. GET_METADATA (title/artist/
                           artwork) still feeds system media controls. */
                        Player.Commands.Builder()
                            .add(Player.COMMAND_PLAY_PAUSE)
                            .add(Player.COMMAND_PREPARE)
                            .add(Player.COMMAND_STOP)
                            .add(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)
                            .add(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)
                            .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                            .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                            .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                            .add(Player.COMMAND_SEEK_TO_NEXT)
                            .add(Player.COMMAND_SEEK_BACK)
                            .add(Player.COMMAND_SEEK_FORWARD)
                            .add(Player.COMMAND_SET_SPEED_AND_PITCH)
                            .add(Player.COMMAND_SET_SHUFFLE_MODE)
                            .add(Player.COMMAND_SET_REPEAT_MODE)
                            .add(Player.COMMAND_GET_METADATA)
                            .add(Player.COMMAND_GET_AUDIO_ATTRIBUTES)
                            .add(Player.COMMAND_GET_VOLUME)
                            .add(Player.COMMAND_SET_VOLUME)
                            .build()
                    }
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(sessionCommands)
                        .setAvailablePlayerCommands(playerCommands)
                        .setCustomLayout(buildNotificationCustomLayout())
                        .build()
                }

                /* Run-3 #39 (defensive): verified against the
                   Media3 1.3.1 sources that both the Media3 stub
                   (MediaSessionStub) and the legacy stub
                   (MediaSessionLegacyStub) gate set/add-media-items
                   on COMMAND_SET_MEDIA_ITEM /
                   COMMAND_CHANGE_MEDIA_ITEMS before invoking these
                   callbacks, and trusted controllers are not granted
                   either command in onConnect above. Reject non-own
                   controllers here as well so the transport-only
                   boundary does not depend on that library-internal
                   enforcement. A failed future (not an empty list)
                   leaves the current queue untouched. Own
                   controllers keep the default behavior exactly. */
                override fun onAddMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>
                ): ListenableFuture<MutableList<MediaItem>> {
                    if (!isOwnController(controller)) {
                        return Futures.immediateFailedFuture(
                            SecurityException("Only Kuro may add media items")
                        )
                    }
                    return super<MediaSession.Callback>.onAddMediaItems(
                        mediaSession, controller, mediaItems
                    )
                }

                @OptIn(UnstableApi::class)
                override fun onSetMediaItems(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    mediaItems: MutableList<MediaItem>,
                    startIndex: Int,
                    startPositionMs: Long
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    if (!isOwnController(controller)) {
                        return Futures.immediateFailedFuture(
                            SecurityException("Only Kuro may set media items")
                        )
                    }
                    return super<MediaSession.Callback>.onSetMediaItems(
                        mediaSession, controller, mediaItems, startIndex, startPositionMs
                    )
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    if (!isOwnController(controller) && !isTrustedSystemController(controller)) {
                        return Futures.immediateFuture(
                            SessionResult(SessionResult.RESULT_ERROR_PERMISSION_DENIED)
                        )
                    }
                    when (customCommand.customAction) {
                        CUSTOM_ACTION_PLAY_CURRENT -> {
                            requestPlayCurrent()
                        }
                        CUSTOM_ACTION_FAVORITE -> {
                            toggleCurrentTrackFavoriteFromNotification()
                            updateNotificationCustomLayout()
                        }
                        CUSTOM_ACTION_REPEAT -> {
                            PlayerQueueManager.toggleRepeat()
                            syncExoRepeatMode()
                            updateNotificationCustomLayout()
                            syncNotificationAndWidgets()
                        }
                    }
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
            })
            .build()
        updateNotificationCustomLayout()

        serviceScope.launch {
            PlayerQueueManager.repeatMode.collect {
                runCatching {
                    syncExoRepeatMode()
                    scheduleQueuePersist()
                    updateNotificationCustomLayout()
                }
            }
        }
        serviceScope.launch {
            PlayerQueueManager.sleepTimerEndOfTrackState.collect {
                runCatching { syncExoRepeatMode() }
            }
        }
        serviceScope.launch {
            try {
                PlayerQueueManager.currentTrack.collect {
                    updateNotificationCustomLayout()
                }
            } catch (e: Exception) {
                Log.e(TAG, "currentTrack collector failed: ${e.message}")
            }
        }
        serviceScope.launch {
            /* Persist on index/mode changes too, not only queue
               list changes: auto-advance and toggles emit no new
               queue, so a process kill restored stale state. */
            combine(
                PlayerQueueManager.queueState,
                PlayerQueueManager.currentIndex,
                PlayerQueueManager.repeatMode,
                PlayerQueueManager.isShuffle
            ) { _, _, _, _ -> Unit }.collect {
                runCatching { scheduleQueuePersist() }
            }
        }
        /* Logout / account switch must stop playback and drop the queue even
           when no UI controller is connected to do it. Login from an
           anonymous session (previous fingerprint null) and re-authenticating
           as the same account keep the queue. */
        serviceScope.launch {
            try {
                val auth = AuthManager.getInstance()
                var lastGeneration = auth.currentAccountGeneration()
                var lastFingerprint = auth.currentAccountFingerprint()
                auth.authState.collect { account ->
                    val generation = auth.currentAccountGeneration()
                    if (generation == lastGeneration) return@collect
                    val previousFingerprint = lastFingerprint
                    val newFingerprint = auth.accountFingerprint(account)
                    lastGeneration = generation
                    lastFingerprint = newFingerprint
                    if (previousFingerprint != null && previousFingerprint != newFingerprint) {
                        servicePlayJob?.cancel()
                        queuePersistJob?.cancel()
                        pendingPlayCurrentRequest = false
                        try {
                            player?.stop()
                            player?.clearMediaItems()
                        } catch (_: Throwable) {}
                        PlayerQueueManager.setQueue(emptyList())
                        queuePopulatedThisProcess = true
                        /* Run-2 #24: same lock as persistQueueNow's
                           commit. Cancelling queuePersistJob does not
                           interrupt a persist already executing on IO;
                           the generation recheck under this lock is
                           what stops it writing after this clear. */
                        synchronized(queuePersistLock) {
                            runCatching {
                                getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE)
                                    .edit().clear().commit()
                            }
                        }
                        clearKuroWidgetState(this@PlaybackService)
                        updateNotificationCustomLayout()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "authState collector failed: ${e.message}")
            }
        }
        /* Removing the currently playing queue item must immediately switch*/
        /* audio to the new current track (or stop when the queue emptied).*/
        PlayerQueueManager.setCurrentTrackRemovedListener { newCurrent ->
            if (newCurrent != null) {
                requestPlayCurrent()
            } else {
                try {
                    player?.stop()
                    player?.clearMediaItems()
                } catch (_: Throwable) {}
                syncNotificationAndWidgets()
            }
        }
        try {
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                favSyncReceiver,
                android.content.IntentFilter(WIDGET_FAVORITES_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {}
    }

    private fun isCurrentTrackFavorite(): Boolean {
        val current = PlayerQueueManager.currentTrack.value
        val mediaId = current?.id?.takeIf { it.isNotBlank() }
            ?: player?.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }
            ?: return false
        /* Cached favorite ID set (efficiency #8): no full fav_list JSON
           parse per notification layout build / track transition. Null
           means no stored list or unreadable, so fall back to the
           track's own flag as before. */
        val favoriteIds = cachedFavoriteIds(this) ?: return current?.isFavorite == true
        return mediaId in favoriteIds
    }

    private fun buildNotificationCustomLayout(
        isFav: Boolean = isCurrentTrackFavorite(),
        repeatMode: Int = PlayerQueueManager.repeatMode.value
    ): List<CommandButton> {
        val favButton = CommandButton.Builder()
            .setDisplayName(getString(if (isFav) R.string.player_saved else R.string.player_save))
            .setIconResId(if (isFav) R.drawable.ic_widget_heart_filled else R.drawable.ic_widget_heart_outline)
            .setSessionCommand(SessionCommand(CUSTOM_ACTION_FAVORITE, Bundle.EMPTY))
            .build()

        val repeatIcon = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
            else -> R.drawable.ic_notif_repeat_off
        }
        val repeatButton = CommandButton.Builder()
            .setDisplayName("Repeat")
            .setIconResId(repeatIcon)
            .setSessionCommand(SessionCommand(CUSTOM_ACTION_REPEAT, Bundle.EMPTY))
            .build()

        return listOf(favButton, repeatButton)
    }

    private fun updateNotificationCustomLayout() {
        val session = mediaSession ?: return
        val isFav = isCurrentTrackFavorite()
        val repeatMode = PlayerQueueManager.repeatMode.value
        /* Efficiency #14: the repeat/current-track collectors and every
           player callback ask for a layout rebuild; setCustomLayout is an
           IPC to every controller, so skip it when nothing shown changed.
           A newly connecting controller still gets the layout from
           onConnect. */
        val mediaId = PlayerQueueManager.currentTrack.value?.id
            ?: player?.currentMediaItem?.mediaId
            ?: ""
        val signature = "$mediaId|$isFav|$repeatMode"
        if (signature == lastNotificationLayoutSignature) return
        lastNotificationLayoutSignature = signature
        session.setCustomLayout(buildNotificationCustomLayout(isFav, repeatMode))
    }

    /* Run-3 #22: trusted-controller favorite commands are
       single-flight and coalesced. The first toggle applies
       immediately (leading edge); toggles arriving while one is
       applying -- local JSON rewrite plus the authenticated like
       write -- collapse into at most one trailing toggle, applied
       no sooner than FAVORITE_TOGGLE_MIN_INTERVAL_MS after the
       previous one started. A second queued toggle for the same
       track cancels the queued one (parity), so a rapid burst can
       never queue unbounded JSON rewrites or remote writes, while
       an intentional like-then-unlike still lands. The snapshot
       is captured here on the main thread; the fav_list
       read-modify-write itself runs on Dispatchers.IO in
       applyFavoriteToggle, not on the calling thread. */
    private fun toggleCurrentTrackFavoriteFromNotification() {
        val generation = runCatching {
            AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        /* Captured with the generation, before any snapshot reads, so
           the pair describes one session. */
        val fingerprint = currentAccountFingerprint()
        val activePlayer = player
        val current = PlayerQueueManager.currentTrack.value
        val metadata = activePlayer?.currentMediaItem?.mediaMetadata
        /* Persisted snapshot only as a fallback, as before, but
           loaded lazily: the common path has a live track and does
           not need the extra prefs read/parse per command. */
        val persisted by lazy { loadPersistedTrack(this) }
        val id = current?.id?.takeIf { it.isNotBlank() }
            ?: activePlayer?.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }
            ?: persisted?.id
            ?: return
        val request = FavoriteToggleRequest(
            id = id,
            generation = generation,
            fingerprint = fingerprint,
            /* Never fall back to localConfiguration.uri here: that
               is the resolved signed stream URL, which must not be
               persisted into fav_list. The source watch URL from
               metadata extras / the persisted track is enough.
               L2: drop a signed googlevideo URL from any candidate
               (legacy snapshot/queue included). */
            url = sanitizedPersistedTrackUrl(
                current?.url?.takeIf { it.isNotBlank() }
                    ?: metadata?.extras?.getString(WIDGET_SOURCE_URL_KEY)
                        ?.takeIf { it.isNotBlank() }
                    ?: persisted?.url?.takeIf { it.isNotBlank() },
                id
            ),
            title = current?.title?.takeIf { it.isNotBlank() }
                ?: metadata?.title?.toString()
                ?: persisted?.title.orEmpty(),
            artist = current?.artist?.takeIf { it.isNotBlank() }
                ?: metadata?.artist?.toString()
                ?: persisted?.artist.orEmpty(),
            thumbnailUrl = current?.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: metadata?.artworkUri?.toString()
                ?: persisted?.thumbnailUrl.orEmpty(),
            durationSeconds = current?.durationSeconds?.takeIf { it > 0L }
                ?: (activePlayer?.duration?.takeIf { it > 0 }?.div(1000L))
                ?: persisted?.durationSeconds ?: 0L
        )

        if (favoriteToggleJob?.isActive == true) {
            queuedFavoriteToggle = if (queuedFavoriteToggle?.id == id) {
                null
            } else {
                request
            }
            return
        }
        favoriteToggleJob = serviceScope.launch {
            try {
                var next: FavoriteToggleRequest? = request
                while (true) {
                    val currentRequest = next ?: break
                    val startedAtMs = android.os.SystemClock.elapsedRealtime()
                    applyFavoriteToggle(currentRequest)
                    val pending = queuedFavoriteToggle
                    queuedFavoriteToggle = null
                    next = pending
                    if (pending != null) {
                        val elapsedMs =
                            android.os.SystemClock.elapsedRealtime() - startedAtMs
                        val remainingMs = FAVORITE_TOGGLE_MIN_INTERVAL_MS - elapsedMs
                        if (remainingMs > 0L) delay(remainingMs)
                        /* A toggle queued during the spacing delay
                           coalesces with the pending one the same
                           way: same track cancels, otherwise the
                           newest request wins. */
                        val queuedDuringDelay = queuedFavoriteToggle
                        queuedFavoriteToggle = null
                        if (queuedDuringDelay != null) {
                            next = if (queuedDuringDelay.id == pending.id) {
                                null
                            } else {
                                queuedDuringDelay
                            }
                        }
                    }
                }
            } finally {
                favoriteToggleJob = null
                queuedFavoriteToggle = null
            }
        }
    }

    private suspend fun applyFavoriteToggle(request: FavoriteToggleRequest) {
        val id = request.id
        val generation = request.generation
        val fingerprint = request.fingerprint
        /* Run-2 residual #30: never read, merge or retag a fav_list
           tagged for a different (or since logged-out) account — the
           same dropStaleFavorites pattern the widget toggle uses. A
           stale list is deleted before it can be adopted; untagged
           rows are anonymous/local favorites and stay.
           The whole read-modify-write runs under FavoritesStoreLock,
           the lock the ViewModel's logout clear and favorites writer
           also hold, and the generation/fingerprint is rechecked
           inside it before the drop and again before the write. The
           check-and-apply is therefore atomic against that clear:
           this toggle either lands before the clear (which removes
           it) or sees the new session and writes nothing -- it can
           no longer apply() the previous account's list after the
           clear, nor delete/retag the next account's list.
           Run-3 #22: the JSON parse/rewrite runs on Dispatchers.IO;
           a null result means the session changed and nothing was
           written. */
        val prefs = getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)
        val isNowLiked = withContext(Dispatchers.IO) {
            synchronized(FavoritesStoreLock.lock) {
                if (!isQueuePersistGenerationCurrent(generation, fingerprint)) {
                    return@synchronized null
                }
                val storedFp = prefs.getString("fav_account_fp", null)?.takeIf { it.isNotBlank() }
                val array = if (storedFp != null && storedFp != fingerprint) {
                    if (!isQueuePersistGenerationCurrent(generation, fingerprint)) {
                        return@synchronized null
                    }
                    prefs.edit().remove("fav_list").remove("fav_account_fp").commit()
                    invalidateFavoriteIdsCache()
                    JSONArray()
                } else {
                    /* L7: guarded parse; corrupt/over-budget fails
                       closed to empty instead of overflowing the stack
                       inside the favorites lock. */
                    parsePersistedTrackArray(prefs.getString("fav_list", "[]"))
                        ?: JSONArray()
                }
                val match = (0 until array.length()).firstOrNull {
                    array.optJSONObject(it)?.optString("id") == id
                }
                val liked = match == null
                if (match != null) {
                    /* L2: carried-over entries are url-sanitized so a
                       legacy signed googlevideo URL is not re-persisted;
                       non-object entries drop instead of throwing. */
                    val next = sanitizedFavoriteEntries(array, excludeIndex = match)
                    if (!isQueuePersistGenerationCurrent(generation, fingerprint)) {
                        return@synchronized null
                    }
                    prefs.edit().putString("fav_list", next.toString())
                        .putString("fav_account_fp", fingerprint.orEmpty()).apply()
                } else {
                    val newEntry = JSONObject().apply {
                        put("id", id)
                        put("url", request.url)
                        put("title", request.title)
                        put("artist", request.artist)
                        put("thumbnailUrl", request.thumbnailUrl)
                        put("durationSeconds", request.durationSeconds)
                    }
                    val next = JSONArray()
                    next.put(newEntry)
                    val carried = sanitizedFavoriteEntries(array)
                    for (index in 0 until carried.length()) {
                        next.put(carried.getJSONObject(index))
                    }
                    if (!isQueuePersistGenerationCurrent(generation, fingerprint)) {
                        return@synchronized null
                    }
                    prefs.edit().putString("fav_list", next.toString())
                        .putString("fav_account_fp", fingerprint.orEmpty()).apply()
                }
                invalidateFavoriteIdsCache()
                liked
            }
        } ?: return

        val current = PlayerQueueManager.currentTrack.value
        if (current != null && current.id == id) {
            PlayerQueueManager.updateCurrentTrack(current.copy(isFavorite = isNowLiked))
        }
        sendBroadcast(Intent(WIDGET_FAVORITES_CHANGED).setPackage(packageName))
        updateNotificationCustomLayout()
        syncNotificationAndWidgets()
        /* Awaited (it switches to IO itself) so the coalescing
           window covers the authenticated write: the next applied
           toggle cannot race this one server-side. */
        repository.setTrackLikeStatus(id, isLiked = isNowLiked, expectedGeneration = generation)
    }

    private fun currentAccountFingerprint(): String? = runCatching {
        AuthManager.getInstance().currentAccountFingerprint()
    }.getOrNull()

    /* State-change sync (play/pause, seek, track change, repeat,
       favorite): persist the widget snapshot and full-render the widgets.
       Throttled leading+trailing (SYNC_MIN_INTERVAL_MS) so a burst of
       player callbacks for one transition does this once immediately and
       once with the settled state, not once per callback. The trailing
       sync always reads the latest player state, so the final position /
       playing flag is what lands in the snapshot. */
    private fun syncNotificationAndWidgets() {
        val now = android.os.SystemClock.elapsedRealtime()
        val elapsed = now - lastSyncMs
        if (lastSyncMs == 0L || elapsed >= SYNC_MIN_INTERVAL_MS) {
            lastSyncMs = now
            performSyncNotificationAndWidgets()
            return
        }
        if (pendingSyncJob?.isActive == true) return
        pendingSyncJob = serviceScope.launch {
            delay(SYNC_MIN_INTERVAL_MS - elapsed)
            pendingSyncJob = null
            lastSyncMs = android.os.SystemClock.elapsedRealtime()
            performSyncNotificationAndWidgets()
        }
    }

    private fun performSyncNotificationAndWidgets() {
        val activePlayer = player ?: return
        updateNotificationCustomLayout()
        persist(this@PlaybackService, activePlayer)
        serviceScope.launch(Dispatchers.IO) {
            updateKuroWidgets(this@PlaybackService)
        }
        updateWidgetProgressTicker()
    }

    /* Widget progress is not a live player binding and appwidget
       updatePeriodMillis is 0, so without this ticker the bar only moved
       when some unrelated playback-state callback happened to re-persist
       the position, which is why it usually sat at 0 while a song played.
       Efficiency #1: the tick is a partial update from in-memory player
       state only — no persist(), no favorite JSON parse, no account
       fingerprint, no SharedPreferences write per second. The persisted
       snapshot is written by syncNotificationAndWidgets on play/pause,
       seek, and track change. Ticks are skipped while the screen is off
       (nobody can see the widget) and while no widget is placed, with a
       slower re-check so progress resumes shortly after unlock or after
       a widget is added. Pause/end/idle stops the ticker after the sync
       has written the final position. */
    private fun updateWidgetProgressTicker() {
        val activePlayer = player
        val shouldTick = activePlayer != null &&
            activePlayer.playWhenReady &&
            activePlayer.mediaItemCount > 0 &&
            (activePlayer.playbackState == Player.STATE_READY ||
                activePlayer.playbackState == Player.STATE_BUFFERING)
        if (!shouldTick) {
            widgetProgressJob?.cancel()
            widgetProgressJob = null
            return
        }
        if (widgetProgressJob?.isActive == true) return
        widgetProgressJob = serviceScope.launch {
            var lastSentPositionMs = -1L
            var lastSentDurationMs = -1L
            while (true) {
                delay(1_000L)
                val currentPlayer = player ?: break
                if (!currentPlayer.playWhenReady ||
                    currentPlayer.mediaItemCount == 0 ||
                    (currentPlayer.playbackState != Player.STATE_READY &&
                        currentPlayer.playbackState != Player.STATE_BUFFERING)
                ) {
                    break
                }
                if (powerManager?.isInteractive == false || !hasKuroWidgets(this@PlaybackService)) {
                    /* Force a send on resume even if the position froze
                       (long buffering) while ticks were skipped. */
                    lastSentPositionMs = -1L
                    delay(WIDGET_TICKER_IDLE_RECHECK_MS)
                    continue
                }
                /* Snapshot on the main thread (media3 objects are
                   main-only), then send the partial update off it. The
                   metadata duration fallback mirrors persist(): player
                   duration is TIME_UNSET until the timeline is ready. */
                val metadataDurationMs = currentPlayer.currentMediaItem?.mediaMetadata
                    ?.extras?.getLong("duration_ms", 0L) ?: 0L
                val durationMs = currentPlayer.duration.takeIf { it > 0 }
                    ?: metadataDurationMs.takeIf { it > 0 }
                    ?: 0L
                val positionMs = currentPlayer.currentPosition.coerceAtLeast(0L)
                    .let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }
                val playing = currentPlayer.playWhenReady
                /* Buffering stall: the progress views would not change,
                   so skip the partial-update IPC entirely. */
                if (positionMs == lastSentPositionMs && durationMs == lastSentDurationMs) continue
                lastSentPositionMs = positionMs
                lastSentDurationMs = durationMs
                withContext(Dispatchers.IO) {
                    /* Partial progress-only update: the compact widget
                       background is a full-bleed artwork bitmap and must
                       not be re-sent every second. */
                    updateKuroWidgetProgress(this@PlaybackService, positionMs, durationMs, playing)
                }
            }
            widgetProgressJob = null
        }
    }

    /* Efficiency #10: stable SimpleCache key per track. The default
       key is the signed stream URL, which changes every session, so
       cached spans almost never hit across restarts. The key must
       still identify the exact byte stream: track id + itag (the
       format/bitrate selector inside the signed URL) + mime.
       Run-3 #23: without a numeric itag we cannot prove two
       resolves are the same format, so fall back to a SHA-256 hash
       bound to track id + the exact URL + mime instead of
       returning null -- a null key made SimpleCache persist the
       full signed URL as its index key. The hash keeps spans from
       different encodings apart and stores nothing sensitive; it
       simply will not hit across sessions, exactly like the old
       default URL key. This function therefore never returns
       null, so no caller can fall back to the signed URL key. */
    private fun streamCustomCacheKey(trackId: String, streamUrl: String, mimeType: String?): String {
        val itag = runCatching { Uri.parse(streamUrl).getQueryParameter("itag") }
            .getOrNull()
            ?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
        if (itag != null && trackId.isNotBlank()) {
            val safeTrackId = trackId.replace(UNSAFE_CACHE_KEY_TRACK_CHARS, "_")
            val safeMime = mimeType.orEmpty().replace(UNSAFE_CACHE_KEY_MIME_CHARS, "_")
            return "kuro-stream:$safeTrackId:$itag:$safeMime"
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$trackId\n$streamUrl\n${mimeType.orEmpty()}".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
        return "kuro-stream-hash:$hex"
    }

    private fun buildTrackMediaMetadata(track: Track): MediaMetadata {
        val artworkUrl = track.thumbnailUrlForDisplay(512).ifBlank { track.highResThumbnailUrl }
        return MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.artist)
            .setArtworkUri(if (artworkUrl.isNotBlank()) Uri.parse(artworkUrl) else null)
            .setDisplayTitle(track.title)
            .setExtras(Bundle().apply {
                /* L2: the source extra feeds persisted snapshot/
                   favorites, so it never carries a signed
                   googlevideo URL from a legacy track. */
                putString(WIDGET_SOURCE_URL_KEY, sanitizedPersistedTrackUrl(track.url, track.id))
                putString("track_id", track.id)
                putLong("duration_ms", track.durationSeconds.coerceAtLeast(0L) * 1000L)
            })
            .build()
    }

    private fun isWorkInFlight(): Boolean =
        servicePlayJob?.isActive == true ||
            restoringSessionGuard.get() ||
            pendingPlayCurrentRequest

    /* Nothing a started/foreground service needs to stay alive for:
       no item loaded (or an idle, not-playing player) and no
       resolve/restore still running. A paused loaded item is NOT
       nothing -- its session/notification survive the pause
       timeout detached, as before. */
    private fun hasNothingToProtect(activePlayer: Player?): Boolean =
        !isWorkInFlight() &&
            (activePlayer == null ||
                activePlayer.mediaItemCount == 0 ||
                (activePlayer.playbackState == Player.STATE_IDLE &&
                    !activePlayer.playWhenReady))

    /* Batch 4: pay the startForegroundService debt immediately.
       The service is exported, so any app can start it with
       startForegroundService() and an arbitrary action; the
       framework then requires startForeground() within a few
       seconds and stopSelf() does NOT discharge that debt
       (Android 12+ kills the process with
       ForegroundServiceDidNotStartInTimeException). The start
       intent itself is never executed (no verifiable sender), so
       the only safe answer is a placeholder foreground
       notification on the media notification's id/channel:
       Media3 replaces it as soon as playback is ongoing, and the
       pause timeout below detaches it (paused item) or removes
       it and stops the service (nothing to protect). A plain
       startService() from our own UI takes the same path -- it
       is indistinguishable from a forged foreground start -- so
       the placeholder can briefly stand in for the media
       notification while a track resolves. */
    private fun enterForegroundPlaceholder() {
        val title = PlayerQueueManager.currentTrack.value?.title
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_name)
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_EXPAND_PLAYER, true)
        }
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    1,
                    openAppIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        /* A background startService() with no foreground debt can
           be refused foreground promotion on Android 12+; that
           refusal must not crash a service that was only bound /
           started in the background. When a real
           startForegroundService debt exists and promotion is
           refused, the framework kills the process either way. */
        runCatching { startForeground(NOTIFICATION_ID, notification) }
            .onSuccess { foregroundNotificationDetached = false }
            .onFailure {
                Log.w(TAG, "Unable to enter foreground: ${it.javaClass.simpleName}")
            }
    }

    @OptIn(UnstableApi::class)
    private fun updatePauseTimeout(targetPlayer: Player) {
        val isPausedOrEnded = !targetPlayer.playWhenReady ||
            targetPlayer.playbackState == Player.STATE_ENDED ||
            targetPlayer.playbackState == Player.STATE_IDLE
        if (isPausedOrEnded) {
            if (pauseTimeoutJob == null) {
                val job = serviceScope.launch {
                    delay(PAUSE_TIMEOUT_MS)
                    if (pauseTimeoutJob === coroutineContext[Job]) {
                        pauseTimeoutJob = null
                    }
                    val activePlayer = player
                    val playbackOngoing = activePlayer != null &&
                        activePlayer.mediaItemCount > 0 &&
                        activePlayer.playWhenReady &&
                        (activePlayer.playbackState == Player.STATE_BUFFERING ||
                            activePlayer.playbackState == Player.STATE_READY)
                    if (playbackOngoing) {
                        foregroundNotificationDetached = false
                        return@launch
                    }
                    /* A resolve/restore that outlived the timeout
                       keeps its foreground protection; re-arm
                       instead of detaching under it. */
                    if (isWorkInFlight()) {
                        activePlayer?.let { updatePauseTimeout(it) }
                        return@launch
                    }
                    if (hasNothingToProtect(activePlayer)) {
                        /* Batch 4: an idle started service (forged
                           foreground start, widget tap with nothing
                           to restore, sticky restart) must not
                           linger as a zombie: remove the
                           placeholder and stop. A bound controller
                           keeps the instance until it unbinds. */
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            stopForeground(STOP_FOREGROUND_REMOVE)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(true)
                        }
                        foregroundNotificationDetached = true
                        stopSelf()
                    } else {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                            stopForeground(STOP_FOREGROUND_DETACH)
                        } else {
                            @Suppress("DEPRECATION")
                            stopForeground(false)
                        }
                        foregroundNotificationDetached = true
                        /* The detached notification may be the
                           placeholder from a forged/unknown start
                           (no media controls). Ask Media3 to
                           re-post the real media notification,
                           now non-foreground, so the paused
                           session keeps its controls. */
                        runCatching {
                            mediaSession?.let { onUpdateNotification(it, false) }
                        }
                    }
                }
                pauseTimeoutJob = job
                /* Release the slot when this job finishes so a later pause can*/
                /* detach again; identity check keeps a newer job from being cleared.*/
                job.invokeOnCompletion {
                    if (pauseTimeoutJob === job) {
                        pauseTimeoutJob = null
                    }
                }
            }
        } else {
            pauseTimeoutJob?.cancel()
            pauseTimeoutJob = null
            /* Playing again: Media3's notification provider puts
               the service back in foreground. */
            foregroundNotificationDetached = false
        }
    }

    private var lastPreviousTapWallMs = 0L

    private fun handlePreviousOrRestart() {
        val activePlayer = player ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        val isDoubleTap = (now - lastPreviousTapWallMs) <= 3500L
        lastPreviousTapWallMs = now

        /* Combine wall-clock double-tap detection with the actual playback position:*/
        /* if the user is already well into the track, a single press restarts it and a*/
        /* second press (within the window) goes to previous. Near the start, always*/
        /* treat the press as "previous".*/
        if (!isDoubleTap && activePlayer.currentPosition > 3000L) {
            activePlayer.seekTo(0L)
            syncNotificationAndWidgets()
            return
        }

        val prevTrack = PlayerQueueManager.getPreviousTrack()
        if (prevTrack != null) {
            userPauseIntent = false
            playTrack(prevTrack)
        } else {
            activePlayer.seekTo(0L)
            if (!activePlayer.playWhenReady) {
                activePlayer.play()
            }
            syncNotificationAndWidgets()
        }
    }

    private fun advanceToNextTrack(userInitiated: Boolean, isErrorRecovery: Boolean = false) {
        /* An explicit next press is a play intent even if paused. */
        if (userInitiated) userPauseIntent = false
        val nextTrack = PlayerQueueManager.getNextTrack(userInitiated = userInitiated, isErrorRecovery = isErrorRecovery)
        if (nextTrack != null) {
            playTrack(nextTrack)
            return
        }
        val current = PlayerQueueManager.currentTrack.value ?: loadPersistedTrack(this)?.also {
            PlayerQueueManager.playTrack(it, listOf(it))
        }
        if (current == null) {
            notifyPlaybackStalled()
            return
        }
        /* Error recovery must stay offline: never fan out into radio/trending*/
        /* fetches while the player is already failing, otherwise a single broken*/
        /* stream cascades into 8+ back-to-back network requests.*/
        if (isErrorRecovery) {
            notifyPlaybackStalled()
            return
        }
        val generation = runCatching {
            AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        fun stillSameAccount(): Boolean = generation == null || runCatching {
            AuthManager.getInstance().isCurrentAccountGeneration(generation)
        }.getOrDefault(false)
        val advanceFromTrackId = current.id
        val advanceGeneration = ++playRequestGeneration
        servicePlayJob?.cancel()
        servicePlayJob = serviceScope.launch {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            val resolveLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "kuro:playback_advance")?.apply {
                setReferenceCounted(false)
                runCatching { acquire(25_000L) }
            }
            try {
                val backoffMs = errorRetryBackoffMs(PlayerQueueManager.consecutiveErrors.value)
                if (backoffMs > 0L) delay(backoffMs)
                val radioTracks = withContext(Dispatchers.IO) {
                    repository.getRadioTracks(current.id)
                }.filter { it.id != current.id }
                /* Batch 2: stale radio fetch (user skipped, cleared,
                   or paused meanwhile) must not advance or resurrect
                   playback. Appending to a live queue is harmless;
                   advancing against intent is not. */
                val radioStillWanted =
                    PlayerQueueManager.currentTrack.value?.id == advanceFromTrackId &&
                        advanceGeneration == playRequestGeneration
                if (radioTracks.isNotEmpty() && stillSameAccount() && radioStillWanted) {
                    appendUniqueRadioTracks(radioTracks)
                    if (userPauseIntent && !userInitiated) return@launch
                    val fetchedNext = PlayerQueueManager.getNextTrack(userInitiated = userInitiated, isErrorRecovery = isErrorRecovery)
                    if (fetchedNext != null) {
                        playTrack(fetchedNext)
                        return@launch
                    }
                }
                val fallbackPool = withContext(Dispatchers.IO) {
                    repository.getTrendingTracks()
                }.filter { it.id != current.id }
                val fallbackStillWanted =
                    PlayerQueueManager.currentTrack.value?.id == advanceFromTrackId &&
                        advanceGeneration == playRequestGeneration
                if (fallbackPool.isNotEmpty() && stillSameAccount() && fallbackStillWanted) {
                    appendUniqueRadioTracks(fallbackPool)
                    if (userPauseIntent && !userInitiated) return@launch
                    val fallbackNext = PlayerQueueManager.getNextTrack(userInitiated = userInitiated, isErrorRecovery = isErrorRecovery)
                    if (fallbackNext != null) {
                        playTrack(fallbackNext)
                        return@launch
                    }
                }
                /* Radio AND trending produced nothing playable: signal the UI so*/
                /* the skip spinner is released instead of hanging forever.*/
                notifyPlaybackStalled()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error advancing to next radio track: ${e.message}")
                notifyPlaybackStalled(advanceGeneration)
            } finally {
                runCatching { if (resolveLock?.isHeld == true) resolveLock.release() }
            }
        }
    }

    /* Exo repeat is ONE only when queue repeat-one AND no
       end-of-track sleep timer is armed; with sleep armed Exo
       repeat stays OFF so STATE_ENDED fires at the real end and
       the timer pauses there without a repeat blip. */
    private fun syncExoRepeatMode() {
        val exo = exoPlayerRef ?: return
        exo.repeatMode = if (
            PlayerQueueManager.repeatMode.value == Player.REPEAT_MODE_ONE &&
            !PlayerQueueManager.sleepTimerEndOfTrack
        ) {
            Player.REPEAT_MODE_ONE
        } else {
            Player.REPEAT_MODE_OFF
        }
    }

    private fun notifyPlaybackStalled(generation: Long? = null) {
        if (generation != null && generation != playRequestGeneration) return
        Log.w(TAG, "Playback stalled: no next track could be resolved")
        /* Terminal: pause whatever stale item is still loaded so
           its ENDED cannot keep burning the queue. */
        userPauseIntent = true
        try {
            exoPlayerRef?.pause()
        } catch (_: Throwable) {}
        syncNotificationAndWidgets()
        try {
            sendBroadcast(Intent(ACTION_PLAYBACK_STALLED).setPackage(packageName))
        } catch (_: Throwable) {}
    }

    /* Single entry point for "resolve + play the current queue track". When the*/
    /* restore guard is already held the request is deferred instead of dropped,*/
    /* so removing the currently playing queue item cannot leave stale audio.*/
    private fun requestPlayCurrent() {
        if (!restoringSessionGuard.compareAndSet(false, true)) {
            pendingPlayCurrentRequest = true
            return
        }
        try {
            startPlayCurrent()
        } finally {
            releaseRestoreGuard()
        }
    }

    private fun startPlayCurrent() {
        userPauseIntent = false
        val current = PlayerQueueManager.currentTrack.value ?: return
        /* Dedupe overlapping requests (service listener + UI custom command)*/
        /* that target the track already being resolved.*/
        if (servicePlayJob?.isActive == true && lastRequestedPlayTrackId == current.id) return
        playTrack(current)
    }

    private fun releaseRestoreGuard() {
        restoringSessionGuard.set(false)
        if (!pendingPlayCurrentRequest) return
        /* Only clear the pending flag once this caller actually wins the guard;*/
        /* otherwise leave it for the thread that holds it to serve later.*/
        if (!restoringSessionGuard.compareAndSet(false, true)) return
        pendingPlayCurrentRequest = false
        try {
            startPlayCurrent()
        } finally {
            restoringSessionGuard.set(false)
        }
    }

    private fun isStreamUrlInvalidError(error: PlaybackException): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) {
                val code = cause.responseCode
                return code == 403 || code == 404 || code == 410
            }
            if (cause is java.io.FileNotFoundException) return true
            cause = cause.cause
        }
        val message = error.message.orEmpty()
        return message.contains("403") || message.contains("404") || message.contains("410") ||
            message.contains("Response code", ignoreCase = true)
    }

    private fun errorRetryBackoffMs(failureCount: Int): Long {
        return when {
            failureCount <= 0 -> 0L
            failureCount == 1 -> 800L
            failureCount == 2 -> 1_600L
            failureCount == 3 -> 3_200L
            else -> 6_400L
        }
    }

    /* Efficiency #9: append radio tracks as ONE queue emission with a
       hard cap, via PlayerQueueManager.addAllToQueue. That API appends
       atomically under the queue lock and preserves playbackHistory
       and the existing shuffle deck (the previous setQueue publish
       cleared prev-history and regenerated the deck, breaking
       shuffle/prev after every radio append). The cap only trims
       played history / limits radio additions; upcoming user tracks
       are never dropped. */
    private fun appendUniqueRadioTracks(candidates: List<Track>) {
        if (candidates.isEmpty()) return
        /* Serialize append+dedupe: without this, the delayed prefetch job and*/
        /* the auto-advance path can each compute a "unique" set from the same*/
        /* stale queue snapshot and append the same tracks twice.*/
        synchronized(radioAppendLock) {
            /* Recompute once if the queue changed under us (user edit
               from the UI) so dedupe runs against the fresh queue.
               addAllToQueue itself is atomic and never clobbers a
               concurrent edit, so a second change only risks a
               duplicate radio track, never a lost user edit. */
            repeat(2) { attempt ->
                val currentQ = PlayerQueueManager.queueState.value
                val existingIds = currentQ.mapTo(HashSet()) { it.id }
                val existingTitles = currentQ.mapNotNullTo(HashSet()) {
                    com.ayashii.kuro.data.native.KuroNativeCore.normalizeSongTitleKey(it.title).takeIf(String::isNotEmpty)
                }
                val uniqueRadio = candidates.filter { cand ->
                    if (cand.id in existingIds) false
                    else {
                        val tk = com.ayashii.kuro.data.native.KuroNativeCore.normalizeSongTitleKey(cand.title)
                        tk.isEmpty() || existingTitles.add(tk)
                    }
                }
                if (uniqueRadio.isEmpty()) return
                if (attempt == 0 &&
                    PlayerQueueManager.queueState.value !== currentQ
                ) {
                    return@repeat
                }
                PlayerQueueManager.addAllToQueue(
                    uniqueRadio,
                    maxQueueSize = MAX_QUEUE_SIZE,
                    minHistoryKeep = MIN_QUEUE_HISTORY_KEEP
                )
                return
            }
        }
    }

    private fun playTrack(track: Track) {
        val requestGeneration = ++playRequestGeneration
        val generation = runCatching {
            AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        servicePlayJob?.cancel()
        lastFallbackTriedTrackId = null
        lastRequestedPlayTrackId = track.id
        PlayerQueueManager.updateCurrentTrack(track)
        servicePlayJob = serviceScope.launch {
            val pm = getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager
            val playLock = pm?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "kuro:playback_resolve")?.apply {
                setReferenceCounted(false)
                runCatching { acquire(25_000L) }
            }
            try {
                val quality = SettingsManager.getInstance().audioQuality.value
                val offlineMgr = OfflineMusicManager.getInstance(this@PlaybackService)
                val offlineAudio = offlineMgr.getLocalAudioInfo(track.id)
                val offlineUri = offlineAudio?.first
                val offlineThumbUri = offlineMgr.getLocalThumbnailUri(track.id)
                /* Efficiency #5: artwork resolution (a HEAD probe for
                   maxresdefault) must never gate playback. The track is
                   published with its existing thumbnail and setMediaItem
                   runs as soon as the stream resolves; the upgraded
                   artwork is applied asynchronously below. Tradeoff:
                   the cover/background color may upgrade once shortly
                   after playback starts instead of delaying audio by
                   up to the probe timeout. */
                val resolved = if (offlineAudio != null) {
                    com.ayashii.kuro.data.remote.ResolvedStream(url = offlineAudio.first, mimeType = offlineAudio.second)
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching { repository.getAudioStream(track.url, quality) }.getOrNull()
                    }
                }
                if (resolved == null) {
                    if (requestGeneration != playRequestGeneration ||
                        PlayerQueueManager.currentTrack.value?.id != track.id
                    ) {
                        return@launch
                    }
                    Log.e(TAG, "Failed to resolve stream for ${track.title}")
                    try {
                        repository.evictStreamUrl(track.url)
                    } catch (_: Throwable) {}
                    val errorCount = PlayerQueueManager.recordPlaybackFailure()
                    if (errorCount < 5) {
                        delay(300L)
                        advanceToNextTrack(userInitiated = false, isErrorRecovery = true)
                    } else {
                        /* Bounded: tell the UI instead of hanging. */
                        notifyPlaybackStalled(requestGeneration)
                    }
                    return@launch
                }

                if (PlayerQueueManager.currentTrack.value?.id != track.id) {
                    return@launch
                }

                val updatedTrack = track.copy(
                    thumbnailUrl = offlineThumbUri ?: track.thumbnailUrl,
                    streamUrl = resolved.url,
                    mimeType = resolved.mimeType
                )
                PlayerQueueManager.updateCurrentTrack(updatedTrack)
                /* History and YouTube reporting belong to the account that
                   started this track; after a switch the history was just
                   cleared and must not be repopulated by this resolve. */
                val stillSameAccount = generation == null || runCatching {
                    AuthManager.getInstance().isCurrentAccountGeneration(generation)
                }.getOrDefault(false)
                /* Batch 2: pause/stop pressed during resolve wins.
                   The item still loads so pressing play resumes the
                   chosen track, but it does not start by itself and
                   is not recorded as played. */
                val shouldPlay = !userPauseIntent &&
                    requestGeneration == playRequestGeneration
                if (stillSameAccount && shouldPlay) {
                    HistoryStore.getInstance(this@PlaybackService).recordTrackPlayed(updatedTrack)
                }
                if (offlineUri == null && stillSameAccount && AuthManager.getInstance().isLoggedIn()) {
                    /* Efisiensi batch 1: reporting (POST /player + 2 ping)
                       ditunda 30 dtk dan hanya dikirim bila track yang
                       sama masih diputar; skip dini tidak membayarnya,
                       dan watchtime et=30 jadi jujur. */
                    launch(Dispatchers.IO) {
                        delay(30_000L)
                        if (PlayerQueueManager.currentTrack.value?.id == updatedTrack.id &&
                            AuthManager.getInstance().isLoggedIn()
                        ) {
                            runCatching {
                                repository.reportPlaybackToYouTubeMusic(updatedTrack.id, generation)
                            }
                        }
                    }
                }

                val metadata = buildTrackMediaMetadata(updatedTrack)

                val builder = MediaItem.Builder()
                    .setMediaId(updatedTrack.id)
                    .setUri(resolved.url)
                    .setMediaMetadata(metadata)
                if (!resolved.mimeType.isNullOrBlank()) {
                    builder.setMimeType(resolved.mimeType)
                }
                if (offlineUri == null) {
                    builder.setCustomCacheKey(
                        streamCustomCacheKey(updatedTrack.id, resolved.url, resolved.mimeType)
                    )
                }

                player?.run {
                    setMediaItem(builder.build())
                    prepare()
                    playWhenReady = shouldPlay
                }
                loadedGeneration = requestGeneration
                syncNotificationAndWidgets()

                if (offlineAudio == null) {
                    /* Artwork upgrade follows asynchronously; cancelling
                       servicePlayJob on the next track aborts the probe.
                       Only the published track is updated — the playing
                       MediaItem is left untouched so playback cannot be
                       disturbed, and the notification keeps the initial
                       (already display-sized) artwork for this track. */
                    launch(Dispatchers.IO) {
                        val bestThumb = withTimeoutOrNull(3_000L) {
                            runCatching { repository.resolveBestThumbnail(track) }.getOrNull()
                        }
                        if (!bestThumb.isNullOrBlank() && bestThumb != updatedTrack.thumbnailUrl) {
                            withContext(Dispatchers.Main) {
                                val current = PlayerQueueManager.currentTrack.value
                                if (current?.id == track.id) {
                                    PlayerQueueManager.updateCurrentTrack(
                                        current.copy(thumbnailUrl = bestThumb)
                                    )
                                }
                            }
                        }
                    }
                }

                if (offlineUri == null) {
                launch(Dispatchers.IO) {
                    try {
                        delay(2800L)
                        val queueSnapshot = PlayerQueueManager.queueState.value
                        val curIdx = PlayerQueueManager.currentIndex.value
                        val remaining = queueSnapshot.size - curIdx
                        if (queueSnapshot.size <= 2 || remaining <= 3) {
                            val radioTracks = repository.getRadioTracks(track.id)
                            /* Never append a previous account's radio queue
                               into the queue that replaced it. */
                            val stillSameAccount = generation == null || runCatching {
                                AuthManager.getInstance().isCurrentAccountGeneration(generation)
                            }.getOrDefault(false)
                            if (radioTracks.isNotEmpty() && stillSameAccount &&
                                PlayerQueueManager.currentTrack.value?.id == track.id
                            ) {
                                appendUniqueRadioTracks(radioTracks)
                            }
                        }
                        delay(1500L)
                        /* Prefetch only when the queue-next track is
                           really what plays next and playback is
                           actually headed there: shuffle picks from
                           its deck (not index+1), repeat-one replays
                           the current track, and a paused player may
                           never advance. playWhenReady is read on the
                           main thread; the queue state is StateFlow. */
                        val prefetchWorthwhile =
                            !PlayerQueueManager.isShuffle.value &&
                                PlayerQueueManager.repeatMode.value != Player.REPEAT_MODE_ONE &&
                                withContext(Dispatchers.Main) {
                                    player?.playWhenReady == true
                                }
                        val updatedQueue = PlayerQueueManager.queueState.value
                        val nextIdx = PlayerQueueManager.currentIndex.value + 1
                        if (prefetchWorthwhile && nextIdx in updatedQueue.indices) {
                            val nextTrack = updatedQueue[nextIdx]
                            if (!offlineMgr.isDownloaded(nextTrack.id)) {
                                /* Prefetch warm-up: getAudioStreamUrl stores the resolved URL in the*/
                                /* repository's streamUrlCache (keyed "$url#$quality#$subQuality"),*/
                                /* so the upcoming next-track resolve hits the cache.*/
                                /* Stale guard: skip when the user already skipped to another track*/
                                /* (thread-safe StateFlow read instead of cross-thread player access).*/
                                val stillCurrentId = PlayerQueueManager.currentTrack.value?.id
                                if (stillCurrentId == track.id) {
                                    repository.getAudioStreamUrl(nextTrack.url, quality)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                /* Run-3 #37: class only; messages/throwables on the
                   playback path can embed the signed stream URI. */
                Log.e(TAG, "Error playing track: ${e.javaClass.simpleName}")
            } finally {
                runCatching { if (playLock?.isHeld == true) playLock.release() }
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.playback_channel_desc)
                setShowBadge(false)
            }
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager?.createNotificationChannel(channel)
        }
    }

    private fun restoreLastSessionAndPlay() {
        /* Atomic check-and-set: both restoreLastSessionAndPlay() and*/
        /* ACTION_PLAY_CURRENT (when mediaItemCount == 0) can race here; the*/
        /* compareAndSet guard below lets only one path resolve+play.*/
        if (!restoringSessionGuard.compareAndSet(false, true)) return
        val restoreGeneration = ++playRequestGeneration
        servicePlayJob?.cancel()
        servicePlayJob = serviceScope.launch {
            try {
                restorePersistedQueueIfNeeded()
                val persistedQueueTrack = PlayerQueueManager.currentTrack.value
                val rawTrack = persistedQueueTrack ?: loadPersistedTrack(this@PlaybackService) ?: return@launch
                val offlineMgr = OfflineMusicManager.getInstance(this@PlaybackService)
                val offlineAudio = offlineMgr.getLocalAudioInfo(rawTrack.id)
                if (offlineAudio == null && rawTrack.url.isBlank()) return@launch
                val localThumb = offlineMgr.getLocalThumbnailUri(rawTrack.id)
                val track = if (!localThumb.isNullOrBlank()) rawTrack.copy(thumbnailUrl = localThumb) else rawTrack
                if (PlayerQueueManager.currentTrack.value?.id != track.id) {
                    PlayerQueueManager.playTrack(track, listOf(track))
                }
                val quality = SettingsManager.getInstance().audioQuality.value
                val resolved = if (offlineAudio != null) {
                    com.ayashii.kuro.data.remote.ResolvedStream(url = offlineAudio.first, mimeType = offlineAudio.second)
                } else {
                    withContext(Dispatchers.IO) {
                        runCatching { repository.getAudioStream(track.url, quality) }.getOrNull()
                    }
                } ?: return@launch

                /* Queue was cleared (logout/switch) while resolving: do not
                   resurrect the previous account's track. */
                if (PlayerQueueManager.currentTrack.value?.id != track.id) return@launch

                val metadata = buildTrackMediaMetadata(track)

                val builder = MediaItem.Builder()
                    .setMediaId(track.id)
                    .setUri(resolved.url)
                    .setMediaMetadata(metadata)
                if (!resolved.mimeType.isNullOrBlank()) {
                    builder.setMimeType(resolved.mimeType)
                }
                if (offlineAudio == null) {
                    builder.setCustomCacheKey(
                        streamCustomCacheKey(track.id, resolved.url, resolved.mimeType)
                    )
                }

                if (restoreGeneration != playRequestGeneration) return@launch
                player?.run {
                    setMediaItem(builder.build())
                    prepare()
                    playWhenReady = !userPauseIntent
                }
                loadedGeneration = restoreGeneration
                syncNotificationAndWidgets()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Unable to restore last session: ${e.message}")
            } finally {
                releaseRestoreGuard()
            }
        }
    }

    private fun restorePersistedQueueIfNeeded() {
        /* Never clobber a queue that is already live in memory (user picked a*/
        /* track before the service finished booting).*/
        if (PlayerQueueManager.queueState.value.isNotEmpty()) return
        val persisted = loadPersistedQueue() ?: return
        if (persisted.tracks.isEmpty()) return
        PlayerQueueManager.setQueue(persisted.tracks, persisted.index)
        PlayerQueueManager.setRepeatMode(persisted.repeatMode)
        PlayerQueueManager.setShuffle(persisted.shuffle)
        syncExoRepeatMode()
    }

    private fun loadPersistedQueue(): PersistedQueue? {
        return try {
            val prefs = getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE)
            /* A queue persisted under a different (or since logged-out)
               account must not restore into this session. Untagged legacy
               queues still restore; logout/switch clears them going
               forward and new persists are tagged. */
            val storedFp = prefs.getString(KEY_QUEUE_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
            if (storedFp != null && storedFp != currentAccountFingerprint()) {
                prefs.edit().clear().commit()
                return null
            }
            val raw = prefs.getString(KEY_QUEUE, null) ?: return null
            /* L7: guarded parse on the service-start restore path;
               a corrupt/over-budget queue drops to null (no restore)
               instead of overflowing the stack and crash-looping
               every service start. */
            val array = parsePersistedTrackArray(raw) ?: run {
                Log.w(TAG, "Ignoring corrupt/oversized persisted queue")
                return null
            }
            val tracks = ArrayList<Track>(array.length())
            var blankBeforeStoredIndex = 0
            val rawStoredIndex = prefs.getInt(KEY_QUEUE_INDEX, 0)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i)
                val id = obj?.optString("id").orEmpty()
                if (id.isBlank()) {
                    if (i < rawStoredIndex) blankBeforeStoredIndex += 1
                    continue
                }
                if (obj == null) continue
                tracks.add(
                    Track(
                        id = id,
                        /* L2: legacy queue entries may hold a signed
                           googlevideo URL; restore the watch URL. */
                        url = sanitizedPersistedTrackUrl(obj.optString("url"), id),
                        title = obj.optString("title"),
                        artist = obj.optString("artist"),
                        thumbnailUrl = obj.optString("thumbnailUrl"),
                        durationSeconds = obj.optLong("durationSeconds", 0L)
                    )
                )
            }
            if (tracks.isEmpty()) return null
            val storedIndex = (rawStoredIndex - blankBeforeStoredIndex)
                .coerceIn(0, tracks.size - 1)
            /* Restore the user queue whole up to
               MAX_RESTORE_QUEUE_SIZE; the 200 cap is for radio
               additions only and must not amputate upcoming user
               tracks on cold start. Beyond the restore bound, keep a
               window around the current track (history first to go,
               upcoming side preserved as far as the bound allows). */
            val windowStart = if (tracks.size > MAX_RESTORE_QUEUE_SIZE) {
                (storedIndex - MIN_QUEUE_HISTORY_KEEP)
                    .coerceIn(0, tracks.size - MAX_RESTORE_QUEUE_SIZE)
            } else {
                0
            }
            val windowTracks = if (windowStart > 0 || tracks.size > MAX_RESTORE_QUEUE_SIZE) {
                tracks.subList(
                    windowStart,
                    minOf(tracks.size, windowStart + MAX_RESTORE_QUEUE_SIZE)
                ).toList()
            } else {
                tracks
            }
            PersistedQueue(
                tracks = windowTracks,
                index = (storedIndex - windowStart).coerceIn(0, windowTracks.size - 1),
                repeatMode = prefs.getInt(KEY_QUEUE_REPEAT, Player.REPEAT_MODE_OFF),
                shuffle = prefs.getBoolean(KEY_QUEUE_SHUFFLE, false)
            )
        } catch (e: Exception) {
            Log.w(TAG, "Ignoring unreadable persisted queue: ${e.message}")
            null
        } catch (_: StackOverflowError) {
            /* Defense in depth behind the JsonGuard pre-parse scan. */
            Log.w(TAG, "Ignoring unreadable persisted queue: stack overflow")
            null
        }
    }

    /* Run-2 #24: the account generation and fingerprint are captured
       together with the queue snapshot, and rechecked atomically under
       queuePersistLock at commit time (the same lock the auth
       collector's logout/switch clear holds). A persist already
       executing on IO when the account changes therefore aborts
       instead of writing the previous account's queue after the clear
       and retagging it with the new account's fingerprint (or empty on
       logout, which loadPersistedQueue would accept as untagged).
       [expectedGeneration] additionally binds a debounced persist to
       the session that scheduled it. */
    @Volatile
    private var lastPersistedQueueSignature: String? = null

    private fun persistQueueNow(expectedGeneration: Long? = null) {
        try {
            val generation = expectedGeneration ?: runCatching {
                AuthManager.getInstance().currentAccountGeneration()
            }.getOrNull()
            val fingerprint = currentAccountFingerprint()
            val snapshot = PlayerQueueManager.snapshotPersistState()
            val tracks = snapshot.tracks
            val currentIndex = snapshot.index
            val repeatMode = snapshot.repeatMode
            val shuffle = snapshot.shuffle
            val prefs = getSharedPreferences(QUEUE_PREFS, Context.MODE_PRIVATE)
            if (tracks.isEmpty()) {
                /* A fresh process starts with an empty in-memory queue; writing*/
                /* that state would delete the snapshot we are about to restore.*/
                /* Only clear the snapshot after this process actually emptied a*/
                /* queue it had populated itself. Generation-bound like the*/
                /* write below, so a stale empty snapshot cannot clear the*/
                /* next account's persisted queue.*/
                if (queuePopulatedThisProcess) {
                    synchronized(queuePersistLock) {
                        if (isQueuePersistGenerationCurrent(generation, fingerprint)) {
                            prefs.edit().clear().commit()
                        }
                    }
                }
                return
            }
            queuePopulatedThisProcess = true
            /* Serialize outside the lock; only the recheck + write are
               atomic against the auth collector's clear. */
            val array = JSONArray()
            tracks.forEach { t ->
                array.put(JSONObject().apply {
                    put("id", t.id)
                    put("url", sanitizedPersistedTrackUrl(t.url, t.id))
                    put("title", t.title)
                    put("artist", t.artist)
                    put("thumbnailUrl", t.thumbnailUrl)
                    put("durationSeconds", t.durationSeconds)
                })
            }
            val serialized = array.toString()
            /* Dirty-check: emisi metadata track yang sama (streamUrl
               dibersihkan saat persist) menghasilkan serialized sama;
               lewati tulis prefs utuh bila tidak ada yang berubah. */
            val signature = "$currentIndex|$repeatMode|$shuffle|" +
                "${fingerprint.orEmpty()}|$serialized"
            if (signature == lastPersistedQueueSignature) return
            synchronized(queuePersistLock) {
                if (!isQueuePersistGenerationCurrent(generation, fingerprint)) return
                prefs.edit()
                    .putString(KEY_QUEUE, serialized)
                    .putInt(KEY_QUEUE_INDEX, currentIndex)
                    .putInt(KEY_QUEUE_REPEAT, repeatMode)
                    .putBoolean(KEY_QUEUE_SHUFFLE, shuffle)
                    /* The fingerprint captured with the snapshot, never
                       one read at write time after a switch. */
                    .putString(KEY_QUEUE_ACCOUNT_FP, fingerprint.orEmpty())
                    .apply()
                lastPersistedQueueSignature = signature
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to persist queue: ${e.message}")
        }
    }

    private fun isQueuePersistGenerationCurrent(generation: Long?, fingerprint: String?): Boolean {
        if (generation == null) {
            /* AuthManager unavailable (should not happen after app init):
               fall back to the fingerprint alone. */
            return currentAccountFingerprint() == fingerprint
        }
        val current = runCatching {
            AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull() ?: return false
        return current == generation && currentAccountFingerprint() == fingerprint
    }

    private fun scheduleQueuePersist() {
        val generation = runCatching {
            AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        queuePersistJob?.cancel()
        queuePersistJob = serviceScope.launch(Dispatchers.IO) {
            delay(QUEUE_PERSIST_DEBOUNCE_MS)
            persistQueueNow(expectedGeneration = generation)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        /* Finding 8: do not even hand the session to untrusted apps.
           Own UID and trusted system controllers (notification, Bluetooth,
           media buttons) keep working; see isOwnController. */
        if (!isOwnController(controllerInfo) && !isTrustedSystemController(controllerInfo)) {
            Log.w(TAG, "Rejecting untrusted media controller: ${controllerInfo.packageName}")
            return null
        }
        return mediaSession
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        /* Finding 8: start-service intents carry no verifiable sender, so
           the exported service must not execute ACTION_PLAY_PAUSE /
           ACTION_PLAY_CURRENT / ACTION_NEXT / ACTION_PREV from them: any
           app could send those explicit intents. Own-app requests go
           through the authenticated MediaController instead
           (CUSTOM_ACTION_PLAY_CURRENT; MusicViewModel re-triggers it once
           its controller connects if it had to start the service first).
           The ACTION_* constants remain for the in-app broadcast
           receiver and as lifecycle hints for our own widget start.
           Run-2 #52: ACTION_MEDIA_BUTTON start intents are dropped
           without delegating to super. They carry no verifiable
           sender, so any foreground app could forge one with a
           KeyEvent extra and drive transport (play/pause/skip, radio
           resolution, wake-locks), bypassing the controller
           authorization in onGetSession/onConnect. Genuine headset /
           Bluetooth / system media buttons arrive through the
           platform media session as a trusted controller, not as a
           start-service intent, so they keep working.
           Batch 4: dropping an intent is not enough. Any app can
           startForegroundService() this exported service with any
           action (media-button included) while Kuro is paused,
           detached or not running at all; the framework then
           demands startForeground() within a few seconds and
           stopSelf() does not discharge that debt, so the old
           fall-through to START_STICKY (and the media-button
           stopSelf branch) crashed the process with
           ForegroundServiceDidNotStartInTimeException on
           Android 12+. Every start therefore either finds
           playback already ongoing -- Media3 is foreground, or
           is in the same frame about to be: its own internal
           startForegroundService re-entry happens exactly then
           and must not be answered with a placeholder -- or
           pays the debt at once with the placeholder foreground
           notification and arms the pause timeout, which
           detaches a paused session or removes the placeholder
           and stops an idle service. Unknown actions are never
           executed and never sticky; only our own lifecycle
           starts (no action / ACTION_PLAY_CURRENT, also what
           the widget transport start uses) and sticky restarts
           keep START_STICKY. */
        val isMediaButton = intent?.action == Intent.ACTION_MEDIA_BUTTON
        if (!isMediaButton) {
            super.onStartCommand(intent, flags, startId)
        }
        val restartMode = if (intent == null ||
            intent.action == null ||
            intent.action == ACTION_PLAY_CURRENT
        ) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
        val activePlayer = player
        val playbackOngoing = activePlayer != null &&
            activePlayer.mediaItemCount > 0 &&
            activePlayer.playWhenReady &&
            (activePlayer.playbackState == Player.STATE_BUFFERING ||
                activePlayer.playbackState == Player.STATE_READY)
        if (playbackOngoing) {
            foregroundNotificationDetached = false
            return restartMode
        }
        enterForegroundPlaceholder()
        if (activePlayer != null) {
            updatePauseTimeout(activePlayer)
        }
        return restartMode
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        /* Persist the full queue before the process may be reclaimed so a cold*/
        /* restart restores the whole session, not just the last track.*/
        persistQueueNow()
        val activePlayer = mediaSession?.player
        /* Batch 4: a resolve/restore in flight (cold tap, widget
           play) has no loaded item and may not be playWhenReady
           yet; swiping recents must not stopSelf under it. The
           foreground placeholder from the start intent keeps the
           service alive until playback starts or the pause
           timeout cleans an idle service up. */
        if (!isWorkInFlight() &&
            (activePlayer == null || !activePlayer.playWhenReady || activePlayer.mediaItemCount == 0)
        ) {
            stopSelf()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            notificationBitmapLoader?.clearCache()
            trimKuroWidgetMemoryCache()
        }
    }

    override fun onDestroy() {
        if (pendingSyncJob?.isActive == true) {
            pendingSyncJob?.cancel()
            pendingSyncJob = null
            performSyncNotificationAndWidgets()
        }
        persistQueueNow()
        queuePersistJob?.cancel()
        queuePersistJob = null
        PlayerQueueManager.setCurrentTrackRemovedListener(null)
        notificationBitmapLoader?.clearCache()
        notificationBitmapLoader = null
        try {
            unregisterReceiver(favSyncReceiver)
        } catch (_: Exception) {}
        pauseTimeoutJob?.cancel()
        pauseTimeoutJob = null
        widgetProgressJob?.cancel()
        widgetProgressJob = null
        servicePlayJob?.cancel()
        servicePlayJob = null
        playbackSuccessJob?.cancel()
        playbackSuccessJob = null
        PlayerQueueManager.setSleepTimerHooks(null, null)
        serviceScope.cancel()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        player = null
        runCatching { streamSimpleCache?.release() }
        streamSimpleCache = null
        super.onDestroy()
    }
}
