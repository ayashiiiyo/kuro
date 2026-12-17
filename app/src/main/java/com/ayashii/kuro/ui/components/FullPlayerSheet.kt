package com.ayashii.kuro.ui.components

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.BluetoothAudio
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Headphones
import androidx.compose.material.icons.outlined.Lyrics
import androidx.compose.material.icons.outlined.PlaylistAdd
import androidx.compose.material.icons.outlined.Radio
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Speaker
import androidx.compose.material.icons.outlined.ThumbDown
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.Player
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.ayashii.kuro.R
import com.ayashii.kuro.data.lyrics.LrcParser
import com.ayashii.kuro.data.lyrics.LyricsData
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.motion.rememberKuroHaptics
import com.ayashii.kuro.ui.motion.KuroMotion.spatialSpring
import com.ayashii.kuro.ui.motion.kuroPressScale
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.motion.KuroMotion as ThemeKuroMotion
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.dominantGradientBackground
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.delay

/* Share links/text go through ShareTextSanitizer (run-3 #40): the link
   is rebuilt from a validated id, never from the stored or
   controller-supplied Track.url (which can be a signed stream URL or a
   local content URI), and remote title/artist cannot inject their own
   link, bidi/control characters, or unbounded text into the message. */

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun FullPlayerSheet(
    track: Track,
    viewModel: MusicViewModel,
    isPlaying: Boolean,
    isLoading: Boolean = false,
    isShuffle: Boolean = false,
    repeatMode: Int = Player.REPEAT_MODE_OFF,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    onPlayPauseClick: () -> Unit,
    onSkipNextClick: () -> Unit,
    onSkipPreviousClick: () -> Unit,
    onShuffleClick: () -> Unit,
    onRepeatClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    /* Default aman untuk call site lama/preview: perilaku lama ThumbDown
       (skip saja) sampai caller menyambungkan dislike sungguhan. */
    onDislikeClick: () -> Unit = onSkipNextClick,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val kuroHaptics = rememberKuroHaptics()
    val scrollState = rememberScrollState()
    /* Reduce motion: crossfade/slide/scale ganti lagu & play/pause dimatikan. */
    val reduceMotion = rememberReduceMotion()
    val playPauseInteractionSource = remember { MutableInteractionSource() }

    val currentLyrics by viewModel.currentLyrics.collectAsState()
    val audioDeviceState by viewModel.audioDeviceState.collectAsState()
    val relatedTracks by viewModel.relatedTracks.collectAsState()
    val downloadProgress by viewModel.downloadProgress.collectAsState()
    val downloadErrors by viewModel.downloadErrors.collectAsState()
    val offlineTracks by viewModel.offlineTracks.collectAsState()
    val isDownloaded = remember(track.id, offlineTracks) {
        offlineTracks.any { it.track.id == track.id }
    }
    val isDownloading = remember(track.id, downloadProgress) {
        downloadProgress.containsKey(track.id)
    }
    val downloadError = downloadErrors[track.id]

    var topSwitchMode by rememberSaveable { mutableIntStateOf(0) }
    var showAddToPlaylist by rememberSaveable { mutableStateOf(false) }
    var showSettingsDialog by rememberSaveable { mutableStateOf(false) }
    var showOptionsMenu by rememberSaveable { mutableStateOf(false) }
    var showQueueSheet by rememberSaveable { mutableStateOf(false) }
    var showRelatedSheet by rememberSaveable { mutableStateOf(false) }
    var showCommentsSheet by rememberSaveable { mutableStateOf(false) }
    var showFullScreenLyrics by rememberSaveable { mutableStateOf(false) }
    var showTranslationInPreview by rememberSaveable { mutableStateOf(true) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var lastDragDeltaY by remember { mutableFloatStateOf(0f) }
    var isDraggingSheet by remember { mutableStateOf(false) }
    var isDismissingSheet by remember { mutableStateOf(false) }
    var pullUpLyricsY by remember { mutableFloatStateOf(0f) }
    var showHeartBurst by remember { mutableStateOf(false) }

    /* Sheet drag state only resets when the track changes; resetting it on lyrics*/
    /* open/close would zero live drag offsets in the middle of an active gesture.*/
    LaunchedEffect(track.id) {
        dragOffsetY = 0f
        isDraggingSheet = false
        isDismissingSheet = false
        pullUpLyricsY = 0f
    }

    /* Separate effect: only the pull-up-to-lyrics progress clears when the lyrics*/
    /* layer toggles.*/
    LaunchedEffect(showFullScreenLyrics) {
        pullUpLyricsY = 0f
    }

    /* Only fetch comments when the comments sheet is actually opened.*/
    LaunchedEffect(showCommentsSheet, track.id) {
        if (showCommentsSheet) {
            viewModel.loadCommentsForCurrentTrack(track.id, force = false)
        }
    }

    LaunchedEffect(showHeartBurst) {
        if (showHeartBurst) {
            delay(650L)
            showHeartBurst = false
        }
    }

    /* Drag mengikuti jari 1:1 (animatedDragY memakai dragOffsetY mentah
       selagi dragging); yang digate hanya spring settle setelah lepas. */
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
        label = "sheet_drag_offset"
    )
    val animatedDragY = if (isDraggingSheet || isDismissingSheet) dragOffsetY else settledDragY

    BackHandler(enabled = !showFullScreenLyrics) {
        onDismiss()
    }

    BackHandler(enabled = showFullScreenLyrics) {
        showFullScreenLyrics = false
    }

    val colors = KuroAppTheme.colors
    /* State warna dominan hanya dibaca di leaf background di bawah
       (fase draw): tween 450ms tidak lagi me-recompose seluruh sheet
       per frame (audit efisiensi #2). Ekstraksi memakai varian SMALL,
       bukan artwork 640/768. */
    val dominantColorState = rememberDynamicDominantColor(
        track.artworkUrl(ArtworkBucket.SMALL),
        reduceMotion = reduceMotion
    )
    val baseBg = colors.background

    val validLyricsLines = remember(currentLyrics) {
        currentLyrics?.let { LrcParser.sanitizeLines(it.lines) }
            ?.filterNot { it.text.trim().equals("null", ignoreCase = true) }
            ?: emptyList()
    }
    val hasLyricsAvailable = validLyricsLines.isNotEmpty()
    val sanitizedLyricsData = remember(currentLyrics, validLyricsLines) {
        currentLyrics?.copy(lines = validLyricsLines)
    }
    val nestedScrollConnection = remember(scrollState, hasLyricsAvailable) {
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
                if (source == NestedScrollSource.UserInput && pullUpLyricsY > 0f && available.y > 0f) {
                    val nextPull = (pullUpLyricsY - available.y).coerceAtLeast(0f)
                    val consumedY = pullUpLyricsY - nextPull
                    pullUpLyricsY = nextPull
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source == NestedScrollSource.UserInput) {
                    if (available.y > 0f && scrollState.value == 0) {
                        isDraggingSheet = true
                        lastDragDeltaY = available.y
                        dragOffsetY = (dragOffsetY + available.y).coerceAtLeast(0f)
                        return Offset(0f, available.y)
                    } else if (available.y < 0f && scrollState.value >= scrollState.maxValue && hasLyricsAvailable) {
                        pullUpLyricsY = (pullUpLyricsY - available.y).coerceAtMost(180f)
                        if (pullUpLyricsY > 72f && !showFullScreenLyrics) {
                            pullUpLyricsY = 0f
                            dragOffsetY = 0f
                            isDraggingSheet = false
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showFullScreenLyrics = true
                        }
                        return Offset(0f, available.y)
                    }
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                pullUpLyricsY = 0f
                if (dragOffsetY > 0f) {
                    /* Velocity-based dismissal: flick down >= 0.5 px/ms closes the*/
                    /* sheet regardless of accumulated offset (spec feature 1).*/
                    val shouldDismiss = dragOffsetY > 105f ||
                        available.y >= 500f ||
                        (dragOffsetY > 34f && lastDragDeltaY > 11f)
                    isDraggingSheet = false
                    lastDragDeltaY = 0f
                    if (shouldDismiss) {
                        isDismissingSheet = true
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onDismiss()
                    } else {
                        dragOffsetY = 0f
                    }
                    return available
                }
                if (available.y < -1100f && scrollState.value >= scrollState.maxValue && hasLyricsAvailable && !showFullScreenLyrics) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    showFullScreenLyrics = true
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    /* HERO MORPH: sharedBounds on the whole sheet surface, matching MiniPlayer's*/
    /* "player-surface" key. Placed BEFORE clip/background so bounds morph first*/
    /* and visuals are applied on the morphing layer.*/
    val sheetMorphModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            modifier
                .sharedBounds(
                    sharedContentState = rememberSharedContentState(key = "player-surface"),
                    animatedVisibilityScope = animatedVisibilityScope,
                    enter = fadeIn(tween(200, easing = ThemeKuroMotion.EmphasizedDecelerate)),
                    exit = fadeOut(tween(150, easing = ThemeKuroMotion.EmphasizedAccelerate))
                )
        }
    } else {
        modifier
    }

    Box(
        modifier = sheetMorphModifier
            .fillMaxSize()
            .graphicsLayer {
                val currentY = animatedDragY.coerceAtLeast(0f)
                val dismissProgress = (currentY / 560f).coerceIn(0f, 1f)
                translationY = currentY
                alpha = 1f - (dismissProgress * 0.16f)
            }
            .background(baseBg)
            /* Background crossfade toward the artwork's extracted color
               (pacing is handled by rememberDynamicDominantColor's 450ms
               animateColorAsState; the lerp weights keep the ambience
               subtle rather than a flat fill). */
            .dominantGradientBackground(dominantColorState) { dominantColor ->
                val topWeight = if (colors.isDark) 0.42f else 0.22f
                val midWeight = if (colors.isDark) 0.16f else 0.08f
                Brush.verticalGradient(
                    0.0f to androidx.compose.ui.graphics.lerp(baseBg, dominantColor, topWeight),
                    0.38f to androidx.compose.ui.graphics.lerp(baseBg, dominantColor, midWeight),
                    0.70f to baseBg,
                    1.0f to baseBg
                )
            }
            .nestedScroll(nestedScrollConnection)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .pointerInput(hasLyricsAvailable) {
                            detectVerticalDragGestures(
                                onDragStart = {
                                    isDraggingSheet = true
                                    lastDragDeltaY = 0f
                                },
                                onDragEnd = {
                                    /* Velocity-based decision: a flick down >= 0.5 px/ms*/
                                    /* closes the sheet even from a small offset.*/
                                    val shouldDismiss = dragOffsetY > 90f ||
                                        lastDragDeltaY >= 0.5f ||
                                        (dragOffsetY > 30f && lastDragDeltaY > 11f)
                                    isDraggingSheet = false
                                    lastDragDeltaY = 0f
                                    if (shouldDismiss) {
                                        isDismissingSheet = true
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onDismiss()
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
                                    } else if (dragAmount < -18f && hasLyricsAvailable && !showFullScreenLyrics) {
                                        isDraggingSheet = false
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        showFullScreenLyrics = true
                                        change.consume()
                                    }
                                }
                            )
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Collapse Player",
                                tint = colors.textPrimary,
                                modifier = Modifier.size(30.dp)
                            )
                        }

                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.card.copy(alpha = 0.92f))
                                .border(1.dp, colors.border.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                                .padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val switchIcons = listOf(
                                Icons.Outlined.Headphones to "Song",
                                Icons.Outlined.Lyrics to "Lyrics"
                            )
                            switchIcons.forEachIndexed { idx, (iconVec, desc) ->
                                val active = topSwitchMode == idx
                                val pillBgSpec: AnimationSpec<Color> =
                                    if (reduceMotion) snap() else tween(200)
                                val pillBg by animateColorAsState(
                                    targetValue = if (active) colors.textPrimary.copy(alpha = 0.16f) else Color.Transparent,
                                    animationSpec = pillBgSpec,
                                    label = "top_switch_bg_$idx"
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(pillBg)
                                        .clickable {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            topSwitchMode = idx
                                        }
                                        .padding(horizontal = 18.dp, vertical = 7.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = iconVec,
                                        contentDescription = desc,
                                        tint = if (active) colors.textPrimary else colors.textMuted,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = { viewModel.openAudioOutputSettings() },
                                modifier = Modifier.size(36.dp)
                            ) {
                                val outIcon = when (audioDeviceState.iconType) {
                                    com.ayashii.kuro.data.audio.OutputType.WIRED -> Icons.Outlined.Headphones
                                    com.ayashii.kuro.data.audio.OutputType.BLUETOOTH -> Icons.Outlined.BluetoothAudio
                                    com.ayashii.kuro.data.audio.OutputType.SPEAKER -> Icons.Outlined.Speaker
                                }
                                Icon(
                                    imageVector = outIcon,
                                    contentDescription = "Audio Output",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            IconButton(
                                onClick = { showOptionsMenu = true },
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "Options",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ArtworkSection(
                        track = track,
                        viewModel = viewModel,
                        sharedTransitionScope = sharedTransitionScope,
                        animatedVisibilityScope = animatedVisibilityScope,
                        kuroHaptics = kuroHaptics,
                        onSeekBy = viewModel::seekBy,
                        topSwitchMode = topSwitchMode,
                        sanitizedLyricsData = sanitizedLyricsData,
                        showTranslationInPreview = showTranslationInPreview,
                        onToggleTranslation = { showTranslationInPreview = !showTranslationInPreview },
                        onExpandFull = { showFullScreenLyrics = true },
                        onDoubleTapFavorite = {
                            showHeartBurst = true
                            if (!track.isFavorite) {
                                onFavoriteClick()
                            }
                        },
                        reduceMotion = reduceMotion
                    )

                    androidx.compose.animation.AnimatedVisibility(
                        visible = showHeartBurst,
                        /* Reduce motion: hati tampil statis sebentar,
                           tanpa burst scale/fade. */
                        enter = if (reduceMotion) {
                            EnterTransition.None
                        } else {
                            scaleIn(
                                initialScale = 0.4f,
                                animationSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium
                                )
                            ) + fadeIn(tween(150))
                        },
                        exit = if (reduceMotion) {
                            ExitTransition.None
                        } else {
                            scaleOut(targetScale = 1.35f, animationSpec = tween(200)) +
                                fadeOut(tween(200))
                        }
                    ) {
                        Box(
                            modifier = Modifier
                                .size(84.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.45f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Favorite,
                                contentDescription = null,
                                tint = PureWhite,
                                modifier = Modifier.size(48.dp)
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                if (topSwitchMode == 0) {
                    LiveLyricSnippet(
                        lyricsData = sanitizedLyricsData,
                        viewModel = viewModel,
                        onClick = { showFullScreenLyrics = true },
                        reduceMotion = reduceMotion
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp)
                        .clickable { showRelatedSheet = true }
                ) {
                    AnimatedContent(
                        targetState = track,
                        contentKey = { it.id },
                        transitionSpec = {
                            /* Judul/artis geser naik tipis + fade saat ganti lagu:
                               masuk 240 ms dari bawah (seperempat tinggi blok
                               teks), keluar 150 ms ke atas. Reduce motion:
                               langsung ganti, tanpa slide/fade. */
                            if (reduceMotion) {
                                EnterTransition.None togetherWith ExitTransition.None
                            } else {
                                (fadeIn(ThemeKuroMotion.trackTitleEffects()) +
                                    slideInVertically(ThemeKuroMotion.trackTitleEffects()) { height -> height / 4 })
                                    .togetherWith(
                                        fadeOut(tween(150)) +
                                            slideOutVertically(tween(150)) { height -> -height / 4 }
                                    )
                            }
                        },
                        label = "full_player_title"
                    ) { animatedTrack ->
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = animatedTrack.title,
                                    style = Typography.headlineMedium.copy(
                                        fontSize = 20.sp,
                                        fontWeight = FontWeight.Bold
                                    ),
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowRight,
                                    contentDescription = "Related Info",
                                    tint = colors.textMuted,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(3.dp))
                            Text(
                                text = animatedTrack.artist,
                                style = Typography.titleMedium.copy(
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                color = colors.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                /* Authentic YouTube Music 2026 Action Pill Carousel */
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    item(key = "pill_like_dislike") {
                        val favTintSpec: AnimationSpec<Color> =
                            if (reduceMotion) snap() else tween(durationMillis = 200)
                        val favTint by animateColorAsState(
                            targetValue = if (track.isFavorite) colors.textPrimary else colors.textSecondary,
                            animationSpec = favTintSpec,
                            label = "player_fav_tint"
                        )
                        Row(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.card.copy(alpha = 0.92f))
                                .border(1.dp, colors.border.copy(alpha = 0.55f), RoundedCornerShape(16.dp)),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                modifier = Modifier
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onFavoriteClick()
                                    }
                                    .padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AnimatedContent(
                                    targetState = track.isFavorite,
                                    transitionSpec = {
                                        if (reduceMotion) {
                                            EnterTransition.None togetherWith
                                                ExitTransition.None
                                        } else {
                                            (scaleIn(
                                                initialScale = 0.55f,
                                                animationSpec = ThemeKuroMotion.appleSnappySpring()
                                            ) + fadeIn(tween(150)))
                                                .togetherWith(
                                                    scaleOut(
                                                        targetScale = 0.55f,
                                                        animationSpec = tween(150)
                                                    ) + fadeOut(tween(150))
                                                )
                                        }
                                    },
                                    label = "player_fav_icon_morph"
                                ) { isFav ->
                                    Icon(
                                        imageVector = if (isFav) Icons.Filled.ThumbUp else Icons.Outlined.ThumbUp,
                                        contentDescription = "Like",
                                        tint = favTint,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = if (track.isFavorite) "Liked" else "Like",
                                    style = Typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.textPrimary
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .width(1.dp)
                                    .height(18.dp)
                                    .background(colors.border)
                            )
                            Box(
                                modifier = Modifier
                                    .clickable {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onDislikeClick()
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ThumbDown,
                                    contentDescription = "Dislike / Skip",
                                    tint = colors.textMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }

                    item(key = "pill_lyrics") {
                        YtmActionPill(
                            icon = Icons.Outlined.Lyrics,
                            label = stringResource(R.string.player_lyrics),
                            isActive = showFullScreenLyrics || topSwitchMode == 1,
                            onClick = { showFullScreenLyrics = true }
                        )
                    }

                    item(key = "pill_comments") {
                        val cCount = viewModel.trackComments.collectAsState().value.commentCountText
                        val cLabel = if (cCount.isNotBlank() && !cCount.equals("Comments", ignoreCase = true)) {
                            cCount
                        } else {
                            "Comments"
                        }
                        YtmActionPill(
                            icon = Icons.Outlined.ChatBubbleOutline,
                            label = cLabel,
                            onClick = { showCommentsSheet = true }
                        )
                    }

                    item(key = "pill_save") {
                        YtmActionPill(
                            icon = Icons.Outlined.PlaylistAdd,
                            label = stringResource(R.string.player_save),
                            onClick = { showAddToPlaylist = true }
                        )
                    }

                    item(key = "pill_download") {
                        /* Failures stay visible on the pill itself (no modal); the
                           same pill re-queues the download on tap. */
                        val dlLabel = when {
                            downloadError != null -> "Retry download"
                            isDownloaded -> "Downloaded"
                            isDownloading -> "Saving…"
                            else -> "Download"
                        }
                        YtmActionPill(
                            icon = when {
                                downloadError != null -> Icons.Outlined.ErrorOutline
                                isDownloaded -> Icons.Default.Check
                                else -> Icons.Outlined.Download
                            },
                            label = dlLabel,
                            isActive = isDownloaded,
                            onClick = {
                                if (!isDownloaded && !isDownloading) {
                                    viewModel.downloadTrack(track)
                                }
                            }
                        )
                    }

                    item(key = "pill_share") {
                        YtmActionPill(
                            icon = Icons.Outlined.Share,
                            label = stringResource(R.string.player_share),
                            onClick = {
                                val shareUrl = canonicalTrackShareUrl(track)
                                if (shareUrl != null) try {
                                    val safeTitle = sanitizeShareText(track.title, maxLength = 120, fallback = "Unknown Title")
                                    val safeArtist = sanitizeShareText(track.artist, maxLength = 80, fallback = "Unknown Artist")
                                    val shareTemplate = context.getString(R.string.player_share_text, safeTitle, safeArtist, shareUrl)
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        putExtra(Intent.EXTRA_TEXT, shareTemplate)
                                        type = "text/plain"
                                    }
                                    val chooser = Intent.createChooser(sendIntent, context.getString(R.string.player_share_via)).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(chooser)
                                } catch (_: Exception) {}
                            }
                        )
                    }

                    item(key = "pill_radio") {
                        YtmActionPill(
                            icon = Icons.Outlined.Radio,
                            label = "Radio",
                            onClick = { showRelatedSheet = true }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                PlayerScrubber(
                    viewModel = viewModel,
                    track = track,
                    reduceMotion = reduceMotion,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onShuffleClick,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Shuffle,
                                contentDescription = "Shuffle",
                                tint = if (isShuffle) colors.textPrimary else colors.textSecondary.copy(alpha = 0.4f),
                                modifier = Modifier.size(24.dp)
                            )
                            if (isShuffle) {
                                Box(
                                    modifier = Modifier
                                        .size(4.dp)
                                        .clip(CircleShape)
                                        .background(colors.textPrimary)
                                        .align(Alignment.BottomCenter)
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = onSkipPreviousClick,
                        modifier = Modifier.size(52.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_kuro_rewind),
                            contentDescription = "Previous Track",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(32.dp)
                        )
                    }

                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            /* Tombol membal kecil saat ditekan (0.94, fastSpring);
                               state dibaca di graphicsLayer leaf, bukan di body. */
                            .kuroPressScale(
                                interactionSource = playPauseInteractionSource,
                                pressedScale = 0.94f,
                                reduceMotion = reduceMotion
                            )
                            .clip(CircleShape)
                            .background(colors.textPrimary),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isLoading) {
                            CircularProgressIndicator(
                                color = colors.background,
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(32.dp)
                            )
                        } else {
                            IconButton(
                                onClick = onPlayPauseClick,
                                interactionSource = playPauseInteractionSource,
                                modifier = Modifier.size(72.dp)
                            ) {
                                /* PLAY/PAUSE MORPH: ikon crossfade+scale ~150 ms di
                                   tombol yang sama. Reduce motion: ganti langsung. */
                                AnimatedContent(
                                    targetState = isPlaying,
                                    transitionSpec = {
                                        if (reduceMotion) {
                                            EnterTransition.None togetherWith ExitTransition.None
                                        } else {
                                            (scaleIn(
                                                initialScale = 0.6f,
                                                animationSpec = ThemeKuroMotion.fastSpring()
                                            ) + fadeIn(tween(150)))
                                                .togetherWith(
                                                    scaleOut(
                                                        targetScale = 0.6f,
                                                        animationSpec = tween(150)
                                                    ) + fadeOut(tween(150))
                                                )
                                        }
                                    },
                                    label = "full_playpause_morph"
                                ) { playing ->
                                    Icon(
                                        painter = if (playing) painterResource(R.drawable.ic_kuro_pause) else painterResource(R.drawable.ic_kuro_play),
                                        contentDescription = if (playing) "Pause" else "Play",
                                        tint = colors.background,
                                        modifier = Modifier.size(34.dp)
                                    )
                                }
                            }
                        }
                    }

                    IconButton(
                        onClick = onSkipNextClick,
                        modifier = Modifier.size(52.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_kuro_fast_forward),
                            contentDescription = "Next Track",
                            tint = colors.textPrimary,
                            modifier = Modifier.size(32.dp)
                        )
                    }

                    IconButton(
                        onClick = onRepeatClick,
                        modifier = Modifier.size(48.dp)
                    ) {
                        val icon = if (repeatMode == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat
                        val tint = if (repeatMode != Player.REPEAT_MODE_OFF) colors.textPrimary else colors.textSecondary.copy(alpha = 0.4f)
                        Icon(
                            imageVector = icon,
                            contentDescription = "Repeat",
                            tint = tint,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
            }

            /* Authentic YouTube Music 2026 Split-View Up Next / Mix Bottom Handle Drawer */
            val upcoming by viewModel.upcoming.collectAsState()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                    .background(colors.surface)
                    .border(
                        1.dp,
                        colors.border.copy(alpha = 0.5f),
                        RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
                    )
                    .clickable { showQueueSheet = true }
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { change, dragAmount ->
                            if (dragAmount < -14f) {
                                change.consume()
                                showQueueSheet = true
                            }
                        }
                    }
                    .padding(top = 8.dp, bottom = 12.dp, start = 20.dp, end = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(colors.textMuted.copy(alpha = 0.45f))
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.player_mix_title, track.title),
                            style = Typography.titleSmall.copy(
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold
                            ),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = androidx.compose.ui.res.pluralStringResource(R.plurals.up_next_count, upcoming.size, upcoming.size),
                            style = Typography.labelSmall.copy(fontSize = 12.sp),
                            color = colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.card)
                                .border(1.dp, colors.border.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                                .clickable { showRelatedSheet = true }
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.player_related),
                                style = Typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.textPrimary
                            )
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(colors.card)
                                .border(1.dp, colors.border.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                                .clickable { showQueueSheet = true }
                                .padding(horizontal = 12.dp, vertical = 12.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.player_queue),
                                style = Typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = colors.textPrimary
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = showFullScreenLyrics,
            enter = if (reduceMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(200, easing = ThemeKuroMotion.EmphasizedDecelerate)) +
                    slideInVertically(
                        animationSpec = tween(300, easing = ThemeKuroMotion.EmphasizedDecelerate),
                        initialOffsetY = { it }
                    )
            },
            exit = if (reduceMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(150, easing = ThemeKuroMotion.EmphasizedDecelerate)) +
                    slideOutVertically(
                        animationSpec = tween(200, easing = ThemeKuroMotion.EmphasizedDecelerate),
                        targetOffsetY = { it }
                    )
            }
        ) {
            FullScreenLyricsSheet(
                track = track,
                lyricsData = sanitizedLyricsData,
                viewModel = viewModel,
                isPlaying = isPlaying,
                isLoadingTrack = isLoading,
                onPlayPauseClick = onPlayPauseClick,
                onDismiss = { showFullScreenLyrics = false }
            )
        }
    }

    if (showOptionsMenu) {
        TrackOptionsBottomSheet(
            track = track,
            viewModel = viewModel,
            onDismiss = { showOptionsMenu = false },
            onOpenLyrics = { showFullScreenLyrics = true },
            onOpenQueue = { showQueueSheet = true },
            onAddToPlaylist = {
                /* Close the options sheet first so the playlist dialog is not*/
                /* rendered behind a still-composed bottom sheet.*/
                showOptionsMenu = false
                showAddToPlaylist = true
            },
            onOpenSettings = {
                showOptionsMenu = false
                showSettingsDialog = true
            }
        )
    }

    if (showQueueSheet) {
        QueueBottomSheet(
            viewModel = viewModel,
            onDismiss = { showQueueSheet = false }
        )
    }

    if (showCommentsSheet) {
        CommentsBottomSheet(
            track = track,
            viewModel = viewModel,
            onDismiss = { showCommentsSheet = false }
        )
    }

    if (showRelatedSheet) {
        RelatedTracksBottomSheet(
            currentTrack = track,
            relatedTracks = relatedTracks,
            viewModel = viewModel,
            onDismiss = { showRelatedSheet = false }
        )
    }

    if (showAddToPlaylist) {
        AddToPlaylistDialog(
            track = track,
            viewModel = viewModel,
            onDismiss = { showAddToPlaylist = false }
        )
    }

    if (showSettingsDialog) {
        SettingsDialog(
            onDismiss = { showSettingsDialog = false }
        )
    }
}

@Composable
private fun YtmActionPill(
    icon: ImageVector,
    label: String,
    isActive: Boolean = false,
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .height(36.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(if (isActive) colors.accent else colors.card.copy(alpha = 0.9f))
            .border(
                1.dp,
                if (isActive) colors.accent else colors.border.copy(alpha = 0.6f),
                RoundedCornerShape(16.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (isActive) colors.background else colors.textPrimary,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = label,
            style = Typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
            color = if (isActive) colors.background else colors.textPrimary,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
private fun InlineArtworkLyricsPane(
    lyricsData: LyricsData,
    viewModel: MusicViewModel,
    showTranslation: Boolean,
    onToggleTranslation: () -> Unit,
    onExpandFull: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val currentPositionMs by viewModel.playbackPosition.collectAsState()
    val activeIdx by remember(lyricsData) {
        derivedStateOf {
            lyricsData.getCurrentLineIndex(currentPositionMs)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.card)
            .clickable(onClick = onExpandFull)
            .padding(18.dp)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.player_lyrics_preview),
                    style = Typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.textMuted
                )
                IconButton(
                    onClick = onToggleTranslation,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Translate,
                        contentDescription = "Toggle Translation",
                        tint = if (showTranslation) colors.textPrimary else colors.textMuted,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            val lines = lyricsData.lines
            val startIdx = if (activeIdx >= 0) (activeIdx - 1).coerceAtLeast(0) else 0
            val visibleLines = lines.drop(startIdx).take(5)

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.Center
            ) {
                visibleLines.forEachIndexed { offset, line ->
                    val isCurrent = (startIdx + offset) == activeIdx
                    Text(
                        text = line.text,
                        style = Typography.titleMedium.copy(
                            fontSize = if (isCurrent) 18.sp else 16.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                            lineHeight = 24.sp
                        ),
                        color = if (isCurrent) colors.textPrimary else colors.textMuted.copy(alpha = 0.55f),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (showTranslation && !line.translation.isNullOrBlank()) {
                        Text(
                            text = line.translation!!,
                            style = Typography.bodySmall.copy(fontSize = 12.sp),
                            color = if (isCurrent) colors.textSecondary else colors.textMuted.copy(alpha = 0.4f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RelatedTracksBottomSheet(
    currentTrack: Track,
    relatedTracks: List<Track>,
    viewModel: MusicViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = KuroAppTheme.colors
    /* Radio responses can repeat a track id; duplicate LazyColumn keys crash. */
    val dedupedRelatedTracks = remember(relatedTracks) { relatedTracks.distinctBy { it.id } }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        contentColor = colors.textPrimary,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 10.dp, bottom = 6.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(colors.textMuted.copy(alpha = 0.4f))
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.78f)
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Related to ${currentTrack.title}",
                        style = Typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Similar songs & radio recommendations",
                        style = Typography.bodySmall,
                        color = colors.textMuted
                    )
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close",
                        tint = colors.textMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            HorizontalDivider(color = colors.border.copy(alpha = 0.5f))

            if (dedupedRelatedTracks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 56.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Loading related songs…",
                        style = Typography.bodyMedium,
                        color = colors.textMuted,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 8.dp)
                ) {
                    items(dedupedRelatedTracks, key = { it.id }) { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    viewModel.playTrack(item, dedupedRelatedTracks)
                                    onDismiss()
                                }
                                .padding(horizontal = 18.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            AsyncImage(
                                model = item.artworkUrl(ArtworkBucket.SMALL),
                                contentDescription = item.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(46.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(colors.card)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = Typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = item.artist,
                                    style = Typography.bodySmall,
                                    color = colors.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (item.durationSeconds > 0) {
                                Text(
                                    text = item.formattedDuration,
                                    style = Typography.labelSmall,
                                    color = colors.textMuted
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveLyricSnippet(
    lyricsData: LyricsData?,
    viewModel: MusicViewModel,
    onClick: () -> Unit,
    reduceMotion: Boolean = false
) {
    val colors = KuroAppTheme.colors
    val currentPositionMs by viewModel.playbackPosition.collectAsState()

    val activeLineText: String by remember(lyricsData) {
        derivedStateOf {
            if (lyricsData != null && lyricsData.lines.isNotEmpty()) {
                val idx = lyricsData.getCurrentLineIndex(currentPositionMs)
                if (idx in lyricsData.lines.indices) {
                    val line = lyricsData.lines[idx]
                    val trans = line.translation
                    if (!trans.isNullOrBlank()) trans else line.text
                } else ""
            } else ""
        }
    }

    if (activeLineText.isNotBlank()) {
        AnimatedContent(
            targetState = activeLineText,
            transitionSpec = {
                if (reduceMotion) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    (slideInVertically(animationSpec = tween(300, easing = FastOutSlowInEasing)) { height -> height / 2 } + fadeIn(tween(300)))
                        .togetherWith(
                            slideOutVertically(animationSpec = tween(300, easing = FastOutSlowInEasing)) { height -> -height / 2 } + fadeOut(tween(200))
                        )
                }
            },
            label = "live_lyric_snippet",
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .clickable(onClick = onClick)
        ) { snippet ->
            Text(
                text = snippet,
                style = Typography.titleMedium.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 20.sp
                ),
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
    } else {
        Spacer(modifier = Modifier.height(4.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScrubber(
    viewModel: MusicViewModel,
    track: Track,
    reduceMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    val currentPositionMs by viewModel.playbackPosition.collectAsState()
    val bufferedPositionMs by viewModel.bufferedPosition.collectAsState()
    val durationMs by viewModel.duration.collectAsState()

    val effectiveDuration = if (durationMs > 0) durationMs else (track.durationSeconds * 1000L).coerceAtLeast(1L)
    val progress = if (effectiveDuration > 0) {
        (currentPositionMs.toFloat() / effectiveDuration.toFloat()).coerceIn(0f, 1f)
    } else 0f
    val bufferedProgress = if (effectiveDuration > 0) {
        (bufferedPositionMs.toFloat() / effectiveDuration.toFloat()).coerceIn(0f, 1f)
    } else 0f

    var isDragging by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableFloatStateOf(0f) }

    val displayProgress = if (isDragging) dragProgress else progress
    val displayCurrentMs = if (isDragging) (dragProgress * effectiveDuration).toLong() else currentPositionMs

    val currentFormatted = formatMs(displayCurrentMs)
    val totalFormatted = formatMs(effectiveDuration)

    val colors = KuroAppTheme.colors

    val barHeightSpec: AnimationSpec<Dp> = if (reduceMotion) {
        snap()
    } else {
        spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        )
    }
    val barHeight by animateDpAsState(
        targetValue = if (isDragging) 11.dp else 6.5.dp,
        animationSpec = barHeightSpec,
        label = "ytm2026_scrubber_height"
    )

    /* Knob membesar saat drag: 0 = sembunyi (bar bersih), 1 = knob penuh.
       Nilai dibaca di graphicsLayer thumb (leaf), bukan di body scrubber. */
    val thumbGrowSpec: AnimationSpec<Float> =
        if (reduceMotion) snap() else ThemeKuroMotion.fastSpring()
    val thumbGrowState = animateFloatAsState(
        targetValue = if (isDragging) 1f else 0f,
        animationSpec = thumbGrowSpec,
        label = "scrubber_thumb_grow"
    )

    Column(modifier = modifier.fillMaxWidth()) {
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .height(barHeight)
                    .clip(RoundedCornerShape(6.dp))
                    .background(colors.border.copy(alpha = 0.42f))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(bufferedProgress.coerceIn(0f, 1f))
                        .height(barHeight)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.textSecondary.copy(alpha = 0.35f))
                )
                Box(
                    modifier = Modifier
                        .fillMaxWidth(displayProgress.coerceIn(0f, 1f))
                        .height(barHeight)
                        .clip(RoundedCornerShape(6.dp))
                        .background(colors.textPrimary)
                )
            }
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
                    thumbColor = Color.Transparent,
                    activeTrackColor = Color.Transparent,
                    inactiveTrackColor = Color.Transparent
                ),
                /* Custom thumb (slot material3 1.3.0): footprint layout tetap
                   20.dp seperti thumb bawaan, jadi inset track & mapping
                   nilai seek tidak berubah; yang membesar hanya lingkaran
                   di dalamnya via graphicsLayer (11 dp -> 22 dp + fade). */
                thumb = {
                    Box(
                        modifier = Modifier.size(20.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(16.dp)
                                .graphicsLayer {
                                    val grow = thumbGrowState.value
                                    val knobScale = 0.7f + (0.65f * grow)
                                    scaleX = knobScale
                                    scaleY = knobScale
                                    alpha = grow.coerceIn(0f, 1f)
                                }
                                .clip(CircleShape)
                                .background(colors.textPrimary)
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = currentFormatted, style = Typography.bodySmall, color = colors.textSecondary)
            Text(text = totalFormatted, style = Typography.bodySmall, color = colors.textSecondary)
        }
    }
}

@Composable
fun SleepTimerDialog(
    viewModel: MusicViewModel,
    onDismiss: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val activeMinutes by viewModel.sleepTimerMinutes.collectAsState()
    val endOfTrack by viewModel.sleepTimerEndOfTrack.collectAsState()
    val presets = listOf(15, 30, 45, 60)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Bedtime,
                    contentDescription = null,
                    tint = colors.textPrimary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = stringResource(R.string.sleep_timer_title),
                    style = Typography.titleLarge,
                    color = colors.textPrimary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                presets.forEach { mins ->
                    val isSelected = activeMinutes == mins && !endOfTrack
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) colors.accent else colors.card)
                            .border(1.dp, if (isSelected) colors.accent else colors.border, RoundedCornerShape(12.dp))
                            .clickable {
                                viewModel.setSleepTimer(mins, pauseAtEndOfTrack = false)
                                onDismiss()
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.sleep_timer_minutes, mins),
                            style = Typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = if (isSelected) colors.background else colors.textPrimary
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (endOfTrack) colors.accent else colors.card)
                        .border(1.dp, if (endOfTrack) colors.accent else colors.border, RoundedCornerShape(12.dp))
                        .clickable {
                            viewModel.setSleepTimer(null, pauseAtEndOfTrack = true)
                            onDismiss()
                        }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.sleep_timer_end_track),
                            style = Typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                            color = if (endOfTrack) colors.background else colors.textPrimary
                        )
                    }

                if (activeMinutes != null || endOfTrack) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.error, RoundedCornerShape(12.dp))
                            .clickable {
                                viewModel.cancelSleepTimer()
                                onDismiss()
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.sleep_timer_off),
                            style = Typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                            color = colors.error
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close), color = colors.textPrimary)
            }
        },
        containerColor = colors.background
    )
}

private fun formatMs(ms: Long): String {
    if (ms <= 0) return "00:00"
    val totalSeconds = ms / 1000
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format("%02d:%02d", minutes, seconds)
}

/**
 * Identitas artwork untuk crossfade ganti lagu: hanya field yang menentukan
 * gambar, supaya perubahan Track lain (mis. isFavorite, judul yang baru
 * ter-resolve) tidak memicu fade. Judul sengaja TIDAK ikut state ini;
 * contentDescription membaca track.title langsung di luar pemicu fade.
 */
private data class ArtworkCrossfadeState(
    val trackId: String,
    val artworkUrl: String
)

/**
 * Static artwork card. The artwork stays full size whether playing or
 * paused, and there is no swipe-to-skip pager: track changes happen only
 * via the next/previous buttons and the queue. Double-tap left/right
 * half still seeks +/-10s with a fading side indicator + soft haptic,
 * and the artwork is a sharedElement ("art-<id>") for the hero morph.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun ArtworkSection(
    track: Track,
    viewModel: MusicViewModel,
    sharedTransitionScope: SharedTransitionScope?,
    animatedVisibilityScope: AnimatedVisibilityScope?,
    kuroHaptics: com.ayashii.kuro.ui.motion.KuroHaptics,
    onSeekBy: (Long) -> Unit,
    topSwitchMode: Int,
    sanitizedLyricsData: LyricsData?,
    showTranslationInPreview: Boolean,
    onToggleTranslation: () -> Unit,
    onExpandFull: () -> Unit,
    onDoubleTapFavorite: (() -> Unit)? = null,
    reduceMotion: Boolean = false
) {
    val colors = KuroAppTheme.colors

    /* DOUBLE-TAP SEEK indicator state.*/
    var seekIndicatorSide by remember { mutableStateOf(0) } /* -1 back, +1 forward, 0 none*/
    LaunchedEffect(seekIndicatorSide) {
        if (seekIndicatorSide != 0) {
            delay(450L)
            seekIndicatorSide = 0
        }
    }

    val hapticFeedbackForBurst: () -> Unit = { kuroHaptics.longPress() }

    Box(
        modifier = Modifier
            .fillMaxWidth(0.92f)
            .aspectRatio(1f)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.card)
            .border(1.dp, colors.border.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .pointerInput(track.id, track.isFavorite) {
                detectTapGestures(
                    onDoubleTap = { tapOffset ->
                        val half = size.width / 2f
                        if (tapOffset.x < half) {
                            kuroHaptics.soft()
                            seekIndicatorSide = -1
                            onSeekBy(-10_000L)
                        } else {
                            kuroHaptics.soft()
                            seekIndicatorSide = 1
                            onSeekBy(10_000L)
                        }
                        if (onDoubleTapFavorite != null) {
                            hapticFeedbackForBurst()
                            onDoubleTapFavorite()
                        }
                    },
                    onTap = {
                        if (topSwitchMode == 1) onExpandFull()
                    }
                )
            },
        contentAlignment = Alignment.Center
    ) {
        if (topSwitchMode == 1 && sanitizedLyricsData != null && sanitizedLyricsData.lines.isNotEmpty()) {
            InlineArtworkLyricsPane(
                lyricsData = sanitizedLyricsData,
                viewModel = viewModel,
                showTranslation = showTranslationInPreview,
                onToggleTranslation = onToggleTranslation,
                onExpandFull = onExpandFull
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(
                        if (sharedTransitionScope != null &&
                            animatedVisibilityScope != null
                        ) {
                            with(sharedTransitionScope) {
                                Modifier.sharedElement(
                                    state = rememberSharedContentState(
                                        key = "art-${track.id}"
                                    ),
                                    animatedVisibilityScope = animatedVisibilityScope
                                )
                            }
                        } else {
                            Modifier
                        }
                    )
                    .clip(RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center
            ) {
                /* Ganti lagu: SATU mekanisme fade saja, yaitu Crossfade
                   Compose 280 ms di dalam Box sharedElement yang sama,
                   jadi hero morph Mini<->Full tidak berubah dan ukuran
                   artwork tetap statis penuh (tanpa shrink-on-pause,
                   tanpa swipe ganti lagu). Coil crossfade dimatikan:
                   sebelumnya fade Compose 280 ms ditumpuk fade Coil
                   200 ms, dan artwork yang belum ter-cache membuat
                   cabang baru berupa kotak kosong selagi cabang lama
                   memudar (dip). Sekarang target Crossfade TIDAK diganti
                   sampai gambar baru selesai dimuat (preload tak terlihat
                   di bawah, ukuran sama persis supaya memory-cache Coil
                   hit saat cabang baru ter-compose): artwork lama tetap
                   tampil penuh selama loading, lalu satu crossfade ke
                   gambar yang sudah siap. State hanya membawa id+url:
                   toggle favorite/judul berubah tidak memicu fade.
                   Reduce motion: snap, tukar langsung begitu siap. */
                val pendingArtwork = ArtworkCrossfadeState(
                    trackId = track.id,
                    artworkUrl = track.artworkUrl(ArtworkBucket.LARGE)
                )
                var displayedArtwork by remember {
                    mutableStateOf(pendingArtwork)
                }
                val latestPendingArtwork by rememberUpdatedState(pendingArtwork)
                Crossfade(
                    targetState = displayedArtwork,
                    animationSpec = if (reduceMotion) {
                        snap<Float>()
                    } else {
                        ThemeKuroMotion.artworkCrossfade()
                    },
                    modifier = Modifier.fillMaxSize()
                ) { artworkState ->
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(artworkState.artworkUrl)
                            .crossfade(false)
                            .build(),
                        contentDescription = track.title,
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }
                if (pendingArtwork != displayedArtwork) {
                    /* Preload gambar berikutnya tanpa terlihat (alpha 0,
                       ukuran sama dengan slot artwork). onSuccess/onError
                       baru memindahkan target Crossfade; guard
                       latestPendingArtwork membuang hasil preload lagu
                       yang sudah dilewati skip cepat. onError tetap
                       berpindah supaya artwork rusak tidak menahan
                       gambar lagu sebelumnya selamanya. */
                    AsyncImage(
                        model = ImageRequest.Builder(LocalContext.current)
                            .data(pendingArtwork.artworkUrl)
                            .crossfade(false)
                            .build(),
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = 0f },
                        contentScale = ContentScale.Crop,
                        onSuccess = {
                            if (latestPendingArtwork == pendingArtwork) {
                                displayedArtwork = pendingArtwork
                            }
                        },
                        onError = {
                            if (latestPendingArtwork == pendingArtwork) {
                                displayedArtwork = pendingArtwork
                            }
                        }
                    )
                }
            }
        }

        /* DOUBLE-TAP SEEK side indicator (fades out automatically).*/
        androidx.compose.animation.AnimatedVisibility(
            visible = seekIndicatorSide != 0,
            enter = if (reduceMotion) {
                EnterTransition.None
            } else {
                fadeIn(tween(150)) +
                    scaleIn(initialScale = 0.7f, animationSpec = spatialSpring())
            },
            exit = if (reduceMotion) {
                ExitTransition.None
            } else {
                fadeOut(tween(300)) +
                    scaleOut(targetScale = 1.15f, animationSpec = tween(300))
            }
        ) {
            Box(
                modifier = Modifier
                    .size(84.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(
                        if (seekIndicatorSide < 0) R.drawable.ic_kuro_rewind else R.drawable.ic_kuro_fast_forward
                    ),
                    contentDescription = null,
                    tint = PureWhite,
                    modifier = Modifier.size(40.dp)
                )
            }
        }
    }
}
