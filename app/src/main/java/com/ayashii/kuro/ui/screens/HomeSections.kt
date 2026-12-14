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
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.components.AddToPlaylistDialog
import com.ayashii.kuro.ui.components.LoginWebViewDialog
import com.ayashii.kuro.ui.components.PlaylistDetailSheet
import com.ayashii.kuro.ui.components.ProfileMenuSheet
import com.ayashii.kuro.ui.components.QueueBottomSheet
import com.ayashii.kuro.ui.components.SettingsDialog
import com.ayashii.kuro.ui.components.TrackItem
import com.ayashii.kuro.ui.components.TrackOptionsBottomSheet
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroRadius
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroElasticPress
import com.ayashii.kuro.ui.motion.KuroMotion as MotionTokens
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.delay

private fun resolveEffectiveLayout(section: HomeSection): HomeSectionType = section.layoutType

internal const val MAX_HOME_SHELVES = 6

internal sealed interface HomeUiState {
    object Loading : HomeUiState
    data class Sections(val sections: List<HomeSection>) : HomeUiState
    data class Tracks(val tracks: List<Track>) : HomeUiState
    object Empty : HomeUiState
}

/**
 * Entrance stagger per section Home: fade + naik 10dp, delay 45ms per
 * urutan section, durasi 300ms (total maks 225+300=525ms < 600ms).
 *
 * [playEntrance] adalah state di [HomeShelvesColumn] yang hanya true
 * selama jendela stagger pertama (~600 ms) lalu dimatikan permanen;
 * flag "sudah main" dihoist ke HomeScreen (rememberSaveable di luar
 * cabang Loading/Sections) supaya tidak hilang saat cabang berganti.
 * Section yang baru ter-compose setelah jendela lewat (scroll ke
 * bawah/atas, ganti genre, rotasi, kembali dari tab lain) tampil
 * langsung tanpa stagger ulang. Reduce motion membuat [playEntrance]
 * false sejak awal: langsung tampil, tanpa slide/fade.
 *
 * Progress dibaca hanya di graphicsLayer, jadi animasi tidak
 * me-recompose isi section per frame.
 */
@Composable
private fun ShelfStaggerEntrance(
    order: Int,
    playEntrance: Boolean,
    content: @Composable () -> Unit
) {
    /* Tangkap keputusan sekali: flip playEntrance saat jendela stagger
       ditutup hanya memengaruhi item yang baru ter-compose, tidak
       memotong animasi item ini di tengah jalan. */
    val shouldPlay = remember { playEntrance }
    val progress = remember { Animatable(if (shouldPlay) 0f else 1f) }
    LaunchedEffect(Unit) {
        if (shouldPlay) {
            progress.animateTo(
                1f,
                tween(
                    durationMillis = KuroMotion.DURATION_MEDIUM,
                    delayMillis = (order * 45).coerceAtMost(225),
                    easing = KuroMotion.EmphasizedDecelerate
                )
            )
        } else if (progress.value < 1f) {
            progress.snapTo(1f)
        }
    }

    Box(
        modifier = Modifier.graphicsLayer {
            val p = progress.value
            alpha = p
            translationY = (1f - p) * 10.dp.toPx()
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
    onSelectExplore: (String) -> Unit,
    /* Flag "stagger sudah main" milik HomeScreen (rememberSaveable di
       luar cabang kondisional Loading/Sections): kolom ini bisa dibuang
       dan di-compose lagi (Loading, ganti genre/tab, rotasi) tanpa flag
       ikut hilang, jadi stagger benar-benar hanya sekali. */
    staggerAlreadyPlayed: Boolean = false,
    onStaggerPlayed: () -> Unit = {}
) {
    val haptic = LocalHapticFeedback.current
    val reduceMotion = rememberReduceMotion()
    /* playStagger adalah STATE yang dimatikan setelah jendela stagger
       lewat, bukan remember konstan: item lazy yang baru ter-compose
       sesudahnya (scroll bawah/atas, ganti genre) menerima
       playEntrance=false dan tampil langsung, bukan fade ulang.
       Keputusan awal ditangkap sekali dari flag hoisted; onStaggerPlayed
       langsung mengunci flag di HomeScreen supaya komposisi kolom
       berikutnya tidak memutar ulang, sementara jendela yang sedang
       jalan di komposisi ini tetap selesai. */
    var playStagger by remember {
        mutableStateOf(!staggerAlreadyPlayed && !reduceMotion)
    }
    LaunchedEffect(Unit) {
        onStaggerPlayed()
        if (playStagger) {
            /* Jendela stagger: delay maks 225 ms + durasi 300 ms = 525 ms;
               600 ms memberi margin sebelum dimatikan. Item yang sudah
               ter-compose saat itu progress-nya sudah 1, jadi mematikan
               flag tidak menimbulkan lompatan visual. */
            delay(600L)
            playStagger = false
        }
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp)
    ) {
        sections.forEachIndexed { idx, section ->
            if (idx >= MAX_HOME_SHELVES) return@forEachIndexed
            if (section.tracks.isEmpty()) return@forEachIndexed
            val layoutType = resolveEffectiveLayout(section)

            item(key = "sec_header_${idx}_${section.title}") {
                val playableSongs = section.tracks.filter { !it.isCollection && !it.isArtistProfile }
                /* Header ikut stagger section yang sama (delay
                   identik) supaya section muncul sebagai satu unit. */
                ShelfStaggerEntrance(order = idx, playEntrance = playStagger) {
                    if (layoutType == HomeSectionType.SIMILAR_TO) {
                        SimilarToSectionHeader(
                            title = section.title,
                            avatarUrl = section.headerAvatarUrl.artworkUrl(ArtworkBucket.SMALL)
                                ?: section.tracks.firstOrNull()?.artworkUrl(ArtworkBucket.SMALL),
                            onClick = {
                                section.tracks.firstOrNull()?.let { first ->
                                    onItemTap(first, section.tracks)
                                }
                            }
                        )
                    } else if (layoutType == HomeSectionType.SPEED_DIAL) {
                        SpeedDialSectionHeader(
                            title = section.title,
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
                        } else null
                        HomeSectionHeader(
                            title = section.title,
                            actionText = actionLabel,
                            showChevron = !isSongShelf && section.tracks.isNotEmpty(),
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
            }

            when (layoutType) {
                HomeSectionType.COMPACT_COLUMNS -> {
                    item(key = "sec_compact_${idx}_${section.title}") {
                        val cols = remember(section.tracks) { section.tracks.chunked(4) }
                        val rowState = rememberLazyListState()
                        val snapFling = rememberSnapFlingBehavior(lazyListState = rowState)
                        ShelfStaggerEntrance(order = idx, playEntrance = playStagger) {
                            LazyRow(
                                state = rowState,
                                flingBehavior = snapFling,
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(KuroSpacing.md),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .nestedScroll(shelfNestedScroll)
                            ) {
                                items(cols.size, key = { c -> "col_${idx}_$c" }) { colIdx ->
                                    val colTracks = cols[colIdx]
                                    Column(
                                        modifier = Modifier.width(300.dp)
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
                        val pages = remember(section.tracks) { section.tracks.take(27).chunked(6) }
                        val rowState = rememberLazyListState()
                        val snapFling = rememberSnapFlingBehavior(lazyListState = rowState)
                        val activePageIdx by remember {
                            derivedStateOf { rowState.firstVisibleItemIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0)) }
                        }
                        ShelfStaggerEntrance(order = idx, playEntrance = playStagger) {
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
                                        Box {
                                            SpeedDialGridPage(
                                                tracks = pages[pIdx],
                                                currentTrackId = currentTrackId,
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
                                Spacer(modifier = Modifier.height(KuroSpacing.sm))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    val colors = KuroAppTheme.colors
                                    pages.indices.forEach { dotIdx ->
                                        val isCurrentDot = dotIdx == activePageIdx
                                        Box(
                                            modifier = Modifier
                                                .padding(horizontal = 3.dp)
                                                .width(6.dp)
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
                        ShelfStaggerEntrance(order = idx, playEntrance = playStagger) {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .nestedScroll(shelfNestedScroll)
                            ) {
                                items(section.tracks, key = { "wide_${idx}_${it.id}" }) { track ->
                                    Box {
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
                        ShelfStaggerEntrance(order = idx, playEntrance = playStagger) {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(KuroSpacing.md),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .nestedScroll(shelfNestedScroll)
                            ) {
                                items(section.tracks, key = { "sq_${idx}_${it.id}" }) { track ->
                                    Box {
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
            ShelfStaggerEntrance(order = MAX_HOME_SHELVES, playEntrance = playStagger) {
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
    /* Reduce motion: skeleton statis di alpha tengah, transisi tak
       hingga tidak dibuat sama sekali. */
    val reduceMotion = rememberReduceMotion()
    val pulseAlpha: Float = if (reduceMotion) {
        0.45f
    } else {
        val pulseTransition = rememberInfiniteTransition(label = "home_skeleton_pulse")
        val animatedPulseAlpha by pulseTransition.animateFloat(
            initialValue = 0.28f,
            targetValue = 0.62f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "skeleton_alpha"
        )
        animatedPulseAlpha
    }
    val baseColor = colors.card
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = KuroSpacing.lg, vertical = KuroSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(KuroSpacing.md)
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
                        .size(KuroSpacing.huge)
                        .drawBehind {
                            drawRoundRect(
                                color = baseColor.copy(alpha = pulseAlpha),
                                cornerRadius = CornerRadius(KuroRadius.lg.toPx())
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
                                cornerRadius = CornerRadius(KuroRadius.xl.toPx())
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
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(start = KuroSpacing.lg, end = KuroSpacing.lg, top = KuroSpacing.xl, bottom = KuroSpacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = Typography.headlineSmall.copy(
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold
            ),
            color = colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Icon(
            imageVector = Icons.Default.KeyboardArrowRight,
            contentDescription = "Open section",
            tint = colors.textMuted,
            modifier = Modifier.size(22.dp)
        )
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
            .padding(start = KuroSpacing.lg, end = KuroSpacing.lg, top = KuroSpacing.xl, bottom = KuroSpacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val validatedAvatarUrl = ArtworkUrls.sanitizedArtworkUrl(avatarUrl)
            .artworkUrl(ArtworkBucket.SMALL)
        if (validatedAvatarUrl != null) {
            AsyncImage(
                model = validatedAvatarUrl,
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
                style = Typography.headlineSmall.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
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
    showChevron: Boolean = false,
    onActionClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = KuroSpacing.lg, end = KuroSpacing.lg, top = KuroSpacing.xl, bottom = KuroSpacing.sm),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = Typography.headlineSmall.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (!actionText.isNullOrBlank()) {
            Spacer(modifier = Modifier.width(8.dp))
            val actionInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(interactionSource = actionInteraction, indication = null) {
                        onActionClick()
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = actionText,
                    style = Typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, fontSize = 12.sp),
                    color = colors.textMuted,
                    maxLines = 1,
                    softWrap = false
                )
            }
        } else if (showChevron) {
            IconButton(onClick = onActionClick, modifier = Modifier.size(KuroSpacing.huge)) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowRight,
                    contentDescription = "Open section",
                    tint = colors.textMuted,
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

