package com.ayashii.kuro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.widget.RemoteViews
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.ayashii.kuro.data.player.PlayerQueueManager
import coil.Coil
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.ayashii.kuro.MainActivity
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.remote.MusicRepository
import com.ayashii.kuro.service.PlaybackService
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val COMMAND_ACTION = "com.ayashii.kuro.widget.COMMAND"
const val WIDGET_SOURCE_URL_KEY = "kuro_source_url"
const val WIDGET_FAVORITES_CHANGED = "com.ayashii.kuro.widget.FAVORITES_CHANGED"
private const val PREFS = "kuro_widget_state"
private const val KEY_TRACK = "track"
private const val KEY_PLAYING = "playing"
private const val KEY_POSITION = "position"
private const val KEY_DURATION = "duration"
private const val KEY_REPEAT_MODE = "repeat_mode"
private const val KEY_ACCOUNT_FP = "account_fp"

private object WidgetRenderer {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateLock = Any()
    /* Serializes full renders and per-second partial updates: both parcel
       the shared progress bitmap (below), so it must not be redrawn while a
       previous update is still being marshalled to the launcher. */
    private val renderLock = Any()
    @Volatile private var artworkLoadedFor: String? = null
    @Volatile private var artworkLoadInProgressFor: String? = null
    @Volatile private var artworkJob: Job? = null
    @Volatile private var cachedArtworkBitmap: Bitmap? = null
    @Volatile private var cachedSourceBitmap: Bitmap? = null
    @Volatile private var cachedLargeArtKey: String? = null
    @Volatile private var cachedLargeArtBitmap: Bitmap? = null
    /* Which layout each large-provider widget currently uses. Widgets
       placed before 4.2.2 may still sit at the old 2x2 size; those get
       the compact layout until resized, instead of a squashed large
       layout with clipped controls. Updated on every full render so
       the per-second ticker can pick the same layout without an
       options IPC per tick. */
    private val largeUsesCompactLayout = mutableMapOf<Int, Boolean>()

    /* Finding 29: the widget providers are exported, so any app can send
       APPWIDGET_UPDATE broadcasts. External updates are coalesced to at
       most one render per interval (with one trailing render so the last
       state still lands); in-app updates use updateNow below. */
    private const val EXTERNAL_UPDATE_MIN_INTERVAL_MS = 1_000L
    /* Efficiency #14: a track change fires several player callbacks in the
       service and the ViewModel, each asking for a full widget render.
       In-app full updates are throttled leading+trailing: the first renders
       immediately, the rest of the burst coalesces into one trailing render
       with the final state. */
    private const val FULL_UPDATE_MIN_INTERVAL_MS = 250L
    /* Efficiency #1: widget IDs are cached instead of two
       getAppWidgetIds IPCs per ticker second (four counting the service's
       has-widgets check). Provider callbacks keep the cache current; the
       TTL is a safety net for changes made while this process was dead. */
    private const val WIDGET_IDS_TTL_MS = 60_000L
    private const val ARTWORK_RETRY_BASE_MS = 5_000L
    private const val ARTWORK_RETRY_MAX_MS = 300_000L
    @Volatile private var lastExternalUpdateMs = 0L
    @Volatile private var pendingExternalUpdateJob: Job? = null
    @Volatile private var lastFullUpdateMs = 0L
    @Volatile private var pendingFullUpdateJob: Job? = null
    @Volatile private var lastRenderedSignature: String? = null
    private var cachedCompactIds: IntArray? = null
    private var cachedSquareIds: IntArray? = null
    private var cachedWidgetIdsAtMs = 0L
    /* One hairline bitmap reused across ticks and shared by every compact
       widget, instead of a fresh 640x28 (72KiB) allocation per widget per
       second. Only touched under renderLock; RemoteViews parceling copies
       the pixels during updateAppWidget, so redrawing it on the next tick
       cannot corrupt what the launcher already received. */
    private var cachedProgressBitmap: Bitmap? = null
    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(64, 255, 255, 255)
    }
    private val progressFilledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val progressKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    @Volatile private var artworkFailureTrackId: String? = null
    @Volatile private var artworkFailureCount = 0
    @Volatile private var artworkNextRetryMs = 0L

    fun update(context: Context) {
        val appContext = context.applicationContext
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = synchronized(stateLock) {
            val elapsed = now - lastExternalUpdateMs
            when {
                elapsed >= EXTERNAL_UPDATE_MIN_INTERVAL_MS -> {
                    lastExternalUpdateMs = now
                    0L
                }
                pendingExternalUpdateJob?.isActive == true -> -1L
                else -> EXTERNAL_UPDATE_MIN_INTERVAL_MS - elapsed
            }
        }
        when {
            waitMs == 0L -> updateNow(appContext, force = true)
            waitMs > 0L -> {
                synchronized(stateLock) {
                    if (pendingExternalUpdateJob?.isActive != true) {
                        pendingExternalUpdateJob = scope.launch {
                            delay(waitMs)
                            synchronized(stateLock) {
                                lastExternalUpdateMs = android.os.SystemClock.elapsedRealtime()
                                pendingExternalUpdateJob = null
                            }
                            updateNow(appContext, force = true)
                        }
                    }
                }
            }
            /* else: a trailing update is already scheduled; drop this one */
        }
    }

    /* In-app full update. Leading+trailing throttle (see
       FULL_UPDATE_MIN_INTERVAL_MS): bursts from player callbacks render
       once immediately and once with the settled state, instead of once
       per callback. force is for provider broadcasts (widget placed or
       resized), which must render even if the playback state is unchanged
       and are already coalesced by update() above. */
    fun updateNow(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (force) {
            synchronized(stateLock) {
                pendingFullUpdateJob?.cancel()
                pendingFullUpdateJob = null
                lastFullUpdateMs = android.os.SystemClock.elapsedRealtime()
            }
            renderNow(appContext, force = true)
            return
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val waitMs = synchronized(stateLock) {
            val elapsed = now - lastFullUpdateMs
            when {
                lastFullUpdateMs == 0L || elapsed >= FULL_UPDATE_MIN_INTERVAL_MS -> {
                    lastFullUpdateMs = now
                    0L
                }
                pendingFullUpdateJob?.isActive == true -> -1L
                else -> FULL_UPDATE_MIN_INTERVAL_MS - elapsed
            }
        }
        when {
            waitMs == 0L -> renderNow(appContext, force = false)
            waitMs > 0L -> {
                synchronized(stateLock) {
                    if (pendingFullUpdateJob?.isActive != true) {
                        pendingFullUpdateJob = scope.launch(Dispatchers.IO) {
                            delay(waitMs)
                            synchronized(stateLock) {
                                lastFullUpdateMs = android.os.SystemClock.elapsedRealtime()
                                pendingFullUpdateJob = null
                            }
                            renderNow(appContext, force = false)
                        }
                    }
                }
            }
            /* else: a trailing render is already scheduled and will read
               the latest persisted state; drop this one */
        }
    }

    private fun renderNow(context: Context, force: Boolean) {
        synchronized(renderLock) {
            try {
                updateInternal(context, force)
            } catch (_: Exception) {}
        }
    }

    /* Cached widget IDs (see WIDGET_IDS_TTL_MS). Returns copies so callers
       cannot mutate the cache. */
    private fun widgetIds(context: Context): Pair<IntArray, IntArray> {
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            val compact = cachedCompactIds
            val square = cachedSquareIds
            if (compact != null && square != null && now - cachedWidgetIdsAtMs < WIDGET_IDS_TTL_MS) {
                return compact.copyOf() to square.copyOf()
            }
        }
        val manager = AppWidgetManager.getInstance(context)
        val compact = manager.getAppWidgetIds(ComponentName(context, KuroCompactWidgetProvider::class.java))
        val square = manager.getAppWidgetIds(ComponentName(context, KuroSquareWidgetProvider::class.java))
        synchronized(stateLock) {
            cachedCompactIds = compact
            cachedSquareIds = square
            cachedWidgetIdsAtMs = now
        }
        return compact.copyOf() to square.copyOf()
    }

    fun hasWidgets(context: Context): Boolean {
        val (compactIds, squareIds) = widgetIds(context)
        return compactIds.isNotEmpty() || squareIds.isNotEmpty()
    }

    /* Provider callbacks keep the ID cache current between TTL refreshes.
       onUpdate may carry only the newly placed widget, so merge instead of
       replacing; removals arrive via onDeleted. */
    fun onWidgetsUpdated(compact: Boolean, ids: IntArray) {
        synchronized(stateLock) {
            if (compact) {
                cachedCompactIds = ((cachedCompactIds?.toList() ?: emptyList()) + ids.toList()).distinct().toIntArray()
            } else {
                cachedSquareIds = ((cachedSquareIds?.toList() ?: emptyList()) + ids.toList()).distinct().toIntArray()
            }
            /* Only stamp the TTL once both lists are known; otherwise the
               next widgetIds() call fills in the missing provider. */
            if (cachedCompactIds != null && cachedSquareIds != null) {
                cachedWidgetIdsAtMs = android.os.SystemClock.elapsedRealtime()
            }
        }
    }

    fun onWidgetsDeleted(compact: Boolean, ids: IntArray) {
        synchronized(stateLock) {
            if (compact) {
                cachedCompactIds = cachedCompactIds?.filterNot { it in ids }?.toIntArray()
            } else {
                cachedSquareIds = cachedSquareIds?.filterNot { it in ids }?.toIntArray()
            }
        }
    }

    private fun recordArtworkFailure(trackId: String) {
        synchronized(stateLock) {
            artworkFailureCount = if (artworkFailureTrackId == trackId) {
                artworkFailureCount + 1
            } else {
                artworkFailureTrackId = trackId
                1
            }
            val shift = (artworkFailureCount - 1).coerceAtMost(6)
            val backoffMs = (ARTWORK_RETRY_BASE_MS shl shift).coerceAtMost(ARTWORK_RETRY_MAX_MS)
            artworkNextRetryMs = android.os.SystemClock.elapsedRealtime() + backoffMs
        }
    }

    private fun clearArtworkFailure() {
        synchronized(stateLock) {
            artworkFailureTrackId = null
            artworkFailureCount = 0
            artworkNextRetryMs = 0L
        }
    }

    /* Logout / account switch: forget the previous account's artwork so a
       neutral widget never renders it from the in-memory cache, and cancel
       any artwork load still in flight for the old track. */
    fun clearCachedState() {
        artworkJob?.cancel()
        pendingExternalUpdateJob?.cancel()
        pendingExternalUpdateJob = null
        pendingFullUpdateJob?.cancel()
        pendingFullUpdateJob = null
        invalidateFavoriteIdsCache()
        clearArtworkFailure()
        synchronized(stateLock) {
            /* The neutral re-render after a clear must not be throttled or
               signature-deduped away. */
            lastFullUpdateMs = 0L
            lastRenderedSignature = null
            artworkLoadedFor = null
            artworkLoadInProgressFor = null
            cachedArtworkBitmap = null
            cachedSourceBitmap = null
            cachedLargeArtKey = null
            cachedLargeArtBitmap = null
        }
    }

    private fun updateInternal(context: Context, force: Boolean) {
        val manager = AppWidgetManager.getInstance(context)
        val (compactIds, squareIds) = widgetIds(context)
        if (compactIds.isEmpty() && squareIds.isEmpty()) return

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
        val trackRaw = prefs.getString(KEY_TRACK, null)
        val track = if (storedFp != null && storedFp != currentAccountFingerprint()) {
            null
        } else {
            trackRaw?.let(::decodeTrack)
        }
        synchronized(stateLock) {
            if (track != null && artworkLoadedFor != track.id) {
                cachedArtworkBitmap = null
                cachedSourceBitmap = null
                cachedLargeArtKey = null
                cachedLargeArtBitmap = null
            }
        }
        val playing = prefs.getBoolean(KEY_PLAYING, false)
        val position = prefs.getLong(KEY_POSITION, 0)
        val duration = prefs.getLong(KEY_DURATION, 0)
        val repeatMode = prefs.getInt(KEY_REPEAT_MODE, Player.REPEAT_MODE_OFF)
        /* Efficiency #14: skip a full render when nothing the widget shows
           has changed since the last one (the service and the ViewModel
           both sync on the same callbacks). Position only counts while
           paused: while playing the per-second partial update owns the
           progress views. Provider broadcasts pass force, so a newly
           placed or resized widget always renders. */
        val artworkInBackoff = track != null && artworkFailureTrackId == track.id &&
            android.os.SystemClock.elapsedRealtime() < artworkNextRetryMs
        val signature = buildString {
            append(storedFp.orEmpty()).append('|')
            append(if (track != null) trackRaw.orEmpty() else "").append('|')
            append(playing).append('|').append(repeatMode).append('|').append(duration).append('|')
            append(if (playing) 0L else position / 1000L).append('|')
            append(artworkLoadedFor.orEmpty()).append('|').append(artworkInBackoff).append('|')
            append((volumeFraction(context) * 100).toInt())
        }
        if (!force && signature == lastRenderedSignature) return
        /* One hairline bitmap shared by every widget in this render. */
        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        val progressBitmap = renderHairlineProgress(fraction)
        compactIds.forEach { id ->
            render(context, manager, id, false, track, playing, position, duration, repeatMode, progressBitmap)
        }
        squareIds.forEach { id ->
            render(context, manager, id, true, track, playing, position, duration, repeatMode, progressBitmap)
        }
        lastRenderedSignature = signature
        track?.let {
            val shouldLoad = synchronized(stateLock) {
                val inBackoff = artworkFailureTrackId == it.id &&
                    android.os.SystemClock.elapsedRealtime() < artworkNextRetryMs
                if (!inBackoff && artworkLoadedFor != it.id && artworkLoadInProgressFor != it.id) {
                    artworkLoadInProgressFor = it.id
                    true
                } else {
                    false
                }
            }
            if (shouldLoad) {
                loadArtwork(context, manager, it)
            }
        }
    }

    private fun widgetSizeDp(manager: AppWidgetManager, id: Int, large: Boolean): Pair<Float, Float> {
        val options = try { manager.getAppWidgetOptions(id) } catch (_: Exception) { null }
        val defaultW = if (large) 340 else 340
        val defaultH = if (large) 255 else 160
        val minW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)?.takeIf { it > 0 } ?: defaultW
        val maxW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)?.takeIf { it > 0 } ?: minW
        val minH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)?.takeIf { it > 0 } ?: defaultH
        val maxH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)?.takeIf { it > 0 } ?: minH
        return ((minW + maxW) / 2f) to ((minH + maxH) / 2f)
    }

    /* Large layout only when the widget is actually large; a legacy
       2x2 placement of the large provider falls back to the compact
       layout rather than squashing artwork and clipping controls. */
    private fun usesLargeLayout(manager: AppWidgetManager, id: Int): Boolean {
        val (widthDp, heightDp) = widgetSizeDp(manager, id, large = true)
        val large = widthDp >= 260f && heightDp >= 190f
        synchronized(stateLock) { largeUsesCompactLayout[id] = !large }
        return large
    }

    private fun volumeFraction(context: Context): Float {
        return try {
            val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) 0f else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
        } catch (_: Exception) {
            0f
        }
    }

    /* Artwork bitmap for the fixed square compact slot or the weighted
       large slot. The large slot's aspect comes from the widget size,
       and the source is center-cropped into it, never stretched. */
    private fun artworkBitmapFor(trackId: String?, large: Boolean, manager: AppWidgetManager, id: Int): Bitmap? {
        if (trackId == null || artworkLoadedFor != trackId) return null
        if (!large) return cachedArtworkBitmap
        val source = cachedSourceBitmap ?: return cachedArtworkBitmap
        val (widthDp, heightDp) = widgetSizeDp(manager, id, large = true)
        val boxW = (widthDp - 32f) * 0.42f
        val boxH = (heightDp - 32f).coerceAtLeast(80f)
        val aspect = (boxW / boxH).coerceIn(0.45f, 1.6f)
        val bucket = (aspect * 10).toInt()
        val key = "${trackId}_$bucket"
        synchronized(stateLock) {
            val existing = cachedLargeArtBitmap
            if (cachedLargeArtKey == key && existing != null && !existing.isRecycled) return existing
        }
        val widthPx = 320
        val heightPx = (widthPx / aspect).toInt().coerceIn(200, 560)
        val bitmap = roundedBitmap(source, widthPx, heightPx, 36f)
        synchronized(stateLock) {
            cachedLargeArtKey = key
            cachedLargeArtBitmap = bitmap
        }
        return bitmap
    }

    private fun render(context: Context, manager: AppWidgetManager, id: Int, square: Boolean, track: Track?, playing: Boolean, position: Long, duration: Long, repeatMode: Int, progressBitmap: Bitmap?) {
        val large = square && usesLargeLayout(manager, id)
        val views = RemoteViews(context.packageName, if (large) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_EXPAND_PLAYER, true)
        }
        views.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        val title = track?.title?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_title)
        val artist = track?.artist?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_artist)
        views.setTextViewText(R.id.widget_title, title)
        views.setTextViewText(R.id.widget_artist, artist)
        val artwork = artworkBitmapFor(track?.id, large, manager, id)
        if (artwork != null) {
            views.setImageViewBitmap(R.id.widget_artwork, artwork)
        } else {
            views.setImageViewResource(R.id.widget_artwork, R.drawable.widget_artwork_placeholder)
        }
        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap ?: renderHairlineProgress(fraction))
        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
        if (large) {
            views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
            views.setImageViewBitmap(R.id.widget_volume_level, renderHairlineBitmap(volumeFraction(context)))
            views.setContentDescription(R.id.widget_volume_down, context.getString(R.string.widget_volume_down_desc))
            views.setContentDescription(R.id.widget_volume_up, context.getString(R.string.widget_volume_up_desc))
            setAction(context, views, R.id.widget_volume_down, KuroWidgetActionReceiver.ACTION_VOLUME_DOWN, id * 10 + 6)
            setAction(context, views, R.id.widget_volume_up, KuroWidgetActionReceiver.ACTION_VOLUME_UP, id * 10 + 7)
        } else {
            val remaining = (duration - position).coerceAtLeast(0L)
            views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
            views.setImageViewResource(
                R.id.widget_favorite,
                if (track?.isFavorite == true) R.drawable.ic_widget_star_filled else R.drawable.ic_widget_star_outline
            )
            views.setContentDescription(R.id.widget_favorite, context.getString(R.string.widget_favorite_desc))
            setAction(context, views, R.id.widget_favorite, KuroWidgetActionReceiver.ACTION_FAVORITE, id * 10 + 4)
        }
        views.setImageViewResource(R.id.widget_play, if (playing) R.drawable.ic_kuro_pause else R.drawable.ic_kuro_play)
        views.setContentDescription(R.id.widget_play, context.getString(R.string.widget_play_desc))
        views.setContentDescription(R.id.widget_previous, context.getString(R.string.widget_previous_desc))
        views.setContentDescription(R.id.widget_next, context.getString(R.string.widget_next_desc))
        val repeatRes = when (repeatMode) {
            Player.REPEAT_MODE_ONE -> R.drawable.ic_notif_repeat_one
            Player.REPEAT_MODE_ALL -> R.drawable.ic_notif_repeat_all
            else -> R.drawable.ic_notif_repeat_off
        }
        views.setImageViewResource(R.id.widget_repeat, repeatRes)
        views.setContentDescription(R.id.widget_repeat, context.getString(R.string.widget_repeat_desc))
        setAction(context, views, R.id.widget_play, KuroWidgetActionReceiver.ACTION_PLAY_PAUSE, id * 10 + 1)
        setAction(context, views, R.id.widget_next, KuroWidgetActionReceiver.ACTION_NEXT, id * 10 + 2)
        setAction(context, views, R.id.widget_previous, KuroWidgetActionReceiver.ACTION_PREVIOUS, id * 10 + 3)
        setAction(context, views, R.id.widget_repeat, KuroWidgetActionReceiver.ACTION_REPEAT, id * 10 + 5)
        manager.updateAppWidget(id, views)
    }

    /* Per-second ticker path: only the progress views change, so send a
       partial update instead of re-parceling the artwork and every
       control each second. Position/duration/playing come from the
       player's in-memory state (efficiency #1): no persisted snapshot is
       read or written per tick, so a process death mid-song restores the
       position from the last play/pause/seek/track-change persist. */
    fun updateProgressOnly(context: Context, positionMs: Long, durationMs: Long, playing: Boolean) {
        synchronized(renderLock) {
            try {
                val (compactIds, squareIds) = widgetIds(context)
                if (compactIds.isEmpty() && squareIds.isEmpty()) return
                val manager = AppWidgetManager.getInstance(context)
                val position = positionMs.coerceAtLeast(0L)
                val duration = durationMs.coerceAtLeast(0L)
                val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
                /* One hairline bitmap shared by every widget. */
                val progressBitmap = renderHairlineProgress(fraction)
                val remaining = (duration - position).coerceAtLeast(0L)
                compactIds.forEach { id ->
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                    views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                    views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
                    manager.partiallyUpdateAppWidget(id, views)
                }
                squareIds.forEach { id ->
                    /* After a process restart the layout-choice cache is
                       empty; resolve it once from widget options instead
                       of assuming the large layout. */
                    val known = synchronized(stateLock) { largeUsesCompactLayout[id] }
                    val compactFallback = known ?: !usesLargeLayout(manager, id)
                    if (compactFallback) {
                        val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                        views.setTextViewText(R.id.widget_time_remaining, "-" + formatWidgetTime(remaining))
                        manager.partiallyUpdateAppWidget(id, views)
                    } else {
                        val views = RemoteViews(context.packageName, R.layout.widget_kuro_square)
                        views.setImageViewBitmap(R.id.widget_progress_wave, progressBitmap)
                        views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                        views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
                        manager.partiallyUpdateAppWidget(id, views)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    /* Same hairline look as the progress bar, but a fresh bitmap: the
       volume level must not share the reused progress bitmap, which the
       ticker redraws every second. Only rendered on full updates. */
    private fun renderHairlineBitmap(fraction: Float): Bitmap {
        val width = 480
        val height = 28
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val midY = height / 2f
        val knobRadius = 8f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        canvas.drawLine(startX, midY, endX, midY, progressTrackPaint)
        if (knobX > startX) {
            canvas.drawLine(startX, midY, knobX, midY, progressFilledPaint)
        }
        canvas.drawCircle(knobX, midY, knobRadius, progressKnobPaint)
        return output
    }

    private fun formatWidgetTime(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0) / 1000L)
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    /* Hairline progress, Kuro's signature indicator: a thin white line
       with a small knob over a translucent track. Rendered small
       (640x28) and only on the per-second partial update, never with
       the background bitmap. The bitmap and paints are reused across
       ticks (efficiency #1); callers must hold renderLock so the bitmap
       is never redrawn while a previous update is still being
       parcelled. */
    private fun renderHairlineProgress(fraction: Float): Bitmap {
        val width = 640
        val height = 28
        val output = cachedProgressBitmap?.takeIf { !it.isRecycled && it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { cachedProgressBitmap = it }
        output.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(output)
        val midY = height / 2f
        val knobRadius = 8f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        canvas.drawLine(startX, midY, endX, midY, progressTrackPaint)
        if (knobX > startX) {
            canvas.drawLine(startX, midY, knobX, midY, progressFilledPaint)
        }
        canvas.drawCircle(knobX, midY, knobRadius, progressKnobPaint)
        return output
    }

    private fun setAction(context: Context, views: RemoteViews, viewId: Int, action: String, requestCode: Int) {
        val intent = Intent(context, KuroWidgetActionReceiver::class.java).apply {
            this.action = COMMAND_ACTION
            putExtra("widget_command", action)
        }
        views.setOnClickPendingIntent(
            viewId,
            PendingIntent.getBroadcast(
                context,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    private fun loadArtwork(context: Context, manager: AppWidgetManager, track: Track) {
        artworkJob?.cancel()
        artworkJob = scope.launch(Dispatchers.IO) {
            try {
                val localThumb = com.ayashii.kuro.data.offline.OfflineMusicManager.getInstance(context).getLocalThumbnailUri(track.id)
                /* Findings 47/48: only allowlisted https artwork hosts or
                   this app's own offline thumbnail file, decoded at a
                   bounded 256px instead of the source dimensions. */
                val artworkUrl = ArtworkUrls.sanitizedArtworkUrl(localThumb, context.filesDir)
                    ?: ArtworkUrls.sanitizedArtworkUrl(track.thumbnailUrlForDisplay(256), context.filesDir)
                if (artworkUrl == null) {
                    recordArtworkFailure(track.id)
                    if (artworkLoadInProgressFor == track.id) artworkLoadInProgressFor = null
                    return@launch
                }
                val request = ImageRequest.Builder(context)
                    .data(artworkUrl)
                    .size(256, 256)
                    .allowHardware(false)
                    .build()
                val result = Coil.imageLoader(context).execute(request) as? SuccessResult
                val bitmap = (result?.drawable as? BitmapDrawable)?.bitmap
                if (bitmap == null || bitmap.width > 1024 || bitmap.height > 1024) {
                    recordArtworkFailure(track.id)
                    if (artworkLoadInProgressFor == track.id) artworkLoadInProgressFor = null
                    return@launch
                }
                val currentPersistedId = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_TRACK, null)?.let(::decodeTrack)?.id
                if (currentPersistedId != null && currentPersistedId != track.id) {
                    if (artworkLoadInProgressFor == track.id) artworkLoadInProgressFor = null
                    return@launch
                }
                val rounded = roundedBitmap(bitmap, 192, 192, 38f)
                clearArtworkFailure()
                synchronized(stateLock) {
                    cachedArtworkBitmap = rounded
                    cachedSourceBitmap = bitmap
                    cachedLargeArtKey = null
                    cachedLargeArtBitmap = null
                    artworkLoadedFor = track.id
                }
                val (compactIds, squareIds) = widgetIds(context)
                compactIds.forEach { id ->
                    if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TRACK, null)?.let(::decodeTrack)?.id != track.id) return@forEach
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(R.id.widget_artwork, rounded)
                    manager.partiallyUpdateAppWidget(id, views)
                }
                squareIds.forEach { id ->
                    if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TRACK, null)?.let(::decodeTrack)?.id != track.id) return@forEach
                    val large = usesLargeLayout(manager, id)
                    val views = RemoteViews(context.packageName, if (large) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
                    views.setImageViewBitmap(
                        R.id.widget_artwork,
                        artworkBitmapFor(track.id, large, manager, id) ?: rounded
                    )
                    manager.partiallyUpdateAppWidget(id, views)
                }
                synchronized(stateLock) {
                    if (artworkLoadInProgressFor == track.id) artworkLoadInProgressFor = null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                recordArtworkFailure(track.id)
                synchronized(stateLock) {
                    if (artworkLoadInProgressFor == track.id) artworkLoadInProgressFor = null
                }
            }
        }
    }
    /* Center-crop the source into a rounded-rect bitmap of the exact
       slot size, so artwork is cropped, never stretched. */
    private fun roundedBitmap(source: Bitmap, width: Int, height: Int, radius: Float): Bitmap {
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val shader = android.graphics.BitmapShader(source, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
        val scale = maxOf(width.toFloat() / source.width, height.toFloat() / source.height)
        val dx = (width.toFloat() - source.width * scale) * 0.5f
        val dy = (height.toFloat() - source.height * scale) * 0.5f
        val matrix = android.graphics.Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, radius, radius, paint)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(38, 255, 255, 255)
        }
        canvas.drawRoundRect(
            RectF(0.75f, 0.75f, width - 0.75f, height - 0.75f),
            (radius - 0.75f).coerceAtLeast(0f),
            (radius - 0.75f).coerceAtLeast(0f),
            borderPaint
        )
        return output
    }
}

class KuroCompactWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetRenderer.onWidgetsUpdated(compact = true, ids)
        WidgetRenderer.update(context)
    }
    override fun onDeleted(context: Context, ids: IntArray) = WidgetRenderer.onWidgetsDeleted(compact = true, ids)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: android.os.Bundle) {
        WidgetRenderer.onWidgetsUpdated(compact = true, intArrayOf(id))
        WidgetRenderer.update(context)
    }
}

class KuroSquareWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetRenderer.onWidgetsUpdated(compact = false, ids)
        WidgetRenderer.update(context)
    }
    override fun onDeleted(context: Context, ids: IntArray) = WidgetRenderer.onWidgetsDeleted(compact = false, ids)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, newOptions: android.os.Bundle) {
        WidgetRenderer.onWidgetsUpdated(compact = false, intArrayOf(id))
        WidgetRenderer.update(context)
    }
}

class KuroWidgetActionReceiver : android.content.BroadcastReceiver() {
    companion object {
        private const val TAG = "KuroWidgetReceiver"
        const val ACTION_PLAY_PAUSE = "com.ayashii.kuro.widget.PLAY_PAUSE"
        const val ACTION_NEXT = "com.ayashii.kuro.widget.NEXT"
        const val ACTION_PREVIOUS = "com.ayashii.kuro.widget.PREVIOUS"
        const val ACTION_FAVORITE = "com.ayashii.kuro.widget.FAVORITE"
        const val ACTION_REPEAT = "com.ayashii.kuro.widget.REPEAT"
        const val ACTION_VOLUME_DOWN = "com.ayashii.kuro.widget.VOLUME_DOWN"
        const val ACTION_VOLUME_UP = "com.ayashii.kuro.widget.VOLUME_UP"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("widget_command") ?: intent.action
        if (command == null) return

        val appContext = context.applicationContext
        /* Volume buttons act on the system music stream directly; no
           playback controller needed, and they work while paused. */
        if (command == ACTION_VOLUME_DOWN || command == ACTION_VOLUME_UP) {
            try {
                val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audio.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (command == ACTION_VOLUME_UP) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                    0
                )
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Widget volume command failed: ${e.message}")
            }
            WidgetRenderer.updateNow(appContext, force = true)
            return
        }
        val pendingResult = goAsync()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)

        fun finishOnce() {
            if (!finished.compareAndSet(false, true)) return
            try {
                WidgetRenderer.updateNow(appContext)
            } catch (_: Exception) {}
            try {
                pendingResult.finish()
            } catch (_: Exception) {}
        }

        val future = try {
            val token = SessionToken(appContext, ComponentName(appContext, PlaybackService::class.java))
            MediaController.Builder(appContext, token).buildAsync()
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Unable to build MediaController: ${e.message}")
            finishOnce()
            return
        }

        handler.postDelayed({
            try {
                MediaController.releaseFuture(future)
            } catch (_: Exception) {}
            finishOnce()
        }, 2500L)

        future.addListener({
            try {
                val controller = future.get()
                when (command) {
                    ACTION_PLAY_PAUSE -> {
                        if (controller.playWhenReady) controller.pause() else controller.play()
                    }
                    ACTION_NEXT -> {
                        if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)) {
                            controller.seekToNextMediaItem()
                        } else {
                            controller.seekToNext()
                        }
                    }
                    ACTION_PREVIOUS -> {
                        if (controller.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)) {
                            controller.seekToPreviousMediaItem()
                        } else {
                            controller.seekToPrevious()
                        }
                    }
                    ACTION_FAVORITE -> toggleFavorite(appContext, controller)
                    ACTION_REPEAT -> {
                        controller.sendCustomCommand(
                            SessionCommand(PlaybackService.CUSTOM_ACTION_REPEAT, Bundle.EMPTY),
                            Bundle.EMPTY
                        )
                    }
                }
                persist(appContext, controller)
            } catch (e: Exception) {
                android.util.Log.e(TAG, "Widget command '$command' failed: ${e.message}")
            } finally {
                handler.postDelayed({
                    handler.removeCallbacksAndMessages(null)
                    try {
                        MediaController.releaseFuture(future)
                    } catch (_: Exception) {}
                    finishOnce()
                }, 350L)
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(appContext))
    }

    private fun toggleFavorite(context: Context, controller: MediaController) {
        /* Bind the deferred remote write to the account that was current
           when the user tapped, not whichever account is current when the
           IO coroutine runs. */
        val generation = runCatching {
            com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountGeneration()
        }.getOrNull()
        val persisted = loadPersistedTrack(context)
        val metadata = controller.currentMediaItem?.mediaMetadata
        val id = controller.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() } ?: persisted?.id ?: return
        val prefs = context.getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)
        val array = try { org.json.JSONArray(prefs.getString("fav_list", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        val match = (0 until array.length()).firstOrNull { array.optJSONObject(it)?.optString("id") == id }
        val isNowLiked = match == null
        if (match != null) {
            val next = org.json.JSONArray()
            for (index in 0 until array.length()) if (index != match) next.put(array.getJSONObject(index))
            prefs.edit().putString("fav_list", next.toString())
                .putString("fav_account_fp", currentAccountFingerprint().orEmpty()).apply()
        } else {
            val newEntry = org.json.JSONObject().apply {
                put("id", id)
                put("url", metadata?.extras?.getString(WIDGET_SOURCE_URL_KEY)
                    ?: controller.currentMediaItem?.localConfiguration?.uri?.toString()
                    ?: persisted?.url.orEmpty())
                put("title", metadata?.title?.toString() ?: persisted?.title.orEmpty())
                put("artist", metadata?.artist?.toString() ?: persisted?.artist.orEmpty())
                put("thumbnailUrl", metadata?.artworkUri?.toString() ?: persisted?.thumbnailUrl.orEmpty())
                put("durationSeconds", (controller.duration.takeIf { it > 0 }?.div(1000L)) ?: persisted?.durationSeconds ?: 0L)
            }
            val next = org.json.JSONArray()
            next.put(newEntry)
            for (index in 0 until array.length()) next.put(array.getJSONObject(index))
            prefs.edit().putString("fav_list", next.toString())
                .putString("fav_account_fp", currentAccountFingerprint().orEmpty()).apply()
        }
        invalidateFavoriteIdsCache()
        if (persisted != null && persisted.id == id) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TRACK, encodeTrack(persisted.copy(isFavorite = isNowLiked)))
                .apply()
        }
        context.sendBroadcast(Intent(WIDGET_FAVORITES_CHANGED).setPackage(context.packageName))
        WidgetRenderer.scope.launch(Dispatchers.IO) {
            MusicRepository.getInstance(context)
                .setTrackLikeStatus(id, isLiked = isNowLiked, expectedGeneration = generation)
        }
    }
}

internal fun persist(context: Context, controller: Player) {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val item = controller.currentMediaItem
    val metadata = item?.mediaMetadata
    /* ExoPlayer duration is TIME_UNSET until the timeline is ready, which
       used to persist 0 and pin widget progress at empty even though the
       track metadata already knows the duration. Fall back to that. */
    val metadataDurationMs = metadata?.extras?.getLong("duration_ms", 0L) ?: 0L
    val durationMs = controller.duration.takeIf { it > 0 }
        ?: metadataDurationMs.takeIf { it > 0 }
        ?: 0L
    val editor = prefs.edit()
    if (item != null && metadata != null) {
        val track = Track(
            id = item.mediaId,
            url = metadata.extras?.getString(WIDGET_SOURCE_URL_KEY)
                ?: item.localConfiguration?.uri?.toString().orEmpty(),
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            thumbnailUrl = metadata.artworkUri?.toString().orEmpty(),
            durationSeconds = durationMs / 1000L,
            isFavorite = isFavorite(context, item.mediaId)
        )
        editor.putString(KEY_TRACK, encodeTrack(track))
            .putString(KEY_ACCOUNT_FP, currentAccountFingerprint().orEmpty())
    }
    val positionMs = controller.currentPosition.coerceAtLeast(0)
    editor.putBoolean(KEY_PLAYING, controller.playWhenReady)
        .putLong(KEY_POSITION, if (durationMs > 0) positionMs.coerceAtMost(durationMs) else positionMs)
        .putLong(KEY_DURATION, durationMs)
        .putInt(KEY_REPEAT_MODE, PlayerQueueManager.repeatMode.value)
        .apply()
}

internal fun hasKuroWidgets(context: Context): Boolean = WidgetRenderer.hasWidgets(context)

/* Efficiency #8: the favorite ID set is parsed once and cached, instead
   of re-parsing the whole fav_list JSON on every track transition,
   notification layout build, and widget persist. The cache is keyed by
   the raw fav_list string: SharedPreferences replaces that string object
   on every write (ViewModel, widget, or notification toggle), so any
   favorites change invalidates it automatically; toggle sites also call
   invalidateFavoriteIdsCache() explicitly. Returns null when there is no
   stored list or it is unreadable, so callers can fall back to the
   track's own isFavorite flag. */
private val favoriteIdsLock = Any()
private var cachedFavoriteRaw: String? = null
private var cachedFavoriteIdSet: Set<String>? = null
private var favoriteIdsCached = false

internal fun invalidateFavoriteIdsCache() {
    synchronized(favoriteIdsLock) {
        cachedFavoriteRaw = null
        cachedFavoriteIdSet = null
        favoriteIdsCached = false
    }
}

internal fun cachedFavoriteIds(context: Context): Set<String>? {
    val raw = context.getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)
        .getString("fav_list", null)
    synchronized(favoriteIdsLock) {
        if (favoriteIdsCached && (raw === cachedFavoriteRaw || raw == cachedFavoriteRaw)) {
            return cachedFavoriteIdSet
        }
    }
    val parsed: Set<String>? = raw?.let {
        try {
            val array = org.json.JSONArray(it)
            val ids = HashSet<String>(array.length())
            for (index in 0 until array.length()) {
                array.optJSONObject(index)?.optString("id")?.takeIf(String::isNotBlank)?.let(ids::add)
            }
            ids
        } catch (_: Exception) {
            null
        }
    }
    synchronized(favoriteIdsLock) {
        cachedFavoriteRaw = raw
        cachedFavoriteIdSet = parsed
        favoriteIdsCached = true
    }
    return parsed
}

private fun isFavorite(context: Context, id: String): Boolean =
    cachedFavoriteIds(context)?.contains(id) == true

private fun encodeTrack(track: Track) = org.json.JSONObject().apply {
    put("id", track.id); put("url", track.url); put("title", track.title); put("artist", track.artist)
    put("thumbnailUrl", track.thumbnailUrl); put("durationSeconds", track.durationSeconds); put("isFavorite", track.isFavorite)
}.toString()

private fun decodeTrack(raw: String): Track? = try {
    val data = org.json.JSONObject(raw)
    Track(data.getString("id"), data.optString("url"), data.optString("title"), data.optString("artist"), data.optString("thumbnailUrl"), data.optLong("durationSeconds"), isFavorite = data.optBoolean("isFavorite"))
} catch (_: Exception) { null }

/* In-app updates (playback state, logout) render immediately; only the
   exported providers' broadcasts go through the coalescing update(). */
fun updateKuroWidgets(context: Context) = WidgetRenderer.updateNow(context)

/* Per-second progress refresh from the playback ticker: partial update of
   the progress views only, from in-memory player state, so neither the
   artwork background nor a persisted snapshot is involved. */
fun updateKuroWidgetProgress(context: Context, positionMs: Long, durationMs: Long, playing: Boolean) =
    WidgetRenderer.updateProgressOnly(context, positionMs, durationMs, playing)

internal fun currentAccountFingerprint(): String? = runCatching {
    com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountFingerprint()
}.getOrNull()

/* Logout / account switch: wipe the persisted widget track and refresh all
   widgets to their neutral placeholder state. */
fun clearKuroWidgetState(context: Context) {
    runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().commit()
    }
    WidgetRenderer.clearCachedState()
    updateKuroWidgets(context)
}

fun loadPersistedTrack(context: Context): Track? {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    /* A track persisted under a different (or since logged-out) account is
       not this session's to restore or act on. Untagged legacy rows are
       still returned; the logout/switch clear removes them going forward. */
    val storedFp = prefs.getString(KEY_ACCOUNT_FP, null)?.takeIf { it.isNotBlank() }
    if (storedFp != null && storedFp != currentAccountFingerprint()) return null
    return prefs.getString(KEY_TRACK, null)?.let(::decodeTrack)
}
