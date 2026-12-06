package com.ayashii.kuro.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Mood
import androidx.compose.material.icons.outlined.NewReleases
import androidx.compose.material.icons.outlined.TrendingUp
import com.ayashii.kuro.data.model.PlaylistBrowseDetails
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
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
import com.ayashii.kuro.data.auth.UserAccount
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.HomeSectionType
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.components.AddToPlaylistDialog
import com.ayashii.kuro.ui.components.LoginWebViewDialog
import com.ayashii.kuro.ui.components.PlaylistDetailSheet
import com.ayashii.kuro.ui.components.ProfileMenuSheet
import com.ayashii.kuro.ui.components.QueueBottomSheet
import com.ayashii.kuro.ui.components.SettingsDialog
import com.ayashii.kuro.ui.components.TrackItem
import com.ayashii.kuro.ui.components.TrackOptionsBottomSheet
import com.ayashii.kuro.ui.components.rememberReducedMotion
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroElasticPress
import com.ayashii.kuro.ui.motion.KuroMotion as MotionTokens
import com.ayashii.kuro.ui.theme.KuroMotion
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel

private fun resolveEffectiveLayout(section: HomeSection): HomeSectionType = section.layoutType

internal const val MAX_HOME_SHELVES = 6

internal sealed interface HomeUiState {
    object Loading : HomeUiState
    data class Sections(val sections: List<HomeSection>) : HomeUiState
    data class Tracks(val tracks: List<Track>) : HomeUiState
    object Empty : HomeUiState
}

/**
 * Entrance stagger untuk shelf Home: fade + slide 10dp, delay 24ms per urutan
 * shelf. HANYA dijalankan sekali per sesi proses (flag rememberSaveable
 * "animatedOnce"); setelah itu konten tampil langsung tanpa stagger sehingga
 * reorder/kembali navigasi tidak menganimasi ulang. Reduced motion: fade pendek
 * saja, tanpa slide.
 */
@Composable
private fun ShelfStaggerEntrance(
    order: Int,
    content: @Composable () -> Unit
) {
    val reducedMotion = rememberReducedMotion()
    var animatedOnce by rememberSaveable { mutableStateOf(false) }
    val playEntrance = !animatedOnce && !reducedMotion

    val progress = remember { Animatable(if (playEntrance) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (playEntrance) {
            progress.animateTo(
                1f,
                tween(
                    durationMillis = 280,
                    delayMillis = (order * 24).coerceAtMost(240),
                    easing = KuroMotion.EmphasizedDecelerate
                )
            )
            animatedOnce = true
        } else if (progress.value < 1f) {
            progress.snapTo(1f)
        }
    }

    Box(
        modifier = Modifier.graphicsLayer {
            val p = progress.value
            alpha = if (playEntrance || progress.value < 1f) p else 1f
            translationX = if (playEntrance) (1f - p) * 10.dp.toPx() else 0f
        }
    ) {
        content()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeShelvesColumn(
    sections: List<HomeSection>,
    listState: androidx.compose.foundation.lazy.LazyListState,
    currentTrackId: String?,
    shelfNestedScroll: NestedScrollConnection,
    onItemTap: (Track, List<Track>) -> Unit,
    onPlayImmediately: (Track, List<Track>) -> Unit,
    onMoreClick: (Track) -> Unit,
    onPlayNext: (Track) -> Unit = {},
    onAddQueue: (Track) -> Unit = {},
    onSelectExplore: (String) -> Unit
) {
    val haptic = LocalHapticFeedback.current
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp)
    ) {
        sections.forEachIndexed { idx, section ->
            if (idx >= MAX_HOME_SHELVES) return@forEachIndexed
            if (section.tracks.isEmpty()) return@forEachIndexed
            val layoutType = resolveEffectiveLayout(section)

            item(key = "sec_header_${idx}_${section.title}") {
                val playableSongs = section.tracks.filter { !it.isCollection && !it.isArtistProfile }
                if (layoutType == HomeSectionType.SIMILAR_TO) {
                    SimilarToSectionHeader(
                        title = section.title,
                        avatarUrl = section.headerAvatarUrl ?: section.tracks.firstOrNull()?.thumbnailUrlForDisplay(160),
                        onClick = {
                            section.tracks.firstOrNull()?.let { first ->
                                onItemTap(first, section.tracks)
                            }
                        }
                    )
                } else if (layoutType == HomeSectionType.SPEED_DIAL) {
                    SpeedDialSectionHeader(
                        title = section.title,
                        avatarUrl = section.headerAvatarUrl ?: section.tracks.firstOrNull()?.thumbnailUrlForDisplay(160),
                        onClick = {
                            if (playableSongs.isNotEmpty()) {
                                onPlayImmediately(playableSongs.first(), playableSongs)
                            } else {
                                section.tracks.firstOrNull()?.let { first ->
                                    onItemTap(first, section.tracks)
                                }
                            }
                        }
                    )
                } else {
                    val isSongShelf = layoutType == HomeSectionType.COMPACT_COLUMNS || playableSongs.size == section.tracks.size
                    val actionLabel = if (isSongShelf && playableSongs.isNotEmpty()) {
                        stringResource(R.string.home_play_all)
                    } else if (section.tracks.isNotEmpty()) {
                        "More"
                    } else null
                    HomeSectionHeader(
                        title = section.title,
                        actionText = actionLabel,
                        onActionClick = {
                            if (isSongShelf && playableSongs.isNotEmpty()) {
                                onPlayImmediately(playableSongs.first(), playableSongs)
                            } else {
                                section.tracks.firstOrNull()?.let { first ->
                                    onItemTap(first, section.tracks)
                                }
                            }
                        }
                    )
                }
            }

            when (layoutType) {
                HomeSectionType.COMPACT_COLUMNS -> {
                    item(key = "sec_compact_${idx}_${section.title}") {
                        val cols = remember(section.tracks) { section.tracks.chunked(4) }
                        val rowState = rememberLazyListState()
                        val snapFling = rememberSnapFlingBehavior(lazyListState = rowState)
                        ShelfStaggerEntrance(order = idx) {
                            LazyRow(
                                state = rowState,
                                flingBehavior = snapFling,
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .nestedScroll(shelfNestedScroll)
                            ) {
                                items(cols.size, key = { c -> "col_${idx}_$c" }) { colIdx ->
                                    val colTracks = cols[colIdx]
                                    Column(
                                        modifier = Modifier
                                            .width(300.dp)
                                            .animateItem()
                                    ) {
                                        colTracks.forEach { track ->
                                            HomeCompactTrackRow(
                                                track = track,
                                                isPlaying = currentTrackId == track.id,
                                                onClick = { onItemTap(track, section.tracks) },
                                                onLongClick = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    onMoreClick(track)
                                                },
                                                onMoreClick = { onMoreClick(track) },
                                                onPlayNext = { onPlayNext(track) },
                                                onAddQueue = { onAddQueue(track) }
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                HomeSectionType.SPEED_DIAL -> {
                    item(key = "sec_speed_${idx}_${section.title}") {
                        val pages = remember(section.tracks) { section.tracks.chunked(6) }
                        val rowState = rememberLazyListState()
                        val snapFling = rememberSnapFlingBehavior(lazyListState = rowState)
                        val activePageIdx by remember {
                            derivedStateOf { rowState.firstVisibleItemIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0)) }
                        }
                        ShelfStaggerEntrance(order = idx) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                LazyRow(
                                    state = rowState,
                                    flingBehavior = snapFling,
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .nestedScroll(shelfNestedScroll)
                                ) {
                                    items(pages.size, key = { p -> "sd_${idx}_$p" }) { pIdx ->
                                        Box(modifier = Modifier.animateItem()) {
                                            SpeedDialGridPage(
                                                tracks = pages[pIdx],
                                                currentTrackId = currentTrackId,
                                                isFirstPage = pIdx == 0,
                                                onTrackClick = { t -> onItemTap(t, section.tracks) },
                                                onLongClick = { t ->
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    onMoreClick(t)
                                                }
                                            )
                                        }
                                    }
                                }
                            if (pages.size > 1) {
                                Spacer(modifier = Modifier.height(10.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val colors = KuroAppTheme.colors
                                    pages.indices.forEach { dotIdx ->
                                        val isCurrentDot = dotIdx == activePageIdx
                                        val dotWidth by animateDpAsState(
                                            targetValue = if (isCurrentDot) 16.dp else 6.dp,
                                            animationSpec = MotionTokens.fastSpring(),
                                            label = "sd_dot_w_$dotIdx"
                                        )
                                        Box(
                                            modifier = Modifier
                                                .padding(horizontal = 3.dp)
                                                .width(dotWidth)
                                                .height(6.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    if (isCurrentDot) colors.textPrimary else colors.textMuted.copy(alpha = 0.35f)
                                                )
                                        )
                                    }
                                }
                                }
                            }
                        }
                    }
                }

                HomeSectionType.WIDE_CARDS -> {
                    item(key = "sec_wide_${idx}_${section.title}") {
                        ShelfStaggerEntrance(order = idx) {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .nestedScroll(shelfNestedScroll)
                            ) {
                                items(section.tracks, key = { "wide_${idx}_${it.id}" }) { track ->
                                    Box(modifier = Modifier.animateItem()) {
                                        WideVideoMusicCard(
                                            track = track,
                                            isPlaying = currentTrackId == track.id,
                                            onClick = { onItemTap(track, section.tracks) },
                                            onLongClick = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onMoreClick(track)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    item(key = "sec_carousel_${idx}_${section.title}") {
                        ShelfStaggerEntrance(order = idx) {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .nestedScroll(shelfNestedScroll)
                            ) {
                                items(section.tracks, key = { "sq_${idx}_${it.id}" }) { track ->
                                    Box(modifier = Modifier.animateItem()) {
                                        YtmMusicCard(
                                            track = track,
                                            isPlaying = currentTrackId == track.id,
                                            onClick = { onItemTap(track, section.tracks) },
                                            onPlayBadgeClick = { onPlayImmediately(track, section.tracks) },
                                            onLongClick = {
                                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                onMoreClick(track)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "home_explore_tiles") {
            Box(modifier = Modifier.animateItem()) {
                HomeExploreQuickRow(
                    onSelectGenre = onSelectExplore
                )
            }
        }

        item {
            Spacer(modifier = Modifier.height(130.dp))
        }
    }
}

@Composable
internal fun HomeMonochromeSkeleton() {
    val colors = KuroAppTheme.colors
    val pulseTransition = rememberInfiniteTransition(label = "home_skeleton_pulse")
    val pulseAlpha by pulseTransition.animateFloat(
        initialValue = 0.28f,
        targetValue = 0.62f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "skeleton_alpha"
    )
    val baseColor = colors.card
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier
                .width(148.dp)
                .height(22.dp)
                .drawBehind {
                    drawRoundRect(
                        color = baseColor.copy(alpha = pulseAlpha),
                        cornerRadius = CornerRadius(8.dp.toPx())
                    )
                }
        )
        repeat(4) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .drawBehind {
                            drawRoundRect(
                                color = baseColor.copy(alpha = pulseAlpha),
                                cornerRadius = CornerRadius(6.dp.toPx())
                            )
                        }
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.65f)
                            .height(14.dp)
                            .drawBehind {
                                drawRoundRect(
                                    color = baseColor.copy(alpha = pulseAlpha),
                                    cornerRadius = CornerRadius(4.dp.toPx())
                                )
                            }
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.42f)
                            .height(11.dp)
                            .drawBehind {
                                drawRoundRect(
                                    color = baseColor.copy(alpha = pulseAlpha * 0.8f),
                                    cornerRadius = CornerRadius(4.dp.toPx())
                                )
                            }
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            repeat(2) {
                Box(
                    modifier = Modifier
                        .size(156.dp)
                        .drawBehind {
                            drawRoundRect(
                                color = baseColor.copy(alpha = pulseAlpha * 0.85f),
                                cornerRadius = CornerRadius(12.dp.toPx())
                            )
                        }
                )
            }
        }
    }
}

@Composable
private fun SpeedDialSectionHeader(
    title: String,
    avatarUrl: String?,
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = avatarUrl,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .border(1.dp, colors.border.copy(alpha = 0.5f), CircleShape)
            )
            Spacer(modifier = Modifier.width(10.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = Typography.headlineSmall.copy(fontSize = 22.sp, fontWeight = FontWeight.ExtraBold),
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.Default.KeyboardArrowRight,
                    contentDescription = "Open Speed Dial",
                    tint = colors.textMuted,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

@Composable
private fun SimilarToSectionHeader(
    title: String,
    avatarUrl: String?,
    onClick: () -> Unit = {}
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(start = 16.dp, end = 16.dp, top = 22.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!avatarUrl.isNullOrBlank()) {
            AsyncImage(
                model = avatarUrl,
                contentDescription = title,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .border(1.dp, colors.border.copy(alpha = 0.45f), CircleShape)
            )
            Spacer(modifier = Modifier.width(12.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = Typography.headlineSmall.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HomeSectionHeader(
    title: String,
    actionText: String? = null,
    onActionClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = Typography.headlineSmall.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!actionText.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            val haptic = LocalHapticFeedback.current
            val actionInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .kuroElasticPress(actionInteraction, pressedScale = 0.93f)
                    .clip(CircleShape)
                    .border(1.dp, colors.border, CircleShape)
                    .clickable(interactionSource = actionInteraction, indication = null) {
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onActionClick()
                    }
                    .padding(horizontal = 12.dp, vertical = 5.dp)
            ) {
                Text(
                    text = actionText,
                    style = Typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.textPrimary,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

