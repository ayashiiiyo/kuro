package com.ayashii.kuro.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.nestedScroll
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
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.HomeSectionType
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroIcons
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.artworkUrl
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
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    favoriteIds: Set<String>,
    onFavorite: (Track) -> Unit,
    showSpotlight: Boolean,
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
    val feature = remember(sections, showSpotlight) {
        if (showSpotlight) recommendForHome(sections) else null
    }
    val columns = if (LocalConfiguration.current.screenWidthDp < 346 ||
        LocalDensity.current.fontScale > 1.15f) 1 else 2
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 4.dp, bottom = 104.dp)
    ) {
        if (feature != null) {
            item(key = "home_feature") {
                val (track, songs) = feature
                val current = track.id == currentTrackId
                HomeSpotlight(
                    track = track,
                    playing = current && isPlaying,
                    liked = track.id in favoriteIds,
                    onFavorite = { onFavorite(track) },
                    onPlay = { if (current) onPlayPause() else onPlayImmediately(track, songs) }
                )
            }
        }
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
                    } else {
                        val speed = layoutType == HomeSectionType.SPEED_DIAL
                        val title = when {
                            speed && section.title.equals("Speed dial", true) -> stringResource(R.string.home_shortcuts)
                            section.title.equals("Quick picks", true) -> stringResource(R.string.home_quick_picks_title)
                            section.title.equals("Listen again", true) -> stringResource(R.string.home_play_again)
                            else -> section.title
                        }
                        val canPlay = playableSongs.isNotEmpty() && (speed ||
                            layoutType == HomeSectionType.COMPACT_COLUMNS || playableSongs.size == section.tracks.size)
                        HomeSectionHeader(title, canPlay) {
                            if (canPlay) onPlayImmediately(playableSongs.first(), playableSongs)
                        }
                    }
                }
            }
            when (layoutType) {
                HomeSectionType.SPEED_DIAL, HomeSectionType.COMPACT_COLUMNS -> {
                    item(key = "sec_pages_${idx}_${section.title}") {
                        val speed = layoutType == HomeSectionType.SPEED_DIAL
                        val pages = remember(section.tracks, speed, columns) {
                            section.tracks.chunked(if (speed) columns * 3 else 4)
                        }
                        val pager = rememberPagerState(pageCount = { pages.size })
                        ShelfStaggerEntrance(order = idx, playEntrance = playStagger) {
                            Column(Modifier.fillMaxWidth()) {
                                HorizontalPager(
                                    state = pager,
                                    modifier = Modifier.fillMaxWidth().nestedScroll(shelfNestedScroll),
                                    verticalAlignment = Alignment.Top
                                ) { page ->
                                    // A partial last page should not pull the following sections up.
                                    val minHeight = when {
                                        pages.size == 1 -> 0.dp
                                        speed -> 196.dp // three 60dp rows, two 8dp gaps
                                        else -> 240.dp // four 60dp rows
                                    }
                                    Column(Modifier.fillMaxWidth().heightIn(min = minHeight).padding(horizontal = 16.dp)) {
                                        if (speed) {
                                            SpeedDialGridPage(
                                                tracks = pages[page], columns = columns,
                                                currentTrackId = currentTrackId.takeIf { isPlaying },
                                                onTrackClick = { onItemTap(it, section.tracks) },
                                                onLongClick = {
                                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                                    onMoreClick(it)
                                                }
                                            )
                                        } else {
                                            pages[page].forEach { track ->
                                                HomeCompactTrackRow(
                                                    track = track, isPlaying = isPlaying && currentTrackId == track.id,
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
                                if (pages.size in 2..12) {
                                    Row(Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp),
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        val colors = KuroAppTheme.colors
                                        pages.indices.forEach { index ->
                                            val active = pager.currentPage == index
                                            Box(Modifier.width(if (active) 16.dp else 5.dp).height(5.dp)
                                                .background(if (active) colors.accent else colors.textMuted.copy(0.45f), CircleShape))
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
                                            isPlaying = isPlaying && currentTrackId == track.id,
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
                                            isPlaying = isPlaying && currentTrackId == track.id,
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
    val base = colors.textPrimary.copy(alpha = pulseAlpha * 0.16f)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.fillMaxWidth().height(168.dp).background(base, RoundedCornerShape(24.dp)))
        repeat(2) {
            Box(Modifier.padding(top = 12.dp).width(140.dp).height(22.dp).background(base, CircleShape))
            repeat(3) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    repeat(2) { Box(Modifier.weight(1f).height(60.dp).background(base, RoundedCornerShape(15.dp))) }
                }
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
private fun HomeSectionHeader(title: String, canPlay: Boolean, onPlay: () -> Unit) {
    val colors = KuroAppTheme.colors
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp)
        .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = Typography.headlineSmall.copy(fontWeight = FontWeight.Bold, letterSpacing = (-0.45).sp),
            color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        if (canPlay) {
            Row(Modifier.clip(CircleShape).clickable(onClick = onPlay).heightIn(min = 48.dp)
                .padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(KuroIcons.Play, null, Modifier.size(14.dp), tint = colors.accent)
                Spacer(Modifier.width(5.dp))
                Text(stringResource(R.string.home_play_all), style = Typography.labelMedium,
                    color = colors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
