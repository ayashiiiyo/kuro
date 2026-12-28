package com.ayashii.kuro.ui.components

import com.ayashii.kuro.ui.icons.KuroIcons

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ayashii.kuro.R
import com.ayashii.kuro.data.lyrics.LrcParser
import com.ayashii.kuro.data.lyrics.LyricsData
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.settings.SettingsManager
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.rememberKuroHaptics
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MANUAL_SCROLL_PAUSE_MS = 2500L

private const val ACTIVE_LINE_LANDING_FRACTION = 0.36f

private const val LINE_FONT_SP = 28f
private const val LINE_HEIGHT_SP = 36f
private const val UNSYNCED_FONT_SP = 22f
private const val UNSYNCED_HEIGHT_SP = 30f
private const val TRANSLATION_FONT_SP = 16f

private val APPROX_LINE_BLOCK = 72.dp

/* Opacity ladder (Spotify style): everything stays readable, the line being sung pops.
   Tangga bertingkat per jarak supaya fokus terasa bergeser pelan mengikuti
   lagu, bukan lompat biner aktif/nonaktif. Hanya baris yang tangganya
   berubah (aktif lama/baru + tetangganya) yang beranimasi. */
private const val ALPHA_ACTIVE = 1f
private const val ALPHA_NEXT = 0.62f
private const val ALPHA_UPCOMING = 0.5f
private const val ALPHA_PREVIOUS = 0.42f
private const val ALPHA_SUNG = 0.3f
private const val SCALE_NEAR = 0.97f
private const val SCALE_FAR = 0.94f
private const val ALPHA_UNSYNCED = 0.95f

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FullScreenLyricsSheet(
    track: Track,
    lyricsData: LyricsData?,
    viewModel: MusicViewModel,
    isPlaying: Boolean,
    isLoadingTrack: Boolean,
    onPlayPauseClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val haptics = rememberKuroHaptics()
    /* Sekali di level sheet (helper mendaftarkan ContentObserver),
       lalu dioper sebagai Boolean ke tiap baris lirik. */
    val reduceMotion = rememberReduceMotion()
    /* Solid, saturated album colour with white text on top (like Spotify's lyrics view).
       Light covers are darkened so white lyrics always have enough contrast.
       Satu animasi saja: rememberDynamicDominantColor sudah men-tween
       warna dominan 450ms; warna layar adalah transformasi murni dari
       state itu lewat derivedStateOf, yang hanya dibaca leaf
       background dan strip fade tepi, jadi tween tidak me-recompose
       seluruh sheet per frame (audit efisiensi #2). Animatable 700ms
       kedua yang mengejar tiap frame tween pertama (tween berlapis,
       warna terasa lambat/berhenti dua kali) sudah dihilangkan. */
    val dominantColorState = rememberDynamicDominantColor(
        track.artworkUrl(ArtworkBucket.SMALL),
        reduceMotion = reduceMotion
    )
    val screenColorState = remember(dominantColorState) {
        derivedStateOf {
            val dominantColor = dominantColorState.value
            /* Continuous darken factor: smoothstep ramp from 0 at
               luminance 0.30 to the full 0.55 at 0.60, instead of
               switching 0 -> 0.55 at the threshold. The old step
               popped mid-tween whenever the animated dominant
               colour crossed 0.30; light covers (luminance >= 0.60)
               keep exactly the previous treatment. */
            val ramp = ((dominantColor.luminance() - 0.30f) / 0.30f)
                .coerceIn(0f, 1f)
            val smoothRamp = ramp * ramp * (3f - 2f * ramp)
            lerp(dominantColor, Color.Black, 0.55f * smoothRamp)
        }
    }
    val isLoadingLyrics by viewModel.isLoadingLyrics.collectAsState()

    val sanitizedLyrics = remember(lyricsData) {
        lyricsData?.let { data ->
            val clean = LrcParser.sanitizeLines(data.lines)
            data.copy(lines = clean)
        }
    }

    val settingsManager = remember { SettingsManager.getInstance() }
    val currentLyricsLanguage by settingsManager.lyricsLanguage.collectAsState()
    val autoTranslateSetting by settingsManager.autoTranslate.collectAsState()
    val lyricsFetchEnabled by settingsManager.lyricsFetchEnabled.collectAsState()
    var showTranslation by remember { mutableStateOf(autoTranslateSetting && lyricsFetchEnabled) }
    /* Keep the sheet in step with settings changed elsewhere:
       turning auto-translate or lyrics fetch off hides translations
       here too instead of leaving the initial snapshot on screen. */
    LaunchedEffect(autoTranslateSetting, lyricsFetchEnabled) {
        showTranslation = autoTranslateSetting && lyricsFetchEnabled
    }
    var showLangPickerDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val isUserDragging by listState.interactionSource.collectIsDraggedAsState()
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var lastDragDeltaY by remember { mutableFloatStateOf(0f) }
    var isDraggingSheet by remember { mutableStateOf(false) }
    var isDismissingSheet by remember { mutableStateOf(false) }

    LaunchedEffect(track.id) {
        dragOffsetY = 0f
        isDraggingSheet = false
        isDismissingSheet = false
    }

    var isDismissRequested by remember { mutableStateOf(false) }
    val latestOnDismiss by rememberUpdatedState(onDismiss)

    /* Drag sheet mengikuti jari 1:1; hanya spring settle setelah lepas
       yang digate reduce motion. */
    val settledDragSpec: AnimationSpec<Float> = if (reduceMotion) {
        snap()
    } else {
        spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium
        )
    }
    val settledDragY by animateFloatAsState(
        targetValue = dragOffsetY,
        animationSpec = settledDragSpec,
        label = "lyrics_drag_offset"
    )
    val animatedDragY = if (isDraggingSheet || isDismissingSheet) dragOffsetY else settledDragY

    BackHandler {
        isDismissRequested = true
        latestOnDismiss()
    }

    var isAutoScrolling by remember { mutableStateOf(false) }
    var userScrollSessionActive by remember { mutableStateOf(false) }
    var lastUserScrollAtMs by remember { mutableLongStateOf(0L) }
    var autoScrollResumeTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling ->
            if (scrolling) {
                if (!isAutoScrolling) {
                    userScrollSessionActive = true
                    lastUserScrollAtMs = SystemClock.elapsedRealtime()
                }
            } else if (userScrollSessionActive) {
                userScrollSessionActive = false
                lastUserScrollAtMs = SystemClock.elapsedRealtime()
            }
        }
    }

    LaunchedEffect(isUserDragging) {
        if (isUserDragging) {
            userScrollSessionActive = true
            lastUserScrollAtMs = SystemClock.elapsedRealtime()
        } else if (userScrollSessionActive) {
            userScrollSessionActive = false
            lastUserScrollAtMs = SystemClock.elapsedRealtime()
        }
    }

    LaunchedEffect(lastUserScrollAtMs) {
        if (lastUserScrollAtMs == 0L) return@LaunchedEffect
        delay(MANUAL_SCROLL_PAUSE_MS)
        autoScrollResumeTick++
    }

    var activeIndex by remember(sanitizedLyrics) {
        mutableIntStateOf(sanitizedLyrics?.getCurrentLineIndex(viewModel.getPositionMs()) ?: -1)
    }

    LaunchedEffect(sanitizedLyrics, viewModel, isDismissRequested) {
        if (isDismissRequested) return@LaunchedEffect
        viewModel.playbackPosition.collect { posMs ->
            val nextIdx = sanitizedLyrics?.getCurrentLineIndex(posMs) ?: -1
            if (nextIdx != activeIndex) {
                activeIndex = nextIdx
            }
        }
    }

    LaunchedEffect(track.id, sanitizedLyrics) {
        if (activeIndex < 0) listState.scrollToItem(0)
    }

    val density = LocalDensity.current
    var lyricsViewportPx by remember { mutableIntStateOf(0) }
    var sheetHeightPx by remember { mutableIntStateOf(0) }
    var sheetTopPx by remember { mutableFloatStateOf(0f) }
    var viewportTopPx by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(
        activeIndex,
        autoScrollResumeTick,
        isDismissRequested,
        lyricsViewportPx,
        reduceMotion
    ) {
        if (activeIndex < 0 || isDismissRequested || lyricsViewportPx <= 0) return@LaunchedEffect
        val userPaused = lastUserScrollAtMs != 0L &&
            SystemClock.elapsedRealtime() - lastUserScrollAtMs < MANUAL_SCROLL_PAUSE_MS
        if (userPaused || listState.isScrollInProgress) return@LaunchedEffect
        val approxBlockPx = with(density) { APPROX_LINE_BLOCK.toPx() }
        val centerOffset = (lyricsViewportPx * ACTIVE_LINE_LANDING_FRACTION - approxBlockPx / 2f)
            .toInt()
            .coerceAtLeast(0)
        isAutoScrolling = true
        try {
            /* +1: item 0 of the list is the intro-dots spacer, lyric lines start at 1.*/
            val itemIndex = activeIndex + 1
            if (reduceMotion) {
                /* Reduce motion: baris aktif langsung diposisikan di
                   titik landing yang sama, tanpa auto-scroll beranimasi.
                   Scroll manual tetap mengikuti jari. */
                listState.scrollToItem(itemIndex, -centerOffset)
                return@LaunchedEffect
            }
            val distance = itemIndex - listState.firstVisibleItemIndex
            if (distance > 12 || distance < -4) {
                listState.scrollToItem((itemIndex - 4).coerceAtLeast(0))
            }
            val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == itemIndex }
            if (info != null) {
                val targetTop = (lyricsViewportPx * ACTIVE_LINE_LANDING_FRACTION - info.size / 2f)
                    .coerceAtLeast(0f)
                val delta = info.offset - targetTop
                if (abs(delta) > 2f) {
                    listState.animateScrollBy(
                        value = delta,
                        animationSpec = tween(
                            durationMillis = 560,
                            easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
                        )
                    )
                }
            } else {
                listState.animateScrollToItem(itemIndex, -centerOffset)
            }
        } finally {
            isAutoScrolling = false
        }
    }

    val isAtTop by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
        }
    }
    val lyricsNestedScroll = remember(listState) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && dragOffsetY > 0f) {
                    val nextOffset = (dragOffsetY + available.y).coerceAtLeast(0f)
                    val consumedY = nextOffset - dragOffsetY
                    dragOffsetY = nextOffset
                    lastDragDeltaY = available.y
                    isDraggingSheet = nextOffset > 0f
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput && available.y > 0f && isAtTop) {
                    isDraggingSheet = true
                    lastDragDeltaY = available.y
                    dragOffsetY = (dragOffsetY + available.y).coerceAtLeast(0f)
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (dragOffsetY > 0f) {
                    val shouldDismiss = dragOffsetY > 100f || available.y > 600f || (dragOffsetY > 34f && lastDragDeltaY > 12f)
                    isDraggingSheet = false
                    lastDragDeltaY = 0f
                    if (shouldDismiss) {
                        isDismissingSheet = true
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        isDismissRequested = true
                        latestOnDismiss()
                    } else {
                        dragOffsetY = 0f
                    }
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .onSizeChanged { sheetHeightPx = it.height }
            .onGloballyPositioned { sheetTopPx = it.positionInRoot().y }
            .graphicsLayer {
                val currentY = animatedDragY.coerceAtLeast(0f)
                val dismissProgress = (currentY / 540f).coerceIn(0f, 1f)
                translationY = currentY
                alpha = 1f - (dismissProgress * 0.16f)
            }
            .nestedScroll(lyricsNestedScroll)
    ) {
        LyricsSheetBackground(screenColorState)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragStart = {
                                isDraggingSheet = true
                                lastDragDeltaY = 0f
                            },
                            onDragEnd = {
                                val shouldDismiss = dragOffsetY > 90f || (dragOffsetY > 30f && lastDragDeltaY > 11f)
                                isDraggingSheet = false
                                lastDragDeltaY = 0f
                                if (shouldDismiss) {
                                    isDismissingSheet = true
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    isDismissRequested = true
                                    latestOnDismiss()
                                } else {
                                    dragOffsetY = 0f
                                }
                            },
                            onDragCancel = {
                                isDraggingSheet = false
                                dragOffsetY = 0f
                                lastDragDeltaY = 0f
                            },
                            onVerticalDrag = { change, dragAmount ->
                                if (dragAmount > 0 || dragOffsetY > 0f) {
                                    lastDragDeltaY = dragAmount
                                    dragOffsetY = (dragOffsetY + dragAmount).coerceAtLeast(0f)
                                    change.consume()
                                }
                            }
                        )
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .width(38.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.35f))
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = KuroIcons.ChevronDown,
                            contentDescription = stringResource(R.string.action_close),
                            tint = Color.White,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = track.title,
                            style = Typography.titleMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = track.artist,
                            style = Typography.bodySmall.copy(fontSize = 12.sp),
                            color = Color.White.copy(alpha = 0.72f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                    }

                    Spacer(modifier = Modifier.size(40.dp))
                }
            }

            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .onSizeChanged { lyricsViewportPx = it.height }
                    .onGloballyPositioned { viewportTopPx = it.positionInRoot().y }
            ) {
                val viewportMaxHeight = maxHeight
                val viewportMaxWidth = maxWidth
                Box(
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (sanitizedLyrics == null || sanitizedLyrics.lines.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isLoadingLyrics) {
                                CircularProgressIndicator(
                                    color = Color.White,
                                    strokeWidth = 3.dp,
                                    modifier = Modifier.size(28.dp)
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.player_lyrics_unavailable),
                                    style = Typography.titleMedium.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                                    color = Color.White.copy(alpha = 0.75f),
                                    textAlign = TextAlign.Center
                                )
                            }
                        }
                    } else {
                        val topFadeHeight = 36.dp
                        val bottomFadeHeight = 64.dp

                        /* Fade tepi berupa strip overlay berwarna latar
                           (lihat LyricsEdgeFade), bukan mask Offscreen
                           seukuran viewport yang dirender ulang tiap frame
                           auto-scroll (audit efisiensi #11). */
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 8.dp),
                            contentPadding = PaddingValues(
                                top = 8.dp,
                                bottom = viewportMaxHeight * (1f - ACTIVE_LINE_LANDING_FRACTION) + 48.dp
                            )
                        ) {
                            item(key = "intro_dots") {
                                IntroDots(
                                    visible = sanitizedLyrics.isSynced && activeIndex < 0,
                                    reduceMotion = reduceMotion
                                )
                            }
                            itemsIndexed(
                                items = sanitizedLyrics.lines,
                                key = { index, item -> "${index}_${item.timeMs}_${item.text.hashCode()}" }
                            ) { index, line ->
                                LyricRow(
                                    line = line,
                                    distance = if (activeIndex < 0) Int.MAX_VALUE else index - activeIndex,
                                    isSynced = sanitizedLyrics.isSynced,
                                    showTranslation = showTranslation,
                                    reduceMotion = reduceMotion,
                                    onClick = {
                                        haptics.tick()
                                        viewModel.seekTo(line.timeMs)
                                    }
                                )
                            }
                            item {
                                Spacer(modifier = Modifier.height(24.dp))
                            }
                        }

                        /* Full-bleed: the sheet column is padded 16dp,
                           so a fillMaxWidth strip stops 16dp short of
                           each screen edge and its vertical edges show
                           as a hard rectangle over bright dominant
                           colours. Extend past the padding. */
                        val density = LocalDensity.current
                        val sheetH = sheetHeightPx.toFloat().coerceAtLeast(1f)
                        val viewportTopFraction =
                            ((viewportTopPx - sheetTopPx) / sheetH).coerceIn(0f, 1f)
                        val viewportBottomFraction =
                            ((viewportTopPx - sheetTopPx + lyricsViewportPx) / sheetH)
                                .coerceIn(0f, 1f)
                        LyricsEdgeFade(
                            screenColorState = screenColorState,
                            isTop = true,
                            startFraction = viewportTopFraction,
                            endFraction = viewportTopFraction +
                                with(density) { topFadeHeight.toPx() } / sheetH,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .offset(x = (-16).dp)
                                .width(viewportMaxWidth + 32.dp)
                                .height(topFadeHeight)
                        )
                        LyricsEdgeFade(
                            screenColorState = screenColorState,
                            isTop = false,
                            startFraction = viewportBottomFraction -
                                with(density) { bottomFadeHeight.toPx() } / sheetH,
                            endFraction = viewportBottomFraction,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .offset(x = (-16).dp)
                                .width(viewportMaxWidth + 32.dp)
                                .height(bottomFadeHeight)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ActionChip(
                    label = "",
                    icon = {
                        Icon(
                            imageVector = KuroIcons.Share,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    isActive = false,
                    reduceMotion = reduceMotion,
                    onClick = {
                        try {
                            val shareText = if (sanitizedLyrics != null && sanitizedLyrics.lines.isNotEmpty()) {
                                val snippet = sanitizedLyrics.lines.take(8).joinToString("\n") { it.text }
                                "${track.title} - ${track.artist}\n\n$snippet\n\n${track.url}"
                            } else {
                                "${track.title} - ${track.artist}: ${track.url}"
                            }
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                putExtra(Intent.EXTRA_TEXT, shareText)
                                type = "text/plain"
                            }
                            val chooser = Intent.createChooser(intent, context.getString(R.string.player_share_via)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(chooser)
                        } catch (_: Exception) {}
                    }
                )
                ActionChip(
                    label = "${stringResource(R.string.player_translate_lyrics)} · ${currentLyricsLanguage.deeplCode.uppercase(java.util.Locale.ROOT)}",
                    icon = {
                        Icon(
                            imageVector = KuroIcons.Translate,
                            contentDescription = null,
                            tint = if (showTranslation) Color.Black else Color.White,
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    isActive = showTranslation,
                    reduceMotion = reduceMotion,
                    onClick = {
                        /* Inert while lyrics fetch is opted out: do not
                           record an auto-translate preference that would
                           spring to life when fetching is re-enabled. */
                        if (lyricsFetchEnabled) {
                            showTranslation = !showTranslation
                            settingsManager.setAutoTranslate(showTranslation)
                        }
                        /* Lyrics loaded while translation was off (or a
                           failed attempt) carry no translation lines:
                           turning the toggle on must fetch them now,
                           not wait for the next track. */
                        if (showTranslation && lyricsFetchEnabled &&
                            sanitizedLyrics?.lines?.none { !it.translation.isNullOrBlank() } == true
                        ) {
                            viewModel.retranslateActiveLyrics(sanitizedLyrics, currentLyricsLanguage)
                        }
                    }
                )
                AnimatedVisibility(
                    visible = showTranslation,
                    enter = if (reduceMotion) {
                        EnterTransition.None
                    } else {
                        fadeIn(tween(200)) + expandHorizontally(tween(300))
                    },
                    exit = if (reduceMotion) {
                        ExitTransition.None
                    } else {
                        fadeOut(tween(150)) + shrinkHorizontally(tween(200))
                    }
                ) {
                    ActionChip(
                        label = currentLyricsLanguage.displayName.substringBefore(" ("),
                        icon = null,
                        isActive = false,
                        reduceMotion = reduceMotion,
                        onClick = { showLangPickerDialog = true }
                    )
                }
            }

            LyricsBottomControls(
                track = track,
                viewModel = viewModel,
                isPlaying = isPlaying,
                isLoadingTrack = isLoadingTrack,
                onPlayPauseClick = onPlayPauseClick,
                onPreviousClick = { viewModel.skipPrevious() },
                onNextClick = { viewModel.skipNext() },
                reduceMotion = reduceMotion
            )
        }
    }

    if (showLangPickerDialog) {
        LyricsLanguagePickerDialog(
            currentLyricsLanguage = currentLyricsLanguage,
            onSelectLanguage = { selected ->
                settingsManager.setLyricsLanguage(selected)
                if (lyricsFetchEnabled) {
                    settingsManager.setAutoTranslate(true)
                    showTranslation = true
                    viewModel.retranslateActiveLyrics(sanitizedLyrics, selected)
                }
                showLangPickerDialog = false
            },
            onDismiss = { showLangPickerDialog = false }
        )
    }
}

/**
 * Leaf background sheet lirik: satu-satunya pembaca [screenColorState]
 * untuk gradien layar, jadi tween warna hanya me-recompose Box ini.
 * Brush di-remember per warna, tidak dialokasi per draw.
 */
@Composable
private fun LyricsSheetBackground(screenColorState: State<Color>) {
    val screenColor by screenColorState
    val lyricsGradient = remember(screenColor) {
        Brush.verticalGradient(
            0.0f to screenColor,
            0.62f to screenColor,
            1.0f to lerp(screenColor, Color.Black, 0.55f)
        )
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(lyricsGradient)
    )
}

/**
 * Strip fade tepi daftar lirik: overlay gradien di atas teks,
 * menggantikan mask Offscreen full-screen (audit efisiensi #11).
 *
 * Warna strip dihitung persis dari gradien latar sheet
 * ([LyricsSheetBackground]: solid sampai 62% tinggi layar, lalu
 * menggelap 55% ke hitam di dasar) pada posisi vertikal strip
 * sebenarnya ([startFraction]..[endFraction] dari tinggi sheet),
 * dengan alpha naik dari 0 di sisi dalam ke 1 di tepi viewport.
 * Karena warnanya sama dengan latar di setiap titik, strip tidak
 * terlihat sebagai pita/blok terpisah di atas warna dominan cerah;
 * yang terlihat hanya teks yang memudar ke latar. Strip juga harus
 * full-bleed (lihat pemanggil): strip yang berhenti di padding
 * kolom memperlihatkan tepi vertikalnya.
 */
@Composable
private fun LyricsEdgeFade(
    screenColorState: State<Color>,
    isTop: Boolean,
    startFraction: Float,
    endFraction: Float,
    modifier: Modifier = Modifier
) {
    val screenColor by screenColorState
    val brush = remember(screenColor, isTop, startFraction, endFraction) {
        fun backgroundAt(fraction: Float): Color {
            val f = fraction.coerceIn(0f, 1f)
            val darken = if (f <= 0.62f) 0f else 0.55f * (f - 0.62f) / 0.38f
            return lerp(screenColor, Color.Black, darken)
        }
        if (isTop) {
            Brush.verticalGradient(
                0f to backgroundAt(startFraction),
                1f to backgroundAt(endFraction).copy(alpha = 0f)
            )
        } else {
            Brush.verticalGradient(
                0f to backgroundAt(startFraction).copy(alpha = 0f),
                1f to backgroundAt(endFraction)
            )
        }
    }
    Box(modifier = modifier.background(brush))
}

@Composable
private fun LyricRow(
    line: com.ayashii.kuro.data.lyrics.LyricLine,
    distance: Int,
    isSynced: Boolean,
    showTranslation: Boolean,
    reduceMotion: Boolean,
    onClick: () -> Unit
) {
    val isActive = isSynced && distance == 0

    /* distance == Int.MAX_VALUE means "nothing sung yet" (intro / instrumental gap):
       treat every line as upcoming so the screen never goes dark. */
    val targetAlpha = when {
        !isSynced -> ALPHA_UNSYNCED
        isActive -> ALPHA_ACTIVE
        distance == Int.MAX_VALUE -> ALPHA_NEXT
        distance == 1 -> ALPHA_NEXT
        distance > 1 -> ALPHA_UPCOMING
        distance == -1 -> ALPHA_PREVIOUS
        else -> ALPHA_SUNG
    }
    /* Scale lewat graphicsLayer saja (bukan fontSize): tidak ada relayout
       baris lain saat baris aktif membesar. */
    val targetScale = when {
        !isSynced || isActive -> 1f
        distance == Int.MAX_VALUE || distance == 1 || distance == -1 -> SCALE_NEAR
        else -> SCALE_FAR
    }

    /* Reduce motion: snap ke target, tanpa fade/scale bertahap.
       State dibaca hanya di fase layer di bawah, jadi animasi baris ini
       tidak me-recompose teksnya per frame; baris yang targetnya tidak
       berubah tidak beranimasi sama sekali. */
    val alphaSpec: AnimationSpec<Float> =
        if (reduceMotion) snap() else KuroMotion.slowEffects()
    val scaleSpec: AnimationSpec<Float> =
        if (reduceMotion) snap() else KuroMotion.spatialSpring()
    val lineAlphaState = animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = alphaSpec,
        label = "lyrics_line_alpha"
    )
    val lineScaleState = animateFloatAsState(
        targetValue = targetScale,
        animationSpec = scaleSpec,
        label = "lyrics_line_scale"
    )

    val noRipple = remember { MutableInteractionSource() }
    val rowModifier = Modifier
        .fillMaxWidth()
        .clickable(
            enabled = isSynced,
            interactionSource = noRipple,
            indication = null
        ) { onClick() }
        .padding(horizontal = 16.dp, vertical = 9.dp)
        .graphicsLayer {
            val lineScale = lineScaleState.value
            scaleX = lineScale
            scaleY = lineScale
            transformOrigin = TransformOrigin(0f, 0.5f)
        }

    Column(
        modifier = rowModifier,
        horizontalAlignment = Alignment.Start
    ) {
        Text(
            text = line.text,
            fontSize = (if (isSynced) LINE_FONT_SP else UNSYNCED_FONT_SP).sp,
            fontWeight = if (isSynced) FontWeight.Bold else FontWeight.SemiBold,
            color = Color.White,
            lineHeight = (if (isSynced) LINE_HEIGHT_SP else UNSYNCED_HEIGHT_SP).sp,
            textAlign = TextAlign.Start,
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { alpha = lineAlphaState.value }
        )
        if (showTranslation && !line.translation.isNullOrBlank()) {
            Text(
                text = line.translation.orEmpty(),
                fontSize = TRANSLATION_FONT_SP.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White,
                lineHeight = 22.sp,
                textAlign = TextAlign.Start,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .graphicsLayer {
                        alpha = (lineAlphaState.value * 0.85f).coerceAtLeast(0.3f)
                    }
            )
        }
    }
}

@Composable
private fun ActionChip(
    label: String,
    icon: (@Composable () -> Unit)?,
    isActive: Boolean,
    onClick: () -> Unit,
    reduceMotion: Boolean = false
) {
    val chipColorSpec: AnimationSpec<Color> =
        if (reduceMotion) snap() else tween(200)
    val bg by animateColorAsState(
        targetValue = if (isActive) Color.White else Color.White.copy(alpha = 0.16f),
        animationSpec = chipColorSpec,
        label = "chip_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (isActive) Color.Black else Color.White,
        animationSpec = chipColorSpec,
        label = "chip_fg"
    )
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable { onClick() }
            .padding(horizontal = if (label.isEmpty()) 12.dp else 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            icon()
            if (label.isNotEmpty()) Spacer(modifier = Modifier.width(6.dp))
        }
        if (label.isNotEmpty()) {
            Text(
                text = label,
                style = Typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                color = fg,
                maxLines = 1
            )
        }
    }
}

/**
 * Thin Spotify-style seek bar. Replaces the Material3 Slider, whose default look
 * (tall pill handle + end "stop" dot) is what made the old bar look broken.
 */
@Composable
private fun LyricsSeekBar(
    progress: Float,
    onScrub: (Float?) -> Unit,
    onSeek: (Float) -> Unit,
    modifier: Modifier = Modifier,
    reduceMotion: Boolean = false
) {
    val density = LocalDensity.current
    val latestOnScrub by rememberUpdatedState(onScrub)
    val latestOnSeek by rememberUpdatedState(onSeek)
    var widthPx by remember { mutableIntStateOf(1) }
    var scrub by remember { mutableStateOf<Float?>(null) }

    val shown = (scrub ?: progress).coerceIn(0f, 1f)
    /* Scrub mengikuti jari; hanya tumbuhnya thumb yang digate. */
    val thumbSizeSpec: AnimationSpec<androidx.compose.ui.unit.Dp> =
        if (reduceMotion) snap() else tween(150)
    val thumbSize by animateDpAsState(
        targetValue = if (scrub != null) 16.dp else 12.dp,
        animationSpec = thumbSizeSpec,
        label = "seek_thumb"
    )
    val thumbPx = with(density) { thumbSize.toPx() }
    /* RTL: the fill is aligned to CenterStart (the right edge in
       RTL) and grows leftwards, so touch fractions and the thumb
       offset must mirror too. Before, touch stayed LTR and the
       thumb offset always moved right, pushing it out of the bar
       as progress grew. */
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    fun fractionAt(x: Float, width: Int): Float {
        if (width <= 0) return 0f
        val f = (x / width).coerceIn(0f, 1f)
        return if (isRtl) 1f - f else f
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(32.dp)
            .onSizeChanged { widthPx = it.width.coerceAtLeast(1) }
            .pointerInput(isRtl) {
                detectTapGestures { offset ->
                    latestOnSeek(fractionAt(offset.x, size.width))
                }
            }
            .pointerInput(isRtl) {
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val f = fractionAt(offset.x, size.width)
                        scrub = f
                        latestOnScrub(f)
                    },
                    onDragEnd = {
                        val f = scrub
                        scrub = null
                        latestOnScrub(null)
                        if (f != null) latestOnSeek(f)
                    },
                    onDragCancel = {
                        scrub = null
                        latestOnScrub(null)
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val f = fractionAt(change.position.x, size.width)
                        scrub = f
                        latestOnScrub(f)
                    }
                )
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(4.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.28f))
        )
        Box(
            modifier = Modifier
                .fillMaxWidth(shown)
                .height(4.dp)
                .clip(CircleShape)
                .background(Color.White)
        )
        Box(
            modifier = Modifier
                .offset {
                    /* Start-aligned thumb sits at the right edge in
                       RTL, so progress moves it left (negative). */
                    val dx = ((widthPx - thumbPx) * shown).roundToInt()
                    IntOffset(if (isRtl) -dx else dx, 0)
                }
                .size(thumbSize)
                .clip(CircleShape)
                .background(Color.White)
        )
    }
}

@Composable
private fun LyricsBottomControls(
    track: Track,
    viewModel: MusicViewModel,
    isPlaying: Boolean,
    isLoadingTrack: Boolean,
    onPlayPauseClick: () -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    reduceMotion: Boolean = false
) {
    val currentPositionMs by viewModel.playbackPosition.collectAsState()
    val durationMs by viewModel.duration.collectAsState()

    val effectiveDuration = if (durationMs > 0) durationMs else (track.durationSeconds * 1000L).coerceAtLeast(1L)
    val progress = (currentPositionMs.toFloat() / effectiveDuration.toFloat()).coerceIn(0f, 1f)

    var scrubProgress by remember { mutableStateOf<Float?>(null) }
    val displayCurrentMs = scrubProgress?.let { (it * effectiveDuration).toLong() } ?: currentPositionMs

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = 16.dp)
    ) {
        LyricsSeekBar(
            progress = progress,
            onScrub = { scrubProgress = it },
            onSeek = { f -> viewModel.seekTo((f * effectiveDuration).toLong()) },
            reduceMotion = reduceMotion
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatMs(displayCurrentMs),
                style = Typography.bodySmall.copy(fontSize = 12.sp),
                color = Color.White.copy(alpha = 0.72f)
            )
            Text(
                text = formatMs(effectiveDuration),
                style = Typography.bodySmall.copy(fontSize = 12.sp),
                color = Color.White.copy(alpha = 0.72f)
            )
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onPreviousClick, modifier = Modifier.size(56.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_kuro_rewind),
                    contentDescription = stringResource(R.string.widget_previous_desc),
                    tint = Color.White,
                    modifier = Modifier.size(32.dp)
                )
            }
            Spacer(modifier = Modifier.width(24.dp))
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color.White),
                contentAlignment = Alignment.Center
            ) {
                if (isLoadingTrack) {
                    CircularProgressIndicator(
                        color = Color.Black,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(28.dp)
                    )
                } else {
                    IconButton(
                        onClick = onPlayPauseClick,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Icon(
                            painter = if (isPlaying) painterResource(R.drawable.ic_kuro_pause) else painterResource(R.drawable.ic_kuro_play),
                            contentDescription = stringResource(R.string.widget_play_desc),
                            tint = Color.Black,
                            modifier = Modifier.size(30.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(24.dp))
            IconButton(onClick = onNextClick, modifier = Modifier.size(56.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_kuro_fast_forward),
                    contentDescription = stringResource(R.string.widget_next_desc),
                    tint = Color.White,
                    modifier = Modifier.size(32.dp)
                )
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    if (ms <= 0) return "0:00"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format("%d:%02d", minutes, seconds)
}

/**
 * Three pulsing dots shown while the song is in its intro or an instrumental gap,
 * the same cue Spotify gives before the first line. It always reserves its height so
 * the list never jumps when the dots appear or disappear.
 */
@Composable
private fun IntroDots(visible: Boolean, reduceMotion: Boolean) {
    val dotsAlphaSpec: AnimationSpec<Float> =
        if (reduceMotion) snap() else KuroMotion.slowEffects()
    val dotsAlpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = dotsAlphaSpec,
        label = "intro_dots_alpha"
    )
    /* Transisi tak hingga hanya hidup selagi titik terlihat (atau sedang
       fade-out); sebelumnya ia berdenyut terus di balik alpha 0 selama
       lagu berjalan (audit efisiensi #18). Tinggi tetap direservasi. */
    if (!visible && dotsAlpha == 0f) {
        Spacer(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
        )
        return
    }
    /* Reduce motion: titik statis, tanpa denyut tak hingga. */
    if (reduceMotion) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .padding(horizontal = 16.dp)
                .graphicsLayer { alpha = dotsAlpha * 0.8f },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(3) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                )
            }
        }
        return
    }
    val transition = rememberInfiniteTransition(label = "intro_dots")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .padding(horizontal = 16.dp)
            .graphicsLayer { alpha = dotsAlpha },
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        repeat(3) { i ->
            val pulseState = transition.animateFloat(
                initialValue = 0.55f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(600, delayMillis = i * 160, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "intro_dot_$i"
            )
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .graphicsLayer {
                        /* Baca state di fase layer: denyut tidak
                           me-recompose baris titik per frame. */
                        val pulse = pulseState.value
                        scaleX = pulse
                        scaleY = pulse
                        alpha = pulse
                    }
                    .clip(CircleShape)
                    .background(Color.White)
            )
        }
    }
}
