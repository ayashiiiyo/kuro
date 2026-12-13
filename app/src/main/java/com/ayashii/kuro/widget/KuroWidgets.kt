package com.ayashii.kuro.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.widget.RemoteViews
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.ayashii.kuro.data.player.PlayerQueueManager
import androidx.palette.graphics.Palette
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
import kotlin.math.sin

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
       the shared wave bitmap (below), so it must not be redrawn while a
       previous update is still being marshalled to the launcher. */
    private val renderLock = Any()
    @Volatile private var artworkLoadedFor: String? = null
    @Volatile private var artworkLoadInProgressFor: String? = null
    @Volatile private var artworkJob: Job? = null
    @Volatile private var cachedArtworkBitmap: Bitmap? = null
    @Volatile private var cachedAccentColor: Int = Color.parseColor("#1E1F24")
    @Volatile private var cachedBackdropKey: String? = null
    @Volatile private var cachedBackdropBitmap: Bitmap? = null
    @Volatile private var cachedSourceBitmap: Bitmap? = null
    @Volatile private var cachedCompactBgKey: String? = null
    @Volatile private var cachedCompactBgBitmap: Bitmap? = null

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
    /* One wave bitmap reused across ticks and shared by every compact
       widget, instead of a fresh 640x52 (130KiB) allocation per widget per
       second. Only touched under renderLock; RemoteViews parceling copies
       the pixels during updateAppWidget, so redrawing it on the next tick
       cannot corrupt what the launcher already received. */
    private var cachedWaveBitmap: Bitmap? = null
    private val waveTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(90, 255, 255, 255)
    }
    private val waveFilledPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val waveKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val wavePath = Path()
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
            cachedAccentColor = Color.parseColor("#1E1F24")
            cachedBackdropKey = null
            cachedBackdropBitmap = null
            cachedSourceBitmap = null
            cachedCompactBgKey = null
            cachedCompactBgBitmap = null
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
                cachedCompactBgKey = null
                cachedCompactBgBitmap = null
                cachedAccentColor = Color.parseColor("#1E1F24")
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
            append(artworkLoadedFor.orEmpty()).append('|').append(artworkInBackoff)
        }
        if (!force && signature == lastRenderedSignature) return
        /* One wave bitmap for every compact widget in this render. */
        val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
        val waveBitmap = if (compactIds.isNotEmpty()) renderWavyProgress(fraction, playing) else null
        compactIds.forEach { id ->
            render(context, manager, id, false, track, playing, position, duration, repeatMode, waveBitmap)
        }
        squareIds.forEach { id ->
            render(context, manager, id, true, track, playing, position, duration, repeatMode, null)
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

    private fun resolveWidgetDimensions(context: Context, manager: AppWidgetManager, id: Int, square: Boolean): Triple<Int, Int, Float> {
        val options = try { manager.getAppWidgetOptions(id) } catch (_: Exception) { null }
        val defaultW = if (square) 320 else 340
        val defaultH = if (square) 156 else 170
        val minW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)?.takeIf { it > 0 } ?: defaultW
        val maxW = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)?.takeIf { it > 0 } ?: minW
        val minH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)?.takeIf { it > 0 } ?: defaultH
        val maxH = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)?.takeIf { it > 0 } ?: minH
        val widthDp = ((minW + maxW) / 2f).coerceIn(140f, 520f)
        val heightDp = ((minH + maxH) / 2f).coerceIn(64f, 420f)
        val aspect = (widthDp / heightDp).coerceIn(0.6f, 4.5f)
        val widthPx = 220
        val heightPx = (widthPx / aspect).toInt().coerceIn(72, 160)
        val cornerRadiusPx = (24f * (widthPx / widthDp)).coerceIn(10f, 28f)
        return Triple(widthPx, heightPx, cornerRadiusPx)
    }

    private fun render(context: Context, manager: AppWidgetManager, id: Int, square: Boolean, track: Track?, playing: Boolean, position: Long, duration: Long, repeatMode: Int, waveBitmap: Bitmap?) {
        val views = RemoteViews(context.packageName, if (square) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
        val open = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_EXPAND_PLAYER, true)
        }
        views.setOnClickPendingIntent(R.id.widget_root, PendingIntent.getActivity(context, 1, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        val title = track?.title?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_title)
        val artist = track?.artist?.takeIf(String::isNotBlank) ?: context.getString(R.string.widget_placeholder_artist)
        views.setTextViewText(R.id.widget_title, title)
        views.setTextViewText(R.id.widget_artist, artist)
        val (wPx, hPx, radiusPx) = resolveWidgetDimensions(context, manager, id, square)
        val artworkReady = cachedArtworkBitmap != null && artworkLoadedFor == track?.id
        if (square) {
            if (artworkReady) {
                views.setInt(R.id.widget_art, "setBackgroundResource", 0)
                views.setImageViewBitmap(R.id.widget_art, cachedArtworkBitmap)
                views.setImageViewBitmap(R.id.widget_bg_art, renderGradientBackdrop(wPx, hPx, radiusPx, cachedAccentColor))
            } else {
                views.setInt(R.id.widget_art, "setBackgroundResource", R.drawable.widget_art_background)
                views.setImageViewResource(R.id.widget_art, R.drawable.widget_art_background)
                views.setImageViewBitmap(R.id.widget_bg_art, renderGradientBackdrop(wPx, hPx, radiusPx, Color.parseColor("#18181D")))
            }
            views.setProgressBar(R.id.widget_progress, 1000, if (duration > 0) ((position * 1000) / duration).toInt().coerceIn(0, 1000) else 0, false)
        } else {
            /* Compact: the artwork itself is the background, darkened by a
               scrim so white text stays readable on bright covers. Without
               artwork it falls back to the monochrome gradient card. */
            val source = cachedSourceBitmap
            if (artworkReady && source != null) {
                views.setImageViewBitmap(R.id.widget_bg_art, renderCompactBackground(track?.id.orEmpty(), source, wPx, hPx, radiusPx))
            } else {
                views.setImageViewBitmap(R.id.widget_bg_art, renderGradientBackdrop(wPx, hPx, radiusPx, Color.parseColor("#18181D")))
            }
            val fraction = if (duration > 0) (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f) else 0f
            views.setImageViewBitmap(R.id.widget_progress_wave, waveBitmap ?: renderWavyProgress(fraction, playing))
            views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
            views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
        }
        views.setImageViewResource(R.id.widget_play, if (playing) R.drawable.ic_kuro_pause else R.drawable.ic_kuro_play)
        views.setContentDescription(R.id.widget_play, context.getString(R.string.widget_play_desc))
        views.setContentDescription(R.id.widget_previous, context.getString(R.string.widget_previous_desc))
        views.setContentDescription(R.id.widget_next, context.getString(R.string.widget_next_desc))
        views.setImageViewResource(
            R.id.widget_favorite,
            if (track?.isFavorite == true) R.drawable.ic_widget_heart_filled else R.drawable.ic_widget_heart_outline
        )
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
        setAction(context, views, R.id.widget_favorite, KuroWidgetActionReceiver.ACTION_FAVORITE, id * 10 + 4)
        setAction(context, views, R.id.widget_repeat, KuroWidgetActionReceiver.ACTION_REPEAT, id * 10 + 5)
        manager.updateAppWidget(id, views)
    }

    /* Per-second ticker path: only the progress views change, so send a
       partial update instead of re-parceling the artwork background and
       every control each second. Position/duration/playing come from the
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
                /* One wave bitmap shared by every compact widget. */
                val waveBitmap = if (compactIds.isNotEmpty()) renderWavyProgress(fraction, playing) else null
                compactIds.forEach { id ->
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_compact)
                    waveBitmap?.let { views.setImageViewBitmap(R.id.widget_progress_wave, it) }
                    views.setTextViewText(R.id.widget_time_elapsed, formatWidgetTime(position))
                    views.setTextViewText(R.id.widget_time_total, formatWidgetTime(duration))
                    manager.partiallyUpdateAppWidget(id, views)
                }
                squareIds.forEach { id ->
                    val views = RemoteViews(context.packageName, R.layout.widget_kuro_square)
                    views.setProgressBar(R.id.widget_progress, 1000, (fraction * 1000).toInt(), false)
                    manager.partiallyUpdateAppWidget(id, views)
                }
            } catch (_: Exception) {}
        }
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

    /* Wavy progress like the reference: a sine stroke, bright up to the
       knob and translucent after it. Rendered small (640x52) and only on
       the per-second partial update, never with the background bitmap.
       Paused flattens the wave, matching the reference player's cue.
       The bitmap, paints, and path are reused across ticks (efficiency
       #1); callers must hold renderLock so the bitmap is never redrawn
       while a previous update is still being parcelled. */
    private fun renderWavyProgress(fraction: Float, playing: Boolean): Bitmap {
        val width = 640
        val height = 52
        val output = cachedWaveBitmap?.takeIf { !it.isRecycled && it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { cachedWaveBitmap = it }
        output.eraseColor(Color.TRANSPARENT)
        val canvas = Canvas(output)
        val midY = height / 2f
        val amplitude = if (playing) 9f else 0f
        val wavelength = 88f
        val knobRadius = 13f
        val startX = knobRadius
        val endX = width - knobRadius
        val knobX = startX + (endX - startX) * fraction.coerceIn(0f, 1f)
        fun waveY(x: Float): Float =
            midY + amplitude * sin(((x - startX) / wavelength) * 2f * Math.PI.toFloat())
        fun buildWavePath(fromX: Float, toX: Float): Path {
            wavePath.reset()
            wavePath.moveTo(fromX, waveY(fromX))
            var x = fromX
            while (x < toX) {
                x = (x + 8f).coerceAtMost(toX)
                wavePath.lineTo(x, waveY(x))
            }
            return wavePath
        }
        canvas.drawPath(buildWavePath(startX, endX), waveTrackPaint)
        if (knobX > startX) {
            canvas.drawPath(buildWavePath(startX, knobX), waveFilledPaint)
        }
        canvas.drawCircle(knobX, waveY(knobX), knobRadius, waveKnobPaint)
        return output
    }

    /* Center-cropped artwork background with a dark scrim (stronger at the
       left and bottom, where the text and controls sit) and rounded
       corners baked in. Cached per track and size; the per-second ticker
       never re-renders or re-sends it. */
    private fun renderCompactBackground(trackId: String, source: Bitmap, width: Int, height: Int, cornerRadius: Float): Bitmap {
        val bgWidth = (width * 2).coerceIn(320, 640)
        val bgHeight = (height * 2).coerceIn(160, 420)
        val cacheKey = "${trackId}_${bgWidth}x${bgHeight}_${cornerRadius.toInt()}"
        synchronized(stateLock) {
            val existing = cachedCompactBgBitmap
            if (cachedCompactBgKey == cacheKey && existing != null && !existing.isRecycled) {
                return existing
            }
        }
        val output = Bitmap.createBitmap(bgWidth, bgHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val radius = cornerRadius * 2f
        val clipPath = Path().apply {
            addRoundRect(RectF(0f, 0f, bgWidth.toFloat(), bgHeight.toFloat()), radius, radius, Path.Direction.CW)
        }
        canvas.clipPath(clipPath)
        val scale = maxOf(bgWidth.toFloat() / source.width, bgHeight.toFloat() / source.height)
        val dx = (bgWidth.toFloat() - source.width * scale) * 0.5f
        val dy = (bgHeight.toFloat() - source.height * scale) * 0.5f
        val matrix = android.graphics.Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(source, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, bgWidth.toFloat(), bgHeight.toFloat(),
                intArrayOf(
                    Color.argb(150, 5, 5, 8),
                    Color.argb(105, 5, 5, 8),
                    Color.argb(170, 5, 5, 8)
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, bgWidth.toFloat(), bgHeight.toFloat(), scrimPaint)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(46, 255, 255, 255)
        }
        canvas.drawRoundRect(
            RectF(1f, 1f, bgWidth - 1f, bgHeight - 1f),
            (radius - 1f).coerceAtLeast(0f),
            (radius - 1f).coerceAtLeast(0f),
            strokePaint
        )
        synchronized(stateLock) {
            cachedCompactBgKey = cacheKey
            cachedCompactBgBitmap = output
        }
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
                val rounded = roundedBitmap(bitmap)
                val accentColor = extractWidgetAccentColor(bitmap)
                clearArtworkFailure()
                synchronized(stateLock) {
                    cachedArtworkBitmap = rounded
                    cachedSourceBitmap = bitmap
                    cachedCompactBgKey = null
                    cachedCompactBgBitmap = null
                    cachedAccentColor = accentColor
                    artworkLoadedFor = track.id
                }
                val (compactIds, squareIds) = widgetIds(context)
                (compactIds + squareIds).forEach { id ->
                    if (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TRACK, null)?.let(::decodeTrack)?.id != track.id) return@forEach
                    val isSquare = id in squareIds
                    val (wPx, hPx, radiusPx) = resolveWidgetDimensions(context, manager, id, isSquare)
                    val views = RemoteViews(context.packageName, if (isSquare) R.layout.widget_kuro_square else R.layout.widget_kuro_compact)
                    if (isSquare) {
                        views.setInt(R.id.widget_art, "setBackgroundResource", 0)
                        views.setImageViewBitmap(R.id.widget_art, rounded)
                        views.setImageViewBitmap(R.id.widget_bg_art, renderGradientBackdrop(wPx, hPx, radiusPx, accentColor))
                    } else {
                        views.setImageViewBitmap(R.id.widget_bg_art, renderCompactBackground(track.id, bitmap, wPx, hPx, radiusPx))
                    }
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

    private fun extractWidgetAccentColor(source: Bitmap): Int {
        return try {
            val palette = Palette.from(source).maximumColorCount(12).generate()
            palette.darkVibrantSwatch?.rgb
                ?: palette.dominantSwatch?.rgb
                ?: palette.mutedSwatch?.rgb
                ?: Color.parseColor("#1E1F24")
        } catch (_: Exception) {
            Color.parseColor("#1E1F24")
        }
    }

    private fun renderGradientBackdrop(width: Int, height: Int, cornerRadius: Float, accentRgb: Int): Bitmap {
        val cacheKey = "${width}x${height}_${cornerRadius.toInt()}_$accentRgb"
        synchronized(stateLock) {
            val existing = cachedBackdropBitmap
            if (cachedBackdropKey == cacheKey && existing != null && !existing.isRecycled) {
                return existing
            }
        }
        val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val r = (Color.red(accentRgb) * 0.44f).toInt().coerceIn(12, 115)
        val g = (Color.green(accentRgb) * 0.44f).toInt().coerceIn(12, 115)
        val b = (Color.blue(accentRgb) * 0.44f).toInt().coerceIn(14, 125)
        val startColor = Color.argb(248, r, g, b)
        val midColor = Color.argb(250, (r * 0.45f).toInt().coerceAtLeast(10), (g * 0.45f).toInt().coerceAtLeast(10), (b * 0.45f).toInt().coerceAtLeast(13))
        val endColor = Color.argb(252, 10, 10, 13)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            shader = LinearGradient(
                0f,
                0f,
                width.toFloat(),
                height.toFloat(),
                intArrayOf(startColor, midColor, endColor),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, paint)
        val strokeWidthPx = 2.2f
        val inset = strokeWidthPx * 0.5f
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
            color = Color.argb(46, (r + 95).coerceAtMost(255), (g + 95).coerceAtMost(255), (b + 95).coerceAtMost(255))
        }
        canvas.drawRoundRect(
            RectF(inset, inset, width - inset, height - inset),
            (cornerRadius - inset).coerceAtLeast(0f),
            (cornerRadius - inset).coerceAtLeast(0f),
            strokePaint
        )
        synchronized(stateLock) {
            cachedBackdropKey = cacheKey
            cachedBackdropBitmap = output
        }
        return output
    }

    private fun roundedBitmap(source: Bitmap): Bitmap {
        val size = 192
        val radius = 38f
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val shader = android.graphics.BitmapShader(source, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP)
        val scale = maxOf(size.toFloat() / source.width, size.toFloat() / source.height)
        val dx = (size.toFloat() - source.width * scale) * 0.5f
        val dy = (size.toFloat() - source.height * scale) * 0.5f
        val matrix = android.graphics.Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        shader.setLocalMatrix(matrix)
        paint.shader = shader
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        canvas.drawRoundRect(rect, radius, radius, paint)
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.argb(38, 255, 255, 255)
        }
        canvas.drawRoundRect(RectF(0.75f, 0.75f, size - 0.75f, size - 0.75f), radius - 0.75f, radius - 0.75f, borderPaint)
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
    }

    override fun onReceive(context: Context, intent: Intent) {
        val command = intent.getStringExtra("widget_command") ?: intent.action
        if (command == null) return

        val appContext = context.applicationContext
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
