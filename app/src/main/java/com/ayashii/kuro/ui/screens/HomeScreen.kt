package com.ayashii.kuro.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.History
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.auth.UserAccount
import com.ayashii.kuro.data.model.ArtworkUrls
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
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroElasticPress
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.KuroMotion as MotionTokens
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroIcons
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.artworkUrl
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
    val genreChips = remember {
        listOf(
            Triple("Semua", R.string.home_genre_all, KuroIcons.Grid),
            Triple("Energize", R.string.home_genre_energize, KuroIcons.Bolt),
            Triple("Relax", R.string.home_genre_relax, KuroIcons.Moon),
            Triple("Workout", R.string.home_genre_workout, KuroIcons.Workout),
            Triple("Focus", R.string.home_genre_focus, KuroIcons.Focus),
            Triple("Feel good", R.string.home_genre_feel_good, KuroIcons.Smile),
            Triple("Sad", R.string.home_genre_sad, KuroIcons.Rain),
            Triple("Romance", R.string.home_genre_romance, KuroIcons.Heart)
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
                .background(colors.background)
                .statusBarsPadding()
                .padding(top = KuroSpacing.sm)
        ) {
            HomeTopBar(
                currentAccount = currentAccount,
                onRecentsClick = { showRecentsDialog = true },
                onSearchClick = onOpenSearchTab,
                onProfileClick = { showProfileMenu = true }
            )

            LaunchedEffect(selectedGenre, reduceMotion) {
                val index = genreChips.indexOfFirst { it.first == selectedGenre }
                val target = index.coerceAtLeast(0)
                if (reduceMotion) genreRowState.scrollToItem(target)
                else genreRowState.animateScrollToItem(target)
            }

            LazyRow(
                state = genreRowState,
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().nestedScroll(shelfNestedScroll)
            ) {
                items(genreChips, key = { it.first }) { (key, label, icon) ->
                    val selected = selectedGenre == key
                    val chipColor by animateColorAsState(
                        targetValue = if (selected) colors.accent
                            else if (colors.isDark) PureWhite.copy(alpha = 0.075f) else PureWhite,
                        animationSpec = if (reduceMotion) snap() else MotionTokens.fastEffects(),
                        label = "mood"
                    )
                    val ink = if (selected) colors.background else colors.textPrimary
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.heightIn(min = 48.dp).selectable(
                            selected = selected, role = Role.Tab,
                            onClick = {
                                if (selectedGenre != "Semua" && (selected || key == "Semua")) {
                                    selectedGenre = "Semua"
                                    if (homeSections.isEmpty() && trendingTracks.isEmpty()) viewModel.loadTrending()
                                } else if (!selected) {
                                    selectedGenre = key
                                    viewModel.loadGenreTracks(key)
                                }
                            }
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .background(chipColor, CircleShape)
                                .border(1.dp, if (selected) Color.Transparent else colors.textPrimary.copy(0.09f), CircleShape)
                                .padding(horizontal = 13.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(icon, null, Modifier.size(17.dp), tint = ink)
                            Text(stringResource(label), style = Typography.labelLarge.copy(lineHeight = 18.sp),
                                color = ink, maxLines = 1, softWrap = false)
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
                    "FEmusic_new_releases" -> stringResource(R.string.home_releases)
                    "FEmusic_charts" -> stringResource(R.string.search_cat_charts)
                    "FEmusic_moods_and_genres" -> stringResource(R.string.home_genres)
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
                        isPlaying = isPlaybackPlaying,
                        onPlayPause = { viewModel.togglePlayPause() },
                        favoriteIds = favoriteIds,
                        onFavorite = { viewModel.toggleFavorite(it) },
                        showSpotlight = selectedGenre == "Semua",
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
                    HomeUiState.Empty -> Column(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp)
                            .padding(bottom = if (currentTrack != null) 80.dp else 0.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(KuroIcons.Record, null, Modifier.size(52.dp), tint = colors.accent)
                        Spacer(Modifier.height(16.dp))
                        Text(
                            if (selectedGenre == "Semua") stringResource(R.string.home_empty)
                            else stringResource(R.string.home_no_songs_genre, activeGenreLabel),
                            style = Typography.titleLarge, color = colors.textPrimary, textAlign = TextAlign.Center
                        )
                        Text(stringResource(R.string.home_empty_hint), style = Typography.bodyMedium,
                            color = colors.textSecondary, textAlign = TextAlign.Center)
                        Spacer(Modifier.height(16.dp))
                        Row {
                            androidx.compose.material3.Button(
                                onClick = {
                                    if (selectedGenre == "Semua") viewModel.refreshHome()
                                    else viewModel.loadGenreTracks(selectedGenre)
                                }
                            ) { Text(stringResource(R.string.action_retry)) }
                            androidx.compose.material3.TextButton(onClick = onOpenSearchTab) {
                                Text(stringResource(R.string.tab_search), color = colors.accent)
                            }
                        }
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
                        imageVector = KuroIcons.History,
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
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Icon(KuroIcons.Wave, null, Modifier.size(30.dp), tint = colors.accent)
            Spacer(Modifier.width(8.dp))
            Text("Kuro", style = Typography.headlineLarge.copy(letterSpacing = (-1).sp),
                color = colors.textPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = onRecentsClick) {
            Icon(KuroIcons.History, stringResource(R.string.home_recently_played), tint = colors.textPrimary)
        }
        IconButton(onClick = onSearchClick) {
            Icon(KuroIcons.Search, stringResource(R.string.tab_search), tint = colors.textPrimary)
        }
        AccountTopButton(account = currentAccount, onClick = onProfileClick)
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

    val profile = stringResource(R.string.home_profile)
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(48.dp)
            .semantics { contentDescription = profile }
            .kuroElasticPress(interaction, pressedScale = 0.92f)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(6.dp)
            .background(if (showPhoto) colors.card else colors.accent, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (showPhoto) {
            AsyncImage(
                model = validatedAvatarUrl,
                contentDescription = null,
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
