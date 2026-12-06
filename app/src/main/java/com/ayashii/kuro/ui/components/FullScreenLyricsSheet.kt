package com.ayashii.kuro.ui.components

import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.lyrics.LrcParser
import com.ayashii.kuro.data.lyrics.LyricsData
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.settings.SettingsManager
import com.ayashii.kuro.ui.motion.rememberKuroHaptics
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.delay

private const val MANUAL_SCROLL_PAUSE_MS = 4000L

private const val ACTIVE_LINE_LANDING_FRACTION = 0.5f

private const val ACTIVE_FONT_SP = 26f
private const val IDLE_FONT_SP = 18f
private const val TRANSLATION_FONT_SP = 13.5f

private val ACTIVE_SLOT_HEIGHT = 72.dp
private val TRANSLATION_SLOT_HEIGHT = 26.dp
private val LINE_GAP = 18.dp

private const val LINE_FADE_MS = 260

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
    val colors = KuroAppTheme.colors
    val dominantColor = rememberDynamicDominantColor(track.thumbnailUrlForDisplay(768))
    val baseBg = colors.background
    val lyricsGradient = remember(dominantColor, baseBg, colors.isDark) {
        val topWeight = if (colors.isDark) 0.42f else 0.22f
        val midWeight = if (colors.isDark) 0.16f else 0.08f
        val topTint = androidx.compose.ui.graphics.lerp(baseBg, dominantColor, topWeight)
        val midTint = androidx.compose.ui.graphics.lerp(baseBg, dominantColor, midWeight)
        Brush.verticalGradient(
            0.0f to topTint,
            0.28f to midTint,
            0.58f to baseBg,
            1.0f to baseBg
        )
    }
    val supportsRenderBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    val sanitizedLyrics = remember(lyricsData) {
        lyricsData?.let { data ->
            val clean = LrcParser.sanitizeLines(data.lines)
            data.copy(lines = clean)
        }
    }

    val settingsManager = remember { SettingsManager.getInstance() }
    val currentLyricsLanguage by settingsManager.lyricsLanguage.collectAsState()
    val autoTranslateSetting by settingsManager.autoTranslate.collectAsState()
    var showTranslation by remember { mutableStateOf(autoTranslateSetting) }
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

    val settledDragY by animateFloatAsState(
        targetValue = dragOffsetY,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium
        ),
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

    val density = LocalDensity.current
    var lyricsViewportPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(activeIndex, autoScrollResumeTick, isDismissRequested, lyricsViewportPx) {
        if (activeIndex < 0 || isDismissRequested || lyricsViewportPx <= 0) return@LaunchedEffect
        val userPaused = lastUserScrollAtMs != 0L &&
            SystemClock.elapsedRealtime() - lastUserScrollAtMs < MANUAL_SCROLL_PAUSE_MS
        if (userPaused || listState.isScrollInProgress) return@LaunchedEffect
        val approxBlockPx = with(density) { (ACTIVE_SLOT_HEIGHT + TRANSLATION_SLOT_HEIGHT + LINE_GAP).toPx() }
        val centerOffset = (lyricsViewportPx * ACTIVE_LINE_LANDING_FRACTION - approxBlockPx / 2f)
            .toInt()
            .coerceAtLeast(0)
        isAutoScrolling = true
        try {
            val distance = activeIndex - listState.firstVisibleItemIndex
            if (distance > 12 || distance < -4) {
                listState.scrollToItem((activeIndex - 4).coerceAtLeast(0))
            }
            listState.animateScrollToItem(activeIndex, -centerOffset)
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
            .graphicsLayer {
                val currentY = animatedDragY.coerceAtLeast(0f)
                val dismissProgress = (currentY / 540f).coerceIn(0f, 1f)
                translationY = currentY
                alpha = 1f - (dismissProgress * 0.16f)
            }
            .background(baseBg)
            .nestedScroll(lyricsNestedScroll)
    ) {
        AsyncImage(
            model = track.thumbnailUrlForDisplay(384),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer {
                    scaleX = 1.25f
                    scaleY = 1.25f
                    alpha = if (supportsRenderBlur) 0.85f else 0.24f
                }
                .blur(28.dp)
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(baseBg.copy(alpha = 0.58f))
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer { alpha = 0.82f }
                .background(lyricsGradient)
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 20.dp)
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
                        .background(colors.textMuted.copy(alpha = 0.36f))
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
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.KeyboardArrowDown,
                            contentDescription = stringResource(R.string.action_close),
                            tint = colors.textPrimary,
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
                            style = Typography.titleMedium.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = track.artist,
                            style = Typography.bodySmall.copy(fontSize = 12.sp),
                            color = colors.textMuted,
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
            ) {
                val viewportMaxHeight = maxHeight
                Box(
                    modifier = Modifier.fillMaxSize()
                ) {
                    if (sanitizedLyrics == null || sanitizedLyrics.lines.isEmpty()) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.player_lyrics_unavailable),
                                style = Typography.titleMedium,
                                color = colors.textMuted
                            )
                        }
                    } else {
                        val topFadeHeight = viewportMaxHeight * 0.18f
                        val bottomFadeHeight = viewportMaxHeight * 0.16f

                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer { alpha = 1f },
                            contentPadding = PaddingValues(
                                top = 12.dp,
                                bottom = viewportMaxHeight * ACTIVE_LINE_LANDING_FRACTION + 48.dp
                            )
                        ) {
                            itemsIndexed(
                                items = sanitizedLyrics.lines,
                                key = { _, item -> "${item.timeMs}_${item.text.hashCode()}" }
                            ) { index, line ->
                                LyricRow(
                                    line = line,
                                    distance = if (activeIndex < 0) Int.MAX_VALUE else index - activeIndex,
                                    isSynced = sanitizedLyrics.isSynced,
                                    showTranslation = showTranslation,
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

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(topFadeHeight)
                                .align(Alignment.TopCenter)
                                .background(
                                    Brush.verticalGradient(
                                        0f to baseBg.copy(alpha = 0.92f),
                                        1f to Color.Transparent
                                    )
                                )
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(bottomFadeHeight)
                                .align(Alignment.BottomCenter)
                                .background(
                                    Brush.verticalGradient(
                                        0f to Color.Transparent,
                                        1f to baseBg.copy(alpha = 0.92f)
                                    )
                                )
                        )
                    }
                }
            }

            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                ActionChip(
                    label = stringResource(R.string.player_share),
                    icon = {
                        Icon(
                            imageVector = Icons.Outlined.Share,
                            contentDescription = null,
                            tint = colors.textPrimary,
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    isActive = false,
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
                    label = "${stringResource(R.string.player_translate_lyrics)} · ${currentLyricsLanguage.deeplCode.uppercase()}",
                    icon = {
                        Icon(
                            imageVector = Icons.Outlined.Translate,
                            contentDescription = null,
                            tint = if (showTranslation) colors.background else colors.textPrimary,
                            modifier = Modifier.size(15.dp)
                        )
                    },
                    isActive = showTranslation,
                    onClick = {
                        showTranslation = !showTranslation
                        settingsManager.setAutoTranslate(showTranslation)
                    }
                )
                ActionChip(
                    label = currentLyricsLanguage.displayName.substringBefore(" ("),
                    icon = null,
                    isActive = false,
                    onClick = { showLangPickerDialog = true }
                )
            }

            LyricsBottomControls(
                track = track,
                viewModel = viewModel,
                isPlaying = isPlaying,
                isLoadingTrack = isLoadingTrack,
                onPlayPauseClick = onPlayPauseClick,
                onPreviousClick = { viewModel.skipPrevious() },
                onNextClick = { viewModel.skipNext() }
            )
        }
    }

    if (showLangPickerDialog) {
        LyricsLanguagePickerDialog(
            currentLyricsLanguage = currentLyricsLanguage,
            onSelectLanguage = { selected ->
                settingsManager.setLyricsLanguage(selected)
                showTranslation = true
                viewModel.retranslateActiveLyrics(sanitizedLyrics, selected)
                showLangPickerDialog = false
            },
            onDismiss = { showLangPickerDialog = false }
        )
    }
}

@Composable
private fun LyricRow(
    line: com.ayashii.kuro.data.lyrics.LyricLine,
    distance: Int,
    isSynced: Boolean,
    showTranslation: Boolean,
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val isActive = distance == 0
    val absDistance = kotlin.math.abs(distance)

    val targetAlpha = when {
        !isSynced -> 0.92f
        isActive -> 1f
        absDistance == 1 -> 0.68f
        absDistance == 2 -> 0.46f
        absDistance == 3 -> 0.30f
        absDistance == 4 -> 0.18f
        else -> 0.10f
    }

    val idleAlpha by animateFloatAsState(
        targetValue = if (isActive) 0f else targetAlpha,
        animationSpec = tween(LINE_FADE_MS, easing = FastOutSlowInEasing),
        label = "lyrics_idle_alpha"
    )

    val activeAlpha by animateFloatAsState(
        targetValue = if (isActive) 1f else 0f,
        animationSpec = tween(LINE_FADE_MS, easing = FastOutSlowInEasing),
        label = "lyrics_active_alpha"
    )

    val textColor by animateColorAsState(
        targetValue = if (isActive) colors.textPrimary else colors.textSecondary,
        animationSpec = tween(LINE_FADE_MS, easing = FastOutSlowInEasing),
        label = "lyrics_line_color"
    )

    val translationTarget = when {
        !showTranslation || line.translation.isNullOrBlank() -> 0f
        !isSynced -> 0.8f
        isActive -> 1f
        else -> 0f
    }

    val translationAlpha by animateFloatAsState(
        targetValue = translationTarget,
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "lyrics_translation_alpha"
    )

    val verticalPadding = 4.dp
    val textAlign = TextAlign.Center
    val rowModifier = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(14.dp))
        .clickable(enabled = isSynced) {
            onClick()
        }
        .padding(horizontal = 8.dp, vertical = verticalPadding)

    Column(
        modifier = rowModifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .height(ACTIVE_SLOT_HEIGHT)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = line.text,
                fontSize = IDLE_FONT_SP.sp,
                fontWeight = FontWeight.SemiBold,
                color = textColor,
                lineHeight = 22.sp,
                textAlign = textAlign,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer { alpha = idleAlpha }
            )
            Text(
                text = line.text,
                fontSize = ACTIVE_FONT_SP.sp,
                fontWeight = FontWeight.Bold,
                color = colors.textPrimary,
                lineHeight = 32.sp,
                textAlign = textAlign,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.graphicsLayer { alpha = activeAlpha }
            )
        }
        if (!line.translation.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .height(TRANSLATION_SLOT_HEIGHT)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = line.translation.orEmpty(),
                    fontSize = TRANSLATION_FONT_SP.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textMuted,
                    lineHeight = 17.sp,
                    textAlign = textAlign,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.graphicsLayer { alpha = translationAlpha }
                )
            }
        }
        Spacer(modifier = Modifier.height(LINE_GAP))
    }
}

@Composable
private fun ActionChip(
    label: String,
    icon: (@Composable () -> Unit)?,
    isActive: Boolean,
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val bg by animateColorAsState(
        targetValue = if (isActive) colors.textPrimary else colors.card,
        animationSpec = tween(180),
        label = "chip_bg"
    )
    val fg by animateColorAsState(
        targetValue = if (isActive) colors.background else colors.textPrimary,
        animationSpec = tween(180),
        label = "chip_fg"
    )
    val borderColor by animateColorAsState(
        targetValue = if (isActive) colors.textPrimary else colors.border,
        animationSpec = tween(180),
        label = "chip_border"
    )
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .border(1.dp, borderColor, RoundedCornerShape(20.dp))
            .clickable { onClick() }
            .padding(horizontal = 13.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            icon()
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(
            text = label,
            style = Typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
            color = fg,
            maxLines = 1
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
    onNextClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val currentPositionMs by viewModel.playbackPosition.collectAsState()
    val durationMs by viewModel.duration.collectAsState()

    val effectiveDuration = if (durationMs > 0) durationMs else (track.durationSeconds * 1000L).coerceAtLeast(1L)
    val progress = (currentPositionMs.toFloat() / effectiveDuration.toFloat()).coerceIn(0f, 1f)

    var isDragging by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableFloatStateOf(0f) }

    val displayProgress = if (isDragging) dragProgress else progress
    val displayCurrentMs = if (isDragging) (dragProgress * effectiveDuration).toLong() else currentPositionMs

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(bottom = 16.dp)
    ) {
        Slider(
            value = displayProgress,
            onValueChange = { newProgress ->
                isDragging = true
                dragProgress = newProgress
            },
            onValueChangeFinished = {
                viewModel.seekTo((dragProgress * effectiveDuration).toLong())
                isDragging = false
            },
            colors = SliderDefaults.colors(
                thumbColor = colors.textPrimary,
                activeTrackColor = colors.textPrimary,
                inactiveTrackColor = colors.border
            ),
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatMs(displayCurrentMs),
                style = Typography.bodySmall,
                color = colors.textMuted
            )
            Text(
                text = formatMs(effectiveDuration),
                style = Typography.bodySmall,
                color = colors.textMuted
            )
        }

        Spacer(modifier = Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onPreviousClick, modifier = Modifier.size(48.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_kuro_rewind),
                    contentDescription = stringResource(R.string.widget_previous_desc),
                    tint = colors.textPrimary,
                    modifier = Modifier.size(26.dp)
                )
            }
            Spacer(modifier = Modifier.width(28.dp))
            Box(
                modifier = Modifier
                    .size(52.dp)
                    .clip(CircleShape)
                    .background(colors.textPrimary),
                contentAlignment = Alignment.Center
            ) {
                if (isLoadingTrack) {
                    CircularProgressIndicator(
                        color = colors.background,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(24.dp)
                    )
                } else {
                    IconButton(
                        onClick = onPlayPauseClick,
                        modifier = Modifier.size(52.dp)
                    ) {
                        Icon(
                            painter = if (isPlaying) painterResource(R.drawable.ic_kuro_pause) else painterResource(R.drawable.ic_kuro_play),
                            contentDescription = stringResource(R.string.widget_play_desc),
                            tint = colors.background,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.width(28.dp))
            IconButton(onClick = onNextClick, modifier = Modifier.size(48.dp)) {
                Icon(
                    painter = painterResource(R.drawable.ic_kuro_fast_forward),
                    contentDescription = stringResource(R.string.widget_next_desc),
                    tint = colors.textPrimary,
                    modifier = Modifier.size(26.dp)
                )
            }
        }
    }
}

private fun formatMs(ms: Long): String {
    if (ms <= 0) return "00:00"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format("%02d:%02d", minutes, seconds)
}
