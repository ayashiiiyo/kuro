package com.ayashii.kuro.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.motion.KuroFlowEngine
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroElasticPress
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.kuroPressScale
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroIcons
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.artworkUrl
import kotlin.math.abs

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun MiniPlayer(
    track: Track,
    isPlaying: Boolean,
    isLoading: Boolean = false,
    /* Rasio progress sebagai State: hanya dibaca di drawBehind bar di
       bawah, tick posisi tidak me-recompose MiniPlayer (batch C). */
    progressState: State<Float>,
    onPlayPauseClick: () -> Unit,
    onSkipNextClick: () -> Unit,
    onSkipPreviousClick: (() -> Unit)? = null,
    onFavoriteClick: (() -> Unit)? = null,
    onAudioOutputClick: (() -> Unit)? = null,
    onSwipeDown: (() -> Unit)? = null,
    onClick: () -> Unit,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    modifier: Modifier = Modifier
) {
    val colors = KuroAppTheme.colors
    val haptic = LocalHapticFeedback.current
    /* Latest isPlaying for gesture lambdas: pointerInput is keyed only on track.id (#19),*/
    /* so the gesture must read the current play state without restarting on play/pause.*/
    val latestIsPlaying by rememberUpdatedState(isPlaying)
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    var lockedAxis by remember { mutableIntStateOf(0) }
    val interactionSource = remember { MutableInteractionSource() }
    val playPauseInteractionSource = remember { MutableInteractionSource() }
    /* Reduce motion: crossfade/slide ganti lagu & scale play/pause dimatikan. */
    val reduceMotion = rememberReduceMotion()

    /* Offset mengikuti jari selagi drag; reduce motion memakai snap
       supaya settle setelah lepas tidak membal (elastic spring mati),
       sementara gerakan selama drag tetap 1:1 dengan jari. */
    val dragOffsetSpec: AnimationSpec<Float> =
        if (reduceMotion) snap() else KuroFlowEngine.elasticSpring()
    val animatedOffsetX by animateFloatAsState(
        targetValue = dragOffsetX,
        animationSpec = dragOffsetSpec,
        label = "mini_swipe_offset_x"
    )

    val animatedOffsetY by animateFloatAsState(
        targetValue = dragOffsetY,
        animationSpec = dragOffsetSpec,
        label = "mini_swipe_offset_y"
    )

    val liftProgress = ((-animatedOffsetY) / 140f).coerceIn(0f, 1f)
    val compact = LocalConfiguration.current.screenWidthDp < 346 || LocalDensity.current.fontScale > 1.15f
    val shape = RoundedCornerShape((20f + liftProgress * 6f).dp)
    val surface = if (colors.isDark) Color(0xFF202020) else Color(0xFFF4F4F4)

    /* HERO MORPH: sharedBounds on the whole mini surface. Shared-element modifiers*/
    /* must come BEFORE size/clip/background so the bounds morph, then the visual*/
    /* shape is applied on top (spec: "ukuran/clip SETELAH sharedElement").*/
    val morphedModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            modifier
                .sharedBounds(
                    sharedContentState = rememberSharedContentState(key = "player-surface"),
                    animatedVisibilityScope = animatedVisibilityScope,
                    enter = androidx.compose.animation.fadeIn(KuroMotion.defaultEffects()),
                    exit = androidx.compose.animation.fadeOut(KuroMotion.fastEffects())
                )
        }
    } else {
        modifier
    }

    Column(
        modifier = morphedModifier
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .fillMaxWidth()
            .kuroElasticPress(
                interactionSource,
                pressedScale = if (reduceMotion) 1f else 0.985f
            )
            .graphicsLayer {
                /* Fluid ColorOS 17-style upward lift & rubber-band expansion when swiping up*/
                translationY = (animatedOffsetY * 0.62f).coerceIn(-96f, 34f)
                val liftScale = 1f + (liftProgress * 0.025f)
                scaleX = liftScale
                scaleY = liftScale
                alpha = (1f - (liftProgress * 0.12f)).coerceIn(0.88f, 1f)
            }
            .clip(shape)
            .background(surface)
            .border(1.dp, colors.textPrimary.copy(0.1f), shape)
            .clickable(interactionSource = interactionSource, indication = null) { onClick() }
            .pointerInput(track.id) {
                detectDragGestures(
                    onDragStart = {
                        dragOffsetX = 0f
                        dragOffsetY = 0f
                        lockedAxis = 0
                    },
                    onDragEnd = {
                        if (lockedAxis == 2) {
                            if (dragOffsetY < -44f) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                                lockedAxis = 0
                                onClick()
                            } else if (dragOffsetY > 48f) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                                lockedAxis = 0
                                if (onSwipeDown != null) {
                                    onSwipeDown()
                                } else if (latestIsPlaying) {
                                    onPlayPauseClick()
                                }
                            } else {
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                                lockedAxis = 0
                            }
                        } else {
                            if (dragOffsetX < -95f) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                                lockedAxis = 0
                                onSkipNextClick()
                            } else if (dragOffsetX > 95f && onSkipPreviousClick != null) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                                lockedAxis = 0
                                onSkipPreviousClick()
                            } else {
                                dragOffsetX = 0f
                                dragOffsetY = 0f
                                lockedAxis = 0
                            }
                        }
                    },
                    onDragCancel = {
                        dragOffsetX = 0f
                        dragOffsetY = 0f
                        lockedAxis = 0
                    },
                    onDrag = { change, dragAmount ->
                        if (lockedAxis == 0) {
                            val nextX = dragOffsetX + dragAmount.x
                            val nextY = dragOffsetY + dragAmount.y
                            if (abs(nextX) > 10f || abs(nextY) > 10f) {
                                lockedAxis = if (abs(nextY) > abs(nextX) * 1.15f) 2 else 1
                            }
                        }
                        if (lockedAxis == 2) {
                            dragOffsetY = (dragOffsetY + dragAmount.y).coerceIn(-160f, 120f)
                            change.consume()
                        } else {
                            dragOffsetX = (dragOffsetX + dragAmount.x).coerceIn(-180f, 180f)
                            change.consume()
                        }
                    }
                )
            }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 62.dp)
                .padding(start = 9.dp, end = 4.dp, top = 3.dp)
                .graphicsLayer {
                    translationX = animatedOffsetX * 0.42f
                },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(44.dp),
                contentAlignment = Alignment.Center
            ) {
                AnimatedContent(
                    targetState = track,
                    contentKey = { it.id },
                    transitionSpec = {
                        /* Crossfade ringan di slot 48dp tetap: tanpa layout shift.
                           Reduce motion: langsung ganti. */
                        if (reduceMotion) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            (fadeIn(tween(220, easing = KuroFlowEngine.EmphasizedDecelerate)) +
                                slideInHorizontally(animationSpec = KuroFlowEngine.fluidSpring()) { it / 6 })
                                .togetherWith(
                                    fadeOut(tween(150, easing = KuroFlowEngine.EmphasizedAccelerate)) +
                                        slideOutHorizontally(animationSpec = tween(150)) { -it / 6 }
                                )
                        }
                    },
                    label = "mini_artwork"
                ) { animatedTrack ->
                    val artworkModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                        with(sharedTransitionScope) {
                            Modifier.sharedElement(
                                state = rememberSharedContentState(key = "art-${animatedTrack.id}"),
                                animatedVisibilityScope = animatedVisibilityScope
                            )
                        }
                    } else {
                        Modifier
                    }
                    /* Slot 48dp selalu bucket SMALL (audit efisiensi #17):
                       sebelumnya konteks morph meminta varian 768 supaya
                       sama dengan FullPlayer, jadi setiap ganti lagu
                       mengunduh/mendecode artwork besar untuk thumbnail
                       kecil. Konsekuensinya expand pertama ke FullPlayer
                       mengambil varian LARGE (crossfade 200ms di sana
                       menutupi transisinya); sesudah itu ter-cache. */
                    val artworkRequest = animatedTrack.artworkUrl(ArtworkBucket.SMALL)
                    AsyncImage(
                        model = artworkRequest,
                        contentDescription = animatedTrack.title,
                        modifier = artworkModifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.card),
                        contentScale = ContentScale.Crop
                    )
                }
            }

            Spacer(modifier = Modifier.width(KuroSpacing.md))

            Column(
                modifier = Modifier.weight(1f)
            ) {
                AnimatedContent(
                    targetState = track,
                    contentKey = { it.id },
                    transitionSpec = {
                        if (reduceMotion) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            (fadeIn(tween(220, easing = KuroFlowEngine.EmphasizedDecelerate)) +
                                slideInHorizontally(animationSpec = KuroFlowEngine.fluidSpring()) { it / 8 })
                                .togetherWith(
                                    fadeOut(tween(150, easing = KuroFlowEngine.EmphasizedAccelerate))
                                )
                        }
                    },
                    label = "mini_metadata"
                ) { animatedTrack ->
                    Column(
                        modifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                            with(sharedTransitionScope) {
                                Modifier.sharedElement(
                                    state = rememberSharedContentState(
                                        key = "meta-${animatedTrack.id}"
                                    ),
                                    animatedVisibilityScope = animatedVisibilityScope
                                )
                            }
                        } else {
                            Modifier
                        }
                    ) {
                        Text(
                            text = animatedTrack.title,
                            style = Typography.titleSmall.copy(fontSize = 14.sp),
                            fontWeight = FontWeight.SemiBold,
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = animatedTrack.artist,
                            style = Typography.bodySmall.copy(fontSize = 12.sp),
                            fontWeight = FontWeight.Normal,
                            color = colors.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            IconButton(
                onClick = {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (onAudioOutputClick != null) {
                        onAudioOutputClick()
                    } else if (onFavoriteClick != null) {
                        onFavoriteClick()
                    }
                },
                modifier = Modifier.size(KuroSpacing.huge)
            ) {
                Icon(
                    imageVector = if (onAudioOutputClick != null) KuroIcons.Devices else KuroIcons.Heart,
                    contentDescription = stringResource(if (onAudioOutputClick != null) R.string.home_output else R.string.home_add_favorite),
                    tint = colors.textSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            if (isLoading) {
                Box(
                    modifier = Modifier.size(KuroSpacing.huge),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = colors.textPrimary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(20.dp)
                    )
                }
            } else {
                /* PLAY/PAUSE BREATHING: artwork & surface contract slightly when*/
                /* paused (1.0 -> 0.92 handled on artwork below); the icon itself*/
                /* morphs play <-> pause inside the same button.*/
                IconButton(
                    onClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onPlayPauseClick()
                    },
                    interactionSource = playPauseInteractionSource,
                    modifier = Modifier
                        .size(KuroSpacing.huge)
                        /* Membal kecil saat ditekan (0.92, fastSpring); state
                           dibaca di graphicsLayer leaf. */
                        .kuroPressScale(
                            interactionSource = playPauseInteractionSource,
                            pressedScale = 0.92f,
                            reduceMotion = reduceMotion
                        )
                ) {
                    AnimatedContent(
                        targetState = isPlaying,
                        transitionSpec = {
                            if (reduceMotion) {
                                EnterTransition.None togetherWith ExitTransition.None
                            } else {
                                (scaleIn(
                                    initialScale = 0.6f,
                                    animationSpec = KuroMotion.fastSpring()
                                ) + fadeIn(KuroMotion.fastEffects()))
                                    .togetherWith(
                                        scaleOut(
                                            targetScale = 0.6f,
                                            animationSpec = tween(150)
                                        ) + fadeOut(KuroMotion.fastEffects())
                                    )
                            }
                        },
                        label = "mini_playpause_morph"
                    ) { playing ->
                        Icon(
                            imageVector = if (playing) KuroIcons.Pause else KuroIcons.Play,
                            contentDescription = stringResource(if (playing) R.string.widget_pause else R.string.search_action_play),
                            tint = colors.background,
                            modifier = Modifier.size(38.dp).background(colors.textPrimary, CircleShape).padding(10.dp)
                        )
                    }
                }
            }
            // Swiping the player still skips tracks when text needs this space.
            if (!compact) {
                IconButton(onClick = onSkipNextClick) {
                    Icon(KuroIcons.Next, stringResource(R.string.widget_next_desc),
                        Modifier.size(21.dp), tint = colors.textPrimary)
                }
            }
        }

        val trackLineColor = colors.textPrimary.copy(alpha = 0.14f)
        val activeLineColor = colors.accent
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = 6.dp)
                .height(2.dp)
                .clip(CircleShape)
                .drawBehind {
                    val p = progressState.value.coerceIn(0f, 1f)
                    drawRect(color = trackLineColor, size = size)
                    if (p > 0f) {
                        drawRect(
                            color = activeLineColor,
                            topLeft = Offset.Zero,
                            size = Size(width = size.width * p, height = size.height)
                        )
                    }
                }
        )
    }
}
