package com.ayashii.kuro.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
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
import com.ayashii.kuro.ui.components.rememberReducedMotion
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroRadius
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroElasticPress
import com.ayashii.kuro.ui.motion.KuroMotion as MotionTokens
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.dominantGradientBackground
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel

/**
 * Play-next di level UI: VM belum punya API "playNext", jadi track ditambahkan ke
 * antrean lalu dipindahkan tepat setelah lagu yang sedang diputar. Aman dipanggil
 * dari UI lane (PlayerQueueManager synchronized).
 */
internal fun playNextFromUi(track: Track, viewModel: MusicViewModel) {
    viewModel.addToQueue(track)
    val queue = viewModel.queueState.value
    val currentIndex = viewModel.getCurrentQueueIndex()
    val addedIndex = queue.indexOfFirst { it.id == track.id }
    if (addedIndex > currentIndex + 1) {
        viewModel.moveQueueItem(addedIndex, currentIndex + 1)
    }
}

/**
 * Prevents inner horizontal shelves (Quick Picks, Mix cards, Carousels) from leaking
 * leftover horizontal drag/fling deltas to the outer MainActivity HorizontalPager.
 */
@Composable
private fun rememberHorizontalShelfNestedScroll(): NestedScrollConnection {
    return remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource
            ): Offset = available.copy(y = 0f)

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity =
                available.copy(y = 0f)
        }
    }
}





@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: MusicViewModel,
    onOpenSearchTab: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val homeSections by viewModel.homeSections.collectAsState()
    val trendingTracks by viewModel.trendingTracks.collectAsState()
    val genreTracks by viewModel.genreTracks.collectAsState()
    val genreSections by viewModel.genreSections.collectAsState()
    val isLoadingGenre by viewModel.isLoadingGenre.collectAsState()
    val isLoadingTrending by viewModel.isLoadingTrending.collectAsState()
    val isRefreshingHome by viewModel.isRefreshingHome.collectAsState()
    val activeBrowseDetails by viewModel.activeBrowseDetails.collectAsState()
    val isLoadingBrowseDetails by viewModel.isLoadingBrowseDetails.collectAsState()
    val pullRefreshState = rememberPullToRefreshState()
    val isLoadingTrack by viewModel.isLoadingTrack.collectAsState()
    val isPlayerExpanded by viewModel.isPlayerExpanded.collectAsState()
    val currentTrack by viewModel.currentTrack.collectAsState()
    /* Keadaan putar sebenarnya (bukan sekadar lagu saat ini): equalizer
       baris lagu berhenti saat pause (audit efisiensi #18). */
    val isPlaybackPlaying by viewModel.isPlaying.collectAsState()
    val currentAccount by viewModel.authState.collectAsState()
    val favorites by viewModel.favorites.collectAsState()
    val recentlyPlayed by viewModel.recentlyPlayed.collectAsState()
    val favoriteIds = remember(favorites) { favorites.mapTo(HashSet()) { it.id } }
    /* Hoisted once per screen: TrackItem rows receive this instead of each row*/
    /* re-reading two Settings.Global animation scales (see rememberReducedMotion).*/
    val reducedMotion = rememberReducedMotion()
    /* Helper batch C untuk motion chip; sekali di level layar. */
    val reduceMotion = rememberReduceMotion()

    var showProfileMenu by rememberSaveable { mutableStateOf(false) }
    var showLoginWebView by rememberSaveable { mutableStateOf(false) }
    var showSettingsDialog by rememberSaveable { mutableStateOf(false) }
    var showRecentsDialog by rememberSaveable { mutableStateOf(false) }
    var showQueueSheet by rememberSaveable { mutableStateOf(false) }
    var trackForPlaylist by remember { mutableStateOf<Track?>(null) }
    var trackForOptions by remember { mutableStateOf<Track?>(null) }

    val haptic = LocalHapticFeedback.current
    /* Flag stagger Home dihoist ke sini, di LUAR cabang kondisional
       Loading/Sections/Tracks di bawah: rememberSaveable di dalam cabang
       Sections hilang setiap kali cabang berganti (Loading saat ganti
       genre), sehingga stagger replay. Di level layar flag tahan
       Loading, ganti genre/tab, dan rotasi. */
    var homeStaggerPlayed by rememberSaveable { mutableStateOf(false) }
    var selectedGenre by rememberSaveable { mutableStateOf("Semua") }
    /* Stable chip list: genre keys are static, only labels resolve from resources.*/
    /* remember() avoids building a new List (and invalidating remember(visibleMoodChips))*/
    /* on every recomposition.*/
    val genreChips = remember {
        listOf(
            "Semua" to R.string.home_genre_all,
            "Energize" to R.string.home_genre_energize,
            "Relax" to R.string.home_genre_relax,
            "Workout" to R.string.home_genre_workout,
            "Focus" to R.string.home_genre_focus,
            "Feel good" to R.string.home_genre_feel_good,
            "Sad" to R.string.home_genre_sad,
            "Romance" to R.string.home_genre_romance
        )
    }
    val genreRowState = rememberLazyListState()
    val mainListState = rememberLazyListState()
    val genreListState = rememberLazyListState()
    val shelfNestedScroll = rememberHorizontalShelfNestedScroll()

    BackHandler(enabled = !isPlayerExpanded && selectedGenre != "Semua") {
        selectedGenre = "Semua"
        viewModel.loadTrending()
    }

    val colors = KuroAppTheme.colors

    val ambientImageUrl = remember(currentTrack?.id, homeSections, trendingTracks, selectedGenre) {
        currentTrack?.artworkUrl(ArtworkBucket.SMALL)
            ?: homeSections.firstOrNull()?.tracks?.firstOrNull()?.artworkUrl(ArtworkBucket.SMALL)
            ?: trendingTracks.firstOrNull()?.artworkUrl(ArtworkBucket.SMALL)
    }
    /* State warna dominan: hanya dibaca di leaf background di bawah
       (fase draw), supaya tween 450ms tidak me-recompose seluruh Home
       per frame (audit efisiensi #2). */
    val dominantAmbientState = rememberDynamicDominantColor(
        imageUrl = ambientImageUrl,
        defaultColor = colors.card,
        reduceMotion = reduceMotion
    )

    val onSmartItemTap: (Track, List<Track>) -> Unit = { item, sectionTracks ->
        if (item.isCollection || item.isArtistProfile) {
            viewModel.openBrowseItemDetails(item)
        } else {
            viewModel.playHomeItem(item, sectionTracks)
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .dominantGradientBackground(dominantAmbientState) { dominantAmbient ->
                    val moodBoost = when (selectedGenre) {
                        "Feel good" -> Color(0xFF4C3A1E)
                        "Relax" -> Color(0xFF1D353A)
                        "Sad" -> Color(0xFF1E263B)
                        "Energize" -> Color(0xFF3F1F2B)
                        "Romance" -> Color(0xFF3A1F33)
                        "Focus" -> Color(0xFF202D2A)
                        "Workout" -> Color(0xFF3B241E)
                        else -> dominantAmbient
                    }
                    val blended = if (selectedGenre == "Semua") {
                        dominantAmbient
                    } else {
                        lerp(dominantAmbient, moodBoost, 0.35f)
                    }
                    val topAmbientTint =
                        blended.copy(alpha = if (colors.isDark) 0.20f else 0.08f)
                    Brush.verticalGradient(
                        0.0f to topAmbientTint,
                        0.28f to colors.background,
                        1.0f to colors.background
                    )
                }
                .statusBarsPadding()
                .padding(top = KuroSpacing.sm)
        ) {
            HomeTopBar(
                currentAccount = currentAccount,
                onRecentsClick = { showRecentsDialog = true },
                onSearchClick = onOpenSearchTab,
                onProfileClick = { showProfileMenu = true }
            )

            val visibleMoodChips = remember(selectedGenre, genreChips) {
                if (selectedGenre == "Semua") {
                    genreChips.filter { it.first != "Semua" }
                } else {
                    genreChips
                }
            }

            LaunchedEffect(selectedGenre, visibleMoodChips, reduceMotion) {
                val selectedIndex = visibleMoodChips.indexOfFirst { it.first == selectedGenre }
                if (selectedIndex >= 0) {
                    /* Reduce motion: chip terpilih langsung terlihat,
                       tanpa auto-scroll beranimasi. Scroll manual tetap
                       mengikuti jari. */
                    if (reduceMotion) {
                        genreRowState.scrollToItem(selectedIndex)
                    } else {
                        genreRowState.animateScrollToItem(selectedIndex)
                    }
                }
            }

            LazyRow(
                state = genreRowState,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .nestedScroll(shelfNestedScroll)
            ) {
                items(visibleMoodChips, key = { it.first }) { (genreKey, genreLabelRes) ->
                    val genreLabel = stringResource(genreLabelRes)
                    val isResetChip = genreKey == "Semua"
                    val isSelected = !isResetChip && selectedGenre == genreKey
                    /* Warna effects 150ms + skala spring tipis saat
                       terpilih; skala di graphicsLayer (tanpa relayout
                       LazyRow). Reduce motion: snap, skala tetap 1. */
                    val chipColorSpec: AnimationSpec<Color> =
                        if (reduceMotion) snap() else MotionTokens.fastEffects()
                    val chipScaleSpec: AnimationSpec<Float> =
                        if (reduceMotion) snap() else MotionTokens.fastSpring()
                    val chipScaleState = animateFloatAsState(
                        targetValue = if (isSelected && !reduceMotion) 1.05f else 1f,
                        animationSpec = chipScaleSpec,
                        label = "home_chip_scale"
                    )
                    val chipBg by animateColorAsState(
                        targetValue = when {
                            isSelected -> colors.accent
                            colors.isDark -> PureWhite.copy(alpha = 0.14f)
                            else -> colors.card.copy(alpha = 0.9f)
                        },
                        animationSpec = chipColorSpec,
                        label = "home_chip_bg"
                    )
                    val chipBorder by animateColorAsState(
                        targetValue = when {
                            isSelected -> colors.accent
                            colors.isDark -> PureWhite.copy(alpha = 0.14f)
                            else -> colors.border.copy(alpha = 0.6f)
                        },
                        animationSpec = chipColorSpec,
                        label = "home_chip_border"
                    )
                    val chipContent by animateColorAsState(
                        targetValue = if (isSelected) colors.background else colors.textPrimary,
                        animationSpec = chipColorSpec,
                        label = "home_chip_content"
                    )
                    Box(
                        modifier = Modifier
                            .height(KuroSpacing.huge)
                            .clickable {
                                if (isResetChip || isSelected) {
                                    if (selectedGenre != "Semua") {
                                        selectedGenre = "Semua"
                                        if (homeSections.isEmpty() && trendingTracks.isEmpty()) {
                                            viewModel.loadTrending()
                                        }
                                    }
                                } else {
                                    selectedGenre = genreKey
                                    viewModel.loadGenreTracks(genreKey)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .graphicsLayer {
                                    val chipScale = chipScaleState.value
                                    scaleX = chipScale
                                    scaleY = chipScale
                                }
                                .clip(RoundedCornerShape(KuroRadius.full))
                                .background(chipBg)
                                .border(1.dp, chipBorder, RoundedCornerShape(KuroRadius.full))
                                .padding(horizontal = KuroSpacing.md),
                            contentAlignment = Alignment.Center
                        ) {
                        if (isResetChip) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = genreLabel,
                                tint = chipContent,
                                modifier = Modifier.size(16.dp)
                            )
                        } else {
                            Text(
                                text = genreLabel,
                                style = Typography.labelLarge.copy(
                                    fontSize = 14.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium
                                ),
                                color = chipContent,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        }
                    }
                }
            }

            /* material3 1.3.0: PullToRefreshContainer dihapus -> PullToRefreshBox.*/
            /* isRefreshing dikendalikan state VM agar spinner bertahan sampai*/
            /* data selesai; state internal (isRefreshing/endRefresh) tidak ada lagi*/
            /* di 1.3.0 - PullToRefreshBox menangani spinner dari param isRefreshing.*/
            PullToRefreshBox(
                isRefreshing = isRefreshingHome || isLoadingGenre,
                onRefresh = {
                    if (selectedGenre == "Semua") {
                        viewModel.refreshHome()
                    } else {
                        viewModel.loadGenreTracks(selectedGenre)
                    }
                },
                state = pullRefreshState,
                modifier = Modifier.fillMaxSize()
            ) {
                val activeGenreLabel = when (selectedGenre) {
                    "Semua" -> ""
                    "FEmusic_new_releases" -> "New releases"
                    "FEmusic_charts" -> "Charts"
                    "FEmusic_moods_and_genres" -> "Moods & genres"
                    else -> genreChips.firstOrNull { it.first == selectedGenre }
                        ?.let { stringResource(it.second) } ?: selectedGenre
                }
                val effectiveHomeSections = remember(homeSections, trendingTracks) {
                    if (homeSections.isNotEmpty()) {
                        homeSections.take(MAX_HOME_SHELVES)
                    } else if (trendingTracks.isNotEmpty()) {
                        listOf(
                            HomeSection(
                                title = "Quick picks",
                                tracks = trendingTracks,
                                layoutType = HomeSectionType.COMPACT_COLUMNS
                            )
                        )
                    } else {
                        emptyList()
                    }
                }
                val contentState: HomeUiState = remember(
                    selectedGenre,
                    effectiveHomeSections,
                    genreSections,
                    genreTracks,
                    isLoadingTrending,
                    isLoadingGenre
                ) {
                    when {
                        selectedGenre == "Semua" -> when {
                            isLoadingTrending && effectiveHomeSections.isEmpty() -> HomeUiState.Loading
                            effectiveHomeSections.isNotEmpty() -> HomeUiState.Sections(effectiveHomeSections)
                            else -> HomeUiState.Empty
                        }
                        isLoadingGenre && genreSections.isEmpty() && genreTracks.isEmpty() -> HomeUiState.Loading
                        genreSections.isNotEmpty() -> HomeUiState.Sections(genreSections)
                        genreTracks.isNotEmpty() -> HomeUiState.Tracks(genreTracks)
                        else -> HomeUiState.Empty
                    }
                }
                when (contentState) {
                    HomeUiState.Loading -> HomeMonochromeSkeleton()
                    is HomeUiState.Sections -> HomeShelvesColumn(
                        sections = contentState.sections,
                        listState = if (selectedGenre == "Semua") mainListState else genreListState,
                        currentTrackId = currentTrack?.id,
                        shelfNestedScroll = shelfNestedScroll,
                        onItemTap = onSmartItemTap,
                        onPlayImmediately = { item, tracks -> viewModel.playHomeItem(item, tracks) },
                        onMoreClick = { trackForOptions = it },
                        onPlayNext = { playNextFromUi(it, viewModel) },
                        onAddQueue = { viewModel.addToQueue(it) },
                        onSelectExplore = { browseKey ->
                            selectedGenre = browseKey
                            viewModel.loadGenreTracks(browseKey)
                        },
                        staggerAlreadyPlayed = homeStaggerPlayed,
                        onStaggerPlayed = { homeStaggerPlayed = true }
                    )
                    is HomeUiState.Tracks -> {
                        val genreTrackList = contentState.tracks
                        LazyColumn(
                            state = genreListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(top = 6.dp)
                        ) {
                            itemsIndexed(genreTrackList, key = { idx, t -> "genre_${idx}_${t.id}" }, contentType = { _, _ -> "track" }) { _, track ->
                                val isFav = track.id in favoriteIds
                                TrackItem(
                                    track = track,
                                    isFavorite = isFav,
                                    animateEqualizer = isPlaybackPlaying && !isPlayerExpanded,
                                    isPlaying = currentTrack?.id == track.id,
                                    isLoading = isLoadingTrack && currentTrack?.id == track.id,
                                    onClick = { onSmartItemTap(track, genreTrackList) },
                                    onFavoriteClick = { viewModel.toggleFavorite(track) },
                                    onMoreClick = { trackForOptions = track },
                                    onPlayNext = { playNextFromUi(track, viewModel) },
                                    onAddQueue = { viewModel.addToQueue(track) },
                                    reducedMotion = reducedMotion
                                )
                            }
                            item { Spacer(modifier = Modifier.height(130.dp)) }
                        }
                    }
                    HomeUiState.Empty -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (selectedGenre == "Semua") {
                                stringResource(R.string.home_empty)
                            } else {
                                stringResource(R.string.home_no_songs_genre, activeGenreLabel)
                            },
                            style = Typography.bodyMedium,
                            color = colors.textMuted
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = activeBrowseDetails != null,
            enter = if (reduceMotion) {
                androidx.compose.animation.EnterTransition.None
            } else {
                slideInVertically(
                    animationSpec = tween(260, easing = KuroMotion.EmphasizedDecelerate),
                    initialOffsetY = { it }
                ) + fadeIn(tween(200))
            },
            exit = if (reduceMotion) {
                androidx.compose.animation.ExitTransition.None
            } else {
                slideOutVertically(
                    animationSpec = tween(220, easing = KuroMotion.EmphasizedAccelerate),
                    targetOffsetY = { it }
                ) + fadeOut(tween(160))
            }
        ) {
            activeBrowseDetails?.let { details ->
                PlaylistDetailSheet(
                    details = details,
                    isLoading = isLoadingBrowseDetails,
                    currentTrackId = currentTrack?.id,
                    viewModel = viewModel,
                    onDismiss = { viewModel.closeBrowseItemDetails() },
                    onTrackMoreClick = { trackForOptions = it }
                )
            }
        }
    }

    if (showProfileMenu) {
        ProfileMenuSheet(
            account = currentAccount,
            viewModel = viewModel,
            onLoginClick = { showLoginWebView = true },
            onLogoutClick = { viewModel.logout() },
            onOpenSettingsClick = { showSettingsDialog = true },
            onDismiss = { showProfileMenu = false }
        )
    }

    if (showLoginWebView) {
        LoginWebViewDialog(
            onDismiss = { showLoginWebView = false },
            onLoginSuccess = { showProfileMenu = true }
        )
    }

    if (showSettingsDialog) {
        SettingsDialog(
            onDismiss = { showSettingsDialog = false }
        )
    }

    if (showRecentsDialog) {
        AlertDialog(
            onDismissRequest = { showRecentsDialog = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.History,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.home_recently_played),
                        style = Typography.titleLarge,
                        color = colors.textPrimary
                    )
                }
            },
            text = {
                if (recentlyPlayed.isEmpty()) {
                    Text(
                        text = stringResource(R.string.home_no_history),
                        style = Typography.bodyMedium,
                        color = colors.textMuted
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(recentlyPlayed, key = { it.id }) { track ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.card)
                                    .clickable {
                                        viewModel.playTrack(track, recentlyPlayed)
                                        showRecentsDialog = false
                                    }
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AsyncImage(
                                    model = track.artworkUrl(ArtworkBucket.SMALL),
                                    contentDescription = track.title,
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(RoundedCornerShape(6.dp)),
                                    contentScale = ContentScale.Crop
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = track.title,
                                        style = Typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                        color = colors.textPrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = track.artist,
                                        style = Typography.bodySmall,
                                        color = colors.textMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRecentsDialog = false }) {
                    Text(stringResource(R.string.action_close), color = colors.textPrimary)
                }
            },
            containerColor = colors.background
        )
    }

    if (trackForOptions != null) {
        val targetTrack = trackForOptions!!
        TrackOptionsBottomSheet(
            track = targetTrack.copy(isFavorite = targetTrack.id in favoriteIds),
            viewModel = viewModel,
            onDismiss = { trackForOptions = null },
            onOpenLyrics = {
                trackForOptions = null
                viewModel.expandPlayer(true)
            },
            onOpenQueue = {
                trackForOptions = null
                showQueueSheet = true
            },
            onOpenSettings = {
                trackForOptions = null
                showSettingsDialog = true
            },
            onAddToPlaylist = {
                trackForPlaylist = targetTrack
                trackForOptions = null
            }
        )
    }

    if (showQueueSheet) {
        QueueBottomSheet(
            viewModel = viewModel,
            onDismiss = { showQueueSheet = false }
        )
    }

    if (trackForPlaylist != null) {
        AddToPlaylistDialog(
            track = trackForPlaylist!!,
            viewModel = viewModel,
            onDismiss = { trackForPlaylist = null }
        )
    }
}






@Composable
private fun HomeTopBar(
    currentAccount: UserAccount?,
    onRecentsClick: () -> Unit,
    onSearchClick: () -> Unit = {},
    onProfileClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val reducedMotion = rememberReducedMotion()
    val entrance = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reducedMotion) {
            entrance.animateTo(1f, tween(360, easing = KuroMotion.EmphasizedDecelerate))
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = KuroSpacing.lg, vertical = KuroSpacing.xs)
            .graphicsLayer {
                alpha = entrance.value
                translationY = (1f - entrance.value) * (-6).dp.toPx()
            },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AccountTopButton(
                account = currentAccount,
                onClick = onProfileClick
            )
            Spacer(modifier = Modifier.width(KuroSpacing.md))
            Column {
                val hour = remember { java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY) }
                Text(
                    text = stringResource(
                        when (hour) {
                            in 5..10 -> R.string.greeting_morning
                            in 11..14 -> R.string.greeting_afternoon
                            in 15..18 -> R.string.greeting_evening
                            else -> R.string.greeting_night
                        }
                    ),
                    style = Typography.headlineMedium.copy(
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "Kuro",
                    style = Typography.bodySmall.copy(fontSize = 12.sp),
                    color = colors.textMuted,
                    maxLines = 1
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onRecentsClick,
                modifier = Modifier.size(KuroSpacing.huge)
            ) {
                Icon(
                    imageVector = Icons.Outlined.History,
                    contentDescription = "History",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(2.dp))
            IconButton(
                onClick = onSearchClick,
                modifier = Modifier.size(KuroSpacing.huge)
            ) {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = "Search",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }
}

@Composable
fun AccountTopButton(
    account: UserAccount?,
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    var avatarLoadFailed by remember(account?.avatarUrl) { mutableStateOf(false) }
    /* Finding 43: avatar URLs are remote-supplied; only allowlisted
       https image hosts may be fetched. */
    val validatedAvatarUrl = ArtworkUrls.sanitizedRemoteArtworkUrl(account?.avatarUrl)
        .artworkUrl(ArtworkBucket.SMALL)
    val showPhoto = account != null && validatedAvatarUrl != null && !avatarLoadFailed
    val initial = account?.name
        ?.takeIf { it.isNotBlank() && it != "YouTube User" }
        ?.trim()
        ?.take(1)
        ?.uppercase()
        ?: account?.email?.trim()?.take(1)?.uppercase()
        ?: "K"

    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(KuroSpacing.huge)
            .kuroElasticPress(interaction, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(if (!showPhoto) colors.accent else colors.card)
            .border(1.dp, colors.border, CircleShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center
    ) {
        if (showPhoto) {
            AsyncImage(
                model = validatedAvatarUrl,
                contentDescription = "Account Profile",
                contentScale = ContentScale.Crop,
                onError = { avatarLoadFailed = true },
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
            )
        } else {
            Text(
                text = initial,
                style = Typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 14.sp),
                color = colors.background
            )
        }
    }
}
