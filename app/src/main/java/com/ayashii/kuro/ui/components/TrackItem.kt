package com.ayashii.kuro.ui.components

import android.provider.Settings
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.motion.KuroFlowEngine
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.rememberKuroHaptics
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.UbuntuMonoFontFamily
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin

/** Aksi swipe pada [TrackItem]: kanan = play next, kiri = add to queue. */
private enum class TrackSwipeSide { PLAY_NEXT, ADD_QUEUE }

/**
 * Setelan sistem "remove animations" aktif (ANIMATOR_DURATION_SCALE atau
 * TRANSITION_ANIMATION_SCALE == 0). Dibaca sekali per composable; dipakai untuk
 * mematikan stagger/press-bounce dan memakai fade pendek sebagai gantinya.
 *
 * List screens HOIST this read once per screen (not per row) and pass it down to
 * [TrackItem] via the `reducedMotion` parameter, so a 200-row list performs two
 * Settings.Global lookups per composition instead of 400.
 */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    return remember {
        try {
            val resolver = context.contentResolver
            val animatorScale = Settings.Global.getFloat(
                resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
            )
            val transitionScale = Settings.Global.getFloat(
                resolver, Settings.Global.TRANSITION_ANIMATION_SCALE, 1f
            )
            animatorScale == 0f || transitionScale == 0f
        } catch (_: Throwable) {
            false
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TrackItem(
    track: Track,
    isPlaying: Boolean,
    /* Favorit diteruskan terpisah supaya pemanggil tidak perlu
       track.copy(isFavorite = ...) per item lazy: Track yang sama
       (stabil/@Immutable) membuat baris bisa di-skip saat recompose
       (audit efisiensi #18). */
    isFavorite: Boolean = track.isFavorite,
    /* Equalizer hanya beranimasi saat lagu benar-benar berbunyi dan
       baris terlihat; saat pause barnya statis. isPlaying di sini
       berarti "lagu saat ini", bukan keadaan putar. */
    animateEqualizer: Boolean = true,
    isLoading: Boolean = false,
    onClick: () -> Unit,
    onFavoriteClick: () -> Unit,
    onMoreClick: (() -> Unit)? = null,
    onPlayNext: (() -> Unit)? = null,
    onAddQueue: (() -> Unit)? = null,
    onSwipeAddToQueue: (() -> Unit)? = null,
    reducedMotion: Boolean = false,
    modifier: Modifier = Modifier
) {
    val colors = KuroAppTheme.colors
    val haptic = LocalHapticFeedback.current
    val kuroHaptics = rememberKuroHaptics()
    val context = LocalContext.current

    val rowInteractionSource = remember { MutableInteractionSource() }
    val isPressed by rowInteractionSource.collectIsPressedAsState()
    /* Press-scale 0.97; reduced motion: skala tetap 1 dan spec snap. */
    val pressScaleSpec: AnimationSpec<Float> =
        if (reducedMotion) snap() else KuroMotion.fastSpring()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed && !reducedMotion) 0.97f else 1f,
        animationSpec = pressScaleSpec,
        label = "track_press_scale"
    )

    val queueCallback = onAddQueue ?: onSwipeAddToQueue
    val swipeEnabled = onPlayNext != null || queueCallback != null

    val scope = rememberCoroutineScope()
    val swipeAnim = remember(track.id) { Animatable(0f) }
    var rawDragX by remember(track.id) { mutableFloatStateOf(0f) }
    var isDragging by remember(track.id) { mutableStateOf(false) }
    var armedSide by remember(track.id) { mutableStateOf<TrackSwipeSide?>(null) }
    var rowWidthPx by remember { mutableIntStateOf(0) }

    val density = LocalDensity.current
    val minThresholdPx = with(density) { 48.dp.toPx() }
    val maxThresholdPx = with(density) { 96.dp.toPx() }
    val thresholdPx = min(rowWidthPx * 0.30f, maxThresholdPx).coerceAtLeast(minThresholdPx)

    val displayX = if (isDragging) rawDragX else swipeAnim.value

    val imageModel = remember(track.id, track.thumbnailUrl) {
        ImageRequest.Builder(context)
            /* Finding 42: validated artwork URL + explicit decode bound
               for this small slot. */
            .data(ArtworkUrls.sanitizedArtworkUrl(track.artworkUrl(ArtworkBucket.SMALL)))
            .size(160, 160)
            .crossfade(false)
            .build()
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .onSizeChanged { rowWidthPx = it.width }
    ) {
        /* Preview aksi mengikuti jari di sisi arah swipe (kanan = play next di kiri*/
        /* baris, kiri = add to queue di kanan baris). Ikon membesar & solid saat*/
        /* "armed" melewati ambang.*/
        if (swipeEnabled && abs(displayX) > 8f) {
            val progress = (abs(displayX) / thresholdPx).coerceIn(0f, 1f)
            val isRightSwipe = displayX > 0f
            val sideAvailable = if (isRightSwipe) onPlayNext != null else queueCallback != null
            if (sideAvailable) {
                val isArmed = armedSide != null &&
                    ((armedSide == TrackSwipeSide.PLAY_NEXT) == isRightSwipe)
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(
                            colors.accent.copy(
                                alpha = (if (isArmed) 0.24f else 0.14f) * progress
                            )
                        )
                        .padding(horizontal = 16.dp),
                    contentAlignment = if (isRightSwipe) Alignment.CenterStart else Alignment.CenterEnd
                ) {
                    Icon(
                        imageVector = if (isRightSwipe) Icons.Default.SkipNext else Icons.Default.PlaylistAdd,
                        contentDescription = if (isRightSwipe) "Play Next" else "Add to Queue",
                        tint = colors.accent,
                        modifier = Modifier
                            .size(22.dp)
                            .graphicsLayer {
                                val s = if (isArmed) 1.14f else 0.7f + (progress * 0.4f)
                                scaleX = s
                                scaleY = s
                                alpha = if (isArmed) 1f else progress
                            }
                    )
                }
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    scaleX = pressScale
                    scaleY = pressScale
                    translationX = displayX * 0.55f
                }
                .clip(RoundedCornerShape(12.dp))
                .background(if (isPlaying) colors.card else Color.Transparent)
                .then(
                    if (swipeEnabled) {
                        Modifier.pointerInput(track.id) {
                            /* Ambang dihitung ulang per gesture: ~30% lebar baris,*/
                            /* dibatasi 48-96dp.*/
                            var gestureThreshold = minThresholdPx
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    gestureThreshold = min(size.width * 0.30f, maxThresholdPx)
                                        .coerceAtLeast(minThresholdPx)
                                    armedSide = null
                                    rawDragX = 0f
                                    isDragging = true
                                    scope.launch { swipeAnim.stop() }
                                },
                                onDragEnd = {
                                    val committed = armedSide
                                    armedSide = null
                                    val startX = rawDragX
                                    rawDragX = 0f
                                    if (committed != null) {
                                        kuroHaptics.soft()
                                        when (committed) {
                                            TrackSwipeSide.PLAY_NEXT -> onPlayNext?.invoke()
                                            TrackSwipeSide.ADD_QUEUE -> queueCallback?.invoke()
                                        }
                                    }
                                    scope.launch {
                                        /* Snap dulu ke posisi terakhir sebelum lepaskan*/
                                        /* flag drag agar row tidak melompat satu frame.*/
                                        swipeAnim.snapTo(startX)
                                        isDragging = false
                                        if (reducedMotion) {
                                            swipeAnim.snapTo(0f)
                                        } else {
                                            swipeAnim.animateTo(0f, KuroMotion.snapSpring())
                                        }
                                    }
                                },
                                onDragCancel = {
                                    armedSide = null
                                    val startX = rawDragX
                                    rawDragX = 0f
                                    scope.launch {
                                        swipeAnim.snapTo(startX)
                                        isDragging = false
                                        if (reducedMotion) {
                                            swipeAnim.snapTo(0f)
                                        } else {
                                            swipeAnim.animateTo(0f, KuroMotion.snapSpring())
                                        }
                                    }
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    val allowRight = onPlayNext != null
                                    val allowLeft = queueCallback != null
                                    var next = rawDragX + dragAmount
                                    /* Arah tanpa callback tidak di-drag (dibiarkan ke*/
                                    /* pager); gerakan hanya dikonsumsi saat benar-benar*/
                                    /* diterapkan sehingga scroll vertikal & pager*/
                                    /* horizontal tetap hidup.*/
                                    var applied = false
                                    if (next > 0f && allowRight) {
                                        next = next.coerceAtMost(160f)
                                        applied = true
                                    } else if (next < 0f && allowLeft) {
                                        next = next.coerceAtLeast(-160f)
                                        applied = true
                                    } else {
                                        next = 0f
                                    }
                                    rawDragX = next

                                    val distance = abs(next)
                                    val side = if (next > 0f) {
                                        TrackSwipeSide.PLAY_NEXT
                                    } else {
                                        TrackSwipeSide.ADD_QUEUE
                                    }
                                    val crossed = distance >= gestureThreshold && when (side) {
                                        TrackSwipeSide.PLAY_NEXT -> allowRight
                                        TrackSwipeSide.ADD_QUEUE -> allowLeft
                                    }
                                    val current = armedSide
                                    when {
                                        crossed && current != side -> {
                                            armedSide = side
                                            kuroHaptics.threshold()
                                        }
                                        !crossed && current != null -> {
                                            armedSide = null
                                            kuroHaptics.tick()
                                        }
                                    }
                                    if (applied) change.consume()
                                }
                            )
                        }
                    } else {
                        Modifier
                    }
                )
                .combinedClickable(
                    interactionSource = rowInteractionSource,
                    indication = androidx.compose.material3.ripple(bounded = true),
                    onClick = { onClick() },
                    onLongClick = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        if (onMoreClick != null) {
                            onMoreClick()
                        } else if (queueCallback != null) {
                            queueCallback()
                        } else {
                            onFavoriteClick()
                        }
                    }
                )
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(48.dp),
                contentAlignment = Alignment.Center
            ) {
                AsyncImage(
                    model = imageModel,
                    contentDescription = track.title,
                    modifier = Modifier
                        .size(50.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(colors.card),
                    contentScale = ContentScale.Crop
                )

                if (isLoading) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            color = colors.accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                } else if (isPlaying) {
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(Color.Black.copy(alpha = 0.5f), RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        EqualizerAnimation(
                            active = animateEqualizer,
                            reducedMotion = reducedMotion
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    text = track.title,
                    style = Typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    text = track.artist,
                    style = Typography.bodySmall,
                    fontWeight = FontWeight.Normal,
                    color = colors.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            /* Durasi monospace sungguhan agar angka tidak goyang saat berubah. */
            Text(
                text = track.formattedDuration,
                style = Typography.labelSmall.copy(fontFamily = UbuntuMonoFontFamily),
                color = colors.textSecondary,
                modifier = Modifier.padding(end = 4.dp)
            )

            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = androidx.compose.material3.ripple(bounded = false, radius = 20.dp),
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onFavoriteClick()
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                val favTintSpec: AnimationSpec<Color> =
                    if (reducedMotion) snap() else tween(durationMillis = 150)
                val favTint by animateColorAsState(
                    targetValue = if (isFavorite) colors.favorite else colors.textMuted,
                    animationSpec = favTintSpec,
                    label = "track_fav_tint"
                )
                AnimatedContent(
                    targetState = isFavorite,
                    transitionSpec = {
                        if (reducedMotion) {
                            EnterTransition.None togetherWith ExitTransition.None
                        } else {
                            (scaleIn(initialScale = 0.6f, animationSpec = KuroFlowEngine.elasticSpring()) + fadeIn(tween(150)))
                                .togetherWith(scaleOut(targetScale = 0.6f, animationSpec = tween(150)) + fadeOut(tween(150)))
                        }
                    },
                    label = "track_fav_icon"
                ) { isFav ->
                    Icon(
                        imageVector = if (isFav) Icons.Default.Favorite else Icons.Outlined.FavoriteBorder,
                        contentDescription = "Favorite",
                        tint = favTint,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            if (onMoreClick != null) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = androidx.compose.material3.ripple(bounded = false, radius = 18.dp),
                            onClick = onMoreClick
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.MoreVert,
                        contentDescription = "More Options",
                        tint = colors.textMuted,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        /* Signature: hairline putih tipis penanda yang sedang berbunyi. */
        if (isPlaying) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp)
                    .width(48.dp)
                    .height(2.dp)
                    .background(colors.accent)
            )
        }
    }
}

@Composable
fun EqualizerAnimation(active: Boolean = true, reducedMotion: Boolean = false) {
    val colors = KuroAppTheme.colors

    /* Infinite transitions stop automatically when this composable leaves composition
       (it is only composed while the row is the current track), so no manual
       Activity-lifecycle observer or while(true) coroutine is needed. Saat
       pause/tertutup (active=false) transisinya tidak dibuat sama sekali
       dan bar digambar statis; phase dibaca di fase layer, jadi animasi
       tidak me-recompose baris per frame (audit efisiensi #18). */
    /* Reduced motion: bar statis (phase tetap di bawah), transisi tak
       hingga tidak dibuat sama sekali. */
    val phaseState = if (active && !reducedMotion) {
        rememberInfiniteTransition(label = "equalizer_phase").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900),
                repeatMode = RepeatMode.Restart
            ),
            label = "equalizer_phase_value"
        )
    } else {
        null
    }

    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier.height(18.dp)
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(18.dp)
                .graphicsLayer {
                    val phase = phaseState?.value ?: 0.35f
                    scaleY = 0.2f + phase * 0.7f
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
                .background(colors.accent, RoundedCornerShape(1.dp))
        )
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(18.dp)
                .graphicsLayer {
                    val phase = phaseState?.value ?: 0.35f
                    scaleY = 0.9f - phase * 0.6f
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
                .background(colors.accent, RoundedCornerShape(1.dp))
        )
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(18.dp)
                .graphicsLayer {
                    val phase = phaseState?.value ?: 0.35f
                    scaleY = 0.4f + abs(sin(phase * PI)).toFloat() * 0.6f
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
                .background(colors.accent, RoundedCornerShape(1.dp))
        )
    }
}
