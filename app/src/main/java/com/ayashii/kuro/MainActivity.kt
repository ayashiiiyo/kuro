package com.ayashii.kuro

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.update.UpdateInfo
import com.ayashii.kuro.data.update.UpdateManager
import com.ayashii.kuro.ui.components.FullPlayerSheet
import com.ayashii.kuro.ui.components.MiniPlayer
import com.ayashii.kuro.ui.components.UpdateDialog
import com.ayashii.kuro.ui.components.rememberPlaybackProgressRatioState
import com.ayashii.kuro.ui.motion.KuroFlowEngine
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroFlowPagerTransition
import com.ayashii.kuro.ui.motion.KuroMotion as FlowMotion
import com.ayashii.kuro.ui.motion.KuroMotion as ThemeKuroMotion
import com.ayashii.kuro.ui.motion.rememberReduceMotion
import com.ayashii.kuro.ui.navigation.Screen
import com.ayashii.kuro.ui.screens.HomeScreen
import com.ayashii.kuro.ui.screens.LibraryScreen
import com.ayashii.kuro.ui.screens.SearchScreen
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.theme.KuroTheme
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /**
     * AppCompat's per-app locales only reach AppCompatActivity on Android 12 and below.
     * Since Kuro uses ComponentActivity (platform theme), apply the saved language here
     * without accessing applicationContext before attachment.
     */
    override fun attachBaseContext(newBase: Context) {
        val language = try {
            newBase.getSharedPreferences("kuro_settings", Context.MODE_PRIVATE)
                .getString("app_language", "") ?: ""
        } catch (_: Throwable) {
            ""
        }
        if (language.isEmpty()) {
            super.attachBaseContext(newBase)
            return
        }
        val wrappedContext = try {
            val locale = if (language == "in" || language == "id") {
                java.util.Locale("in", "ID")
            } else {
                java.util.Locale(language)
            }
            java.util.Locale.setDefault(locale)
            val configuration = android.content.res.Configuration(newBase.resources.configuration)
            configuration.setLocale(locale)
            newBase.createConfigurationContext(configuration)
        } catch (_: Throwable) {
            newBase
        }
        super.attachBaseContext(wrappedContext)
    }

    private val viewModel: MusicViewModel by viewModels()
    private var lastActivePage: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            } catch (_: Throwable) {}
        }

        if (intent?.getBooleanExtra(EXTRA_EXPAND_PLAYER, false) == true) {
            viewModel.expandPlayer(true)
        }

        setContent {
            val themeMode by viewModel.themeMode.collectAsState()
            KuroTheme(themeMode = themeMode) {
                val isDark = KuroAppTheme.colors.isDark
                SideEffect {
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = !isDark
                    controller.isAppearanceLightNavigationBars = !isDark
                }
                MainAppScreen(viewModel = viewModel, onPageChanged = { lastActivePage = it })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppBackgrounded(lastActivePage)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            runCatching { coil.Coil.imageLoader(this).memoryCache?.clear() }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_EXPAND_PLAYER, false)) {
            viewModel.expandPlayer(true)
        }
    }

    companion object {
        const val EXTRA_EXPAND_PLAYER = "EXTRA_EXPAND_PLAYER"
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalSharedTransitionApi::class)
@Composable
fun MainAppScreen(viewModel: MusicViewModel, onPageChanged: (Int) -> Unit = {}) {
    val navItems = Screen.bottomNavItems
    /* Always lock initial entry to Home (page 0)*/
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { navItems.size })
    LaunchedEffect(pagerState.currentPage) {
        onPageChanged(pagerState.currentPage)
    }
    val coroutineScope = rememberCoroutineScope()

    val currentTrack by viewModel.currentTrack.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()
    val isLoadingTrack by viewModel.isLoadingTrack.collectAsState()
    val isExpanded by viewModel.isPlayerExpanded.collectAsState()
    val isShuffle by viewModel.isShuffle.collectAsState()
    val repeatMode by viewModel.repeatMode.collectAsState()

    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    /* UpdateInfo is not Parcelable, so persist its plain fields across config changes*/
    /* and rebuild the object after restoration.*/
    var savedUpdateVersion by rememberSaveable { mutableStateOf("") }
    var savedUpdateNotes by rememberSaveable { mutableStateOf("") }
    var savedUpdateUrl by rememberSaveable { mutableStateOf("") }
    var savedUpdateApkName by rememberSaveable { mutableStateOf("") }
    var savedUpdateApkSize by rememberSaveable { mutableStateOf(0L) }
    val availableUpdate = if (savedUpdateVersion.isNotBlank()) {
        remember(
            savedUpdateVersion, savedUpdateNotes, savedUpdateUrl,
            savedUpdateApkName, savedUpdateApkSize
        ) {
            UpdateInfo(
                versionName = savedUpdateVersion,
                releaseNotes = savedUpdateNotes,
                downloadUrl = savedUpdateUrl,
                apkFileName = savedUpdateApkName,
                apkSizeBytes = savedUpdateApkSize.takeIf { it > 0L }
            )
        }
    } else null
    var navSwipeOffsetX by remember { mutableFloatStateOf(0f) }

    // The player lives outside Scaffold. Share the navigation dimensions from
    // the first frame so the player never briefly overlaps the tab buttons.
    val tabBarHeight = 68.dp
    val dividerHeight = 1.dp

    /* Sekali di level layar; dipakai navbar (pill/ikon/label) dan
       navigasi tab di bawah. */
    val reduceMotion = rememberReduceMotion()

    val navigateToPage: (Int) -> Unit = { targetPage ->
        val clamped = targetPage.coerceIn(0, navItems.lastIndex)
        if (pagerState.currentPage != clamped) {
            coroutineScope.launch {
                if (reduceMotion) {
                    /* Reduce motion: pindah tab langsung, pill ikut
                       melompat (tidak meluncur). Swipe manual tetap
                       mengikuti jari 1:1, itu manipulasi langsung. */
                    pagerState.scrollToPage(clamped)
                } else {
                    pagerState.animateScrollToPage(
                        page = clamped,
                        animationSpec = KuroFlowEngine.fluidSpring()
                    )
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        /* No per-process session gate: the playback service keeps this
           process alive for days, so gating on it meant reopening the app
           never rechecked. checkForUpdate itself throttles the network
           fetch and returns the cached result between checks. */
        if (savedUpdateVersion.isBlank()) {
            val update = UpdateManager.getInstance(context).checkForUpdate(force = false)
            if (update != null) {
                savedUpdateVersion = update.versionName
                savedUpdateNotes = update.releaseNotes
                savedUpdateUrl = update.downloadUrl
                savedUpdateApkName = update.apkFileName
                savedUpdateApkSize = update.apkSizeBytes ?: 0L
            }
        }
    }

    val colors = KuroAppTheme.colors

    Box(modifier = Modifier.fillMaxSize().background(colors.background)) {
        val activeBrowseDetails by viewModel.activeBrowseDetails.collectAsState()
        /**
         * Declared FIRST inside the root Box so LIFO back dispatch gives every
         * later-composed handler priority: screen-level state (search mode,
         * playlist detail, mood reset), the expanded player and the fullscreen
         * lyrics layer all win before this pager fallback moves to Home.
         */
        BackHandler(enabled = !isExpanded && activeBrowseDetails == null && pagerState.currentPage != 0) {
            navigateToPage(0)
        }
        val navHaptic = LocalHapticFeedback.current
        LaunchedEffect(pagerState) {
            var previousPage = pagerState.currentPage
            snapshotFlow { pagerState.currentPage }.collectLatest { page ->
                if (page != previousPage) {
                    navHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    previousPage = page
                }
            }
        }
        /**
         * Declared after the pager fallback so the expanded-player collapse still
         * beats it, but before the Scaffold content so sheet/screen handlers
         * composed later keep priority.
         */
        BackHandler(enabled = isExpanded) {
            viewModel.expandPlayer(false)
        }
        Scaffold(
            containerColor = colors.background,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.background)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(dividerHeight)
                            .background(colors.border.copy(alpha = 0.5f))
                    )
                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .height(tabBarHeight)
                            .padding(horizontal = KuroSpacing.sm, vertical = 6.dp)
                            .pointerInput(pagerState.currentPage) {
                                detectHorizontalDragGestures(
                                    onDragStart = { navSwipeOffsetX = 0f },
                                    onDragEnd = {
                                        val currentIdx = pagerState.currentPage
                                        if (navSwipeOffsetX < -64f && currentIdx + 1 < navItems.size) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            navigateToPage(currentIdx + 1)
                                        } else if (navSwipeOffsetX > 64f && currentIdx - 1 >= 0) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            navigateToPage(currentIdx - 1)
                                        }
                                        navSwipeOffsetX = 0f
                                    },
                                    onDragCancel = { navSwipeOffsetX = 0f },
                                    onHorizontalDrag = { change, dragAmount ->
                                        navSwipeOffsetX += dragAmount
                                        change.consume()
                                    }
                                )
                            }
                    ) {
                        val density = LocalDensity.current
                        val tabWidthDp = maxWidth / navItems.size
                        val tabWidthPx = with(density) { tabWidthDp.toPx() }
                        val pillColor = colors.accent.copy(alpha = 0.16f)
                        /* ColorOS 17-style Floating Island sliding active pill.
                           Offset pager dibaca hanya di fase layer: sebelumnya
                           livePage dibaca di composition + dikejar
                           animateFloatAsState, jadi seluruh navbar
                           me-recompose per frame selama swipe halaman
                           (audit efisiensi #18). Pill sekarang mengikuti
                           pager 1:1, termasuk animasi animateScrollToPage
                           (spring) saat tab diketuk, jadi pill benar-benar
                           meluncur antar tab tanpa animasi offset terpisah
                           yang bisa desync dari halaman. Stretch tipis
                           (maks +4% lebar) selagi di antara dua tab memberi
                           rasa meluncur; semua di graphicsLayer. */
                        Box(
                            modifier = Modifier
                                .width(tabWidthDp)
                                .height(32.dp)
                                .graphicsLayer {
                                    val offsetFraction =
                                        pagerState.currentPageOffsetFraction
                                    val livePage = (pagerState.currentPage +
                                        offsetFraction)
                                        .coerceIn(0f, (navItems.size - 1).toFloat())
                                    translationX = livePage * tabWidthPx
                                    /* Stretch hanya selagi benar-benar di
                                       antara dua tab: overscroll di tepi
                                       (halaman pertama ditarik ke kanan /
                                       terakhir ke kiri) tidak meregangkan
                                       pill, dan fraksi di-clamp 1 supaya
                                       fling keras tidak melebihi +4%. */
                                    val stretchFraction = when {
                                        pagerState.currentPage == 0 &&
                                            offsetFraction < 0f -> 0f
                                        pagerState.currentPage ==
                                            navItems.lastIndex &&
                                            offsetFraction > 0f -> 0f
                                        else -> kotlin.math.abs(offsetFraction)
                                            .coerceAtMost(1f)
                                    }
                                    scaleX = if (reduceMotion) {
                                        1f
                                    } else {
                                        /* offsetFraction rentangnya ±0.5,
                                           jadi 0.08 = stretch maks +4%. */
                                        1f + stretchFraction * 0.08f
                                    }
                                }
                                .padding(horizontal = ((tabWidthDp - 54.dp) / 2).coerceAtLeast(0.dp))
                                .clip(RoundedCornerShape(16.dp))
                                .background(pillColor)
                        )

                        Row(
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            navItems.forEachIndexed { index, screen ->
                                val isSelected = pagerState.currentPage == index
                                val scaleSpec: AnimationSpec<Float> =
                                    if (reduceMotion) snap() else FlowMotion.fastSpring()
                                val colorSpec: AnimationSpec<Color> =
                                    if (reduceMotion) snap() else FlowMotion.fastEffects()
                                val iconScaleState = animateFloatAsState(
                                    targetValue = if (isSelected && !reduceMotion) 1.08f else 1f,
                                    animationSpec = scaleSpec,
                                    label = "nav_item_scale"
                                )
                                val labelScaleState = animateFloatAsState(
                                    targetValue = if (isSelected && !reduceMotion) 1.04f else 1f,
                                    animationSpec = scaleSpec,
                                    label = "nav_label_scale"
                                )
                                val itemColor by animateColorAsState(
                                    targetValue = if (isSelected) colors.accent else colors.textSecondary,
                                    animationSpec = colorSpec,
                                    label = "nav_item_color"
                                )
                                val interactionSource = remember { MutableInteractionSource() }
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .semantics {
                                            role = Role.Tab
                                            selected = pagerState.currentPage == index
                                        }
                                        .clickable(
                                            interactionSource = interactionSource,
                                            indication = null
                                        ) {
                                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            navigateToPage(index)
                                        },
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        imageVector = if (isSelected) screen.selectedIcon else screen.icon,
                                        contentDescription = null,
                                        tint = itemColor,
                                        modifier = Modifier
                                            .size(23.dp)
                                            .graphicsLayer {
                                                val iconScale = iconScaleState.value
                                                scaleX = iconScale
                                                scaleY = iconScale
                                            }
                                    )
                                    Spacer(modifier = Modifier.height(5.dp))
                                    Text(
                                        text = stringResource(screen.titleRes),
                                        fontSize = 12.sp,
                                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                        color = itemColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.graphicsLayer {
                                            val labelScale = labelScaleState.value
                                            scaleX = labelScale
                                            scaleY = labelScale
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = innerPadding.calculateBottomPadding())
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize()
                ) { page ->
                    val pageOffsetProvider = {
                        (pagerState.currentPage - page) + pagerState.currentPageOffsetFraction
                    }
                    /* pagerMotionBlurTransition drives the artwork/navigation page
                       morph through the KuroMotion facade on every page. */
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .kuroFlowPagerTransition(pageOffsetProvider = pageOffsetProvider)
                            .let { base ->
                                with(ThemeKuroMotion) {
                                    base.pagerMotionBlurTransition(
                                        pageOffsetProvider = pageOffsetProvider
                                    )
                                }
                            }
                    ) {
                        when (page) {
                            0 -> HomeScreen(
                                viewModel = viewModel,
                                onOpenSearchTab = { navigateToPage(1) }
                            )
                            1 -> SearchScreen(
                                viewModel = viewModel,
                                pageOffsetProvider = pageOffsetProvider
                            )
                            else -> LibraryScreen(viewModel = viewModel)
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (currentTrack == null) 22.dp else 96.dp)
                        .align(Alignment.BottomCenter)
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Transparent,
                                (if (currentTrack == null) 1f else 0.32f) to colors.background
                            )
                        )
                )

                /**
                 * Fading scrim anchors the pager content into the background at the
                 * bottom edge; the MiniPlayer itself lives inside the
                 * SharedTransitionLayout hero morph layer below (single instance),
                 * padded above the bottom bar so navigation stays reachable.
                 */
            }
        }

        /**
         * HERO MORPH: MiniPlayer and FullPlayerSheet live in ONE continuous
         * SharedTransitionLayout + AnimatedContent transition (Compose 1.7
         * ExperimentalSharedTransitionApi). Both surfaces register sharedBounds
         * ("player-surface") and the artwork registers sharedElement
         * ("art-<id>"), so expanding/collapsing animates as a single morph
         * instead of two independent enter/exit animations.
         * FullPlayerSheet is a custom in-composition sheet (not ModalBottomSheet
         * and not a Dialog), which keeps it a legal shared-element host.
         * Exactly ONE MiniPlayerContainer instance composes here (collapsed
         * branch); the former Scaffold-layer duplicate was removed.
         */
        SharedTransitionLayout(modifier = Modifier.fillMaxSize()) {
            AnimatedContent(
                targetState = isExpanded,
                transitionSpec = {
                    /* Reduce motion: tanpa morph/fade/scale sama sekali;
                       scope shared-transition di bawah juga dinull-kan
                       supaya sharedBounds/sharedElement tidak menganimasi
                       bounds artwork/surface di belakang transisi None. */
                    if (reduceMotion) {
                        EnterTransition.None togetherWith ExitTransition.None
                    } else {
                    (fadeIn(animationSpec = tween(220, easing = FlowMotion.emphasized)) +
                        scaleIn(
                            initialScale = 0.94f,
                            animationSpec = FlowMotion.spatialSpring(),
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                                pivotFractionX = 0.5f,
                                pivotFractionY = 1f
                            )
                        ))
                        .togetherWith(
                            fadeOut(animationSpec = tween(160, easing = FlowMotion.emphasized)) +
                                scaleOut(
                                    targetScale = 0.96f,
                                    animationSpec = FlowMotion.spatialSpring(),
                                    transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                                        pivotFractionX = 0.5f,
                                        pivotFractionY = 1f
                                    )
                                )
                        )
                    }
                },
                label = "player_hero_morph"
            ) { expanded ->
                if (expanded) {
                    currentTrack?.let { track ->
                        FullPlayerSheet(
                            track = track,
                            viewModel = viewModel,
                            isPlaying = isPlaying,
                            isLoading = isLoadingTrack,
                            isShuffle = isShuffle,
                            repeatMode = repeatMode,
                            sharedTransitionScope =
                                if (reduceMotion) null else this@SharedTransitionLayout,
                            animatedVisibilityScope =
                                if (reduceMotion) null else this@AnimatedContent,
                            onPlayPauseClick = { viewModel.togglePlayPause() },
                            onSkipNextClick = { viewModel.skipNext() },
                            onSkipPreviousClick = { viewModel.skipPrevious() },
                            onShuffleClick = { viewModel.toggleShuffle() },
                            onRepeatClick = { viewModel.toggleRepeat() },
                            onFavoriteClick = { viewModel.toggleFavorite(track) },
                            onDislikeClick = { viewModel.dislikeAndSkip(track) },
                            onDismiss = { viewModel.expandPlayer(false) }
                        )
                    }
                } else {
                    /**
                     * Collapsed branch: host Box carries the bottom bar height as
                     * bottom padding so the single MiniPlayer instance sits ABOVE
                     * the navigation bar instead of covering it (the Scaffold
                     * content already pads its own pager, so this host is the one
                     * place the inset must be re-applied for the hero layer).
                     */
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .navigationBarsPadding()
                            .padding(bottom = tabBarHeight + dividerHeight),
                        contentAlignment = Alignment.BottomCenter
                    ) {
                        AnimatedVisibility(
                            visible = currentTrack != null,
                            /* Reduce motion: MiniPlayer muncul/hilang
                               langsung, tanpa slide-in/out. */
                            enter = if (reduceMotion) {
                                EnterTransition.None
                            } else {
                                slideInVertically(
                                    animationSpec = KuroFlowEngine.fluidSpring(),
                                    initialOffsetY = { it }
                                ) + fadeIn(tween(200, easing = KuroFlowEngine.EmphasizedDecelerate))
                            },
                            exit = if (reduceMotion) {
                                ExitTransition.None
                            } else {
                                slideOutVertically(
                                    animationSpec = KuroFlowEngine.snappySpring(),
                                    targetOffsetY = { it }
                                ) + fadeOut(tween(150, easing = KuroFlowEngine.EmphasizedAccelerate))
                            }
                        ) {
                            currentTrack?.let { activeTrack ->
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                ) {
                                    MiniPlayerContainer(
                                        viewModel = viewModel,
                                        track = activeTrack,
                                        isPlaying = isPlaying,
                                        isLoading = isLoadingTrack,
                                        sharedTransitionScope =
                                            if (reduceMotion) null
                                            else this@SharedTransitionLayout,
                                        animatedVisibilityScope =
                                            if (reduceMotion) null
                                            else this@AnimatedContent
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        /**
         * Declared after Scaffold and HorizontalPager so LIFO BackHandler dispatch
         * always collapses FullPlayerSheet before any child screen intercepts Back.
         */
        var hadNonNullTrack by remember { mutableStateOf(false) }
        LaunchedEffect(isExpanded, currentTrack) {
            if (currentTrack != null) {
                hadNonNullTrack = true
            } else if (isExpanded && hadNonNullTrack) {
                viewModel.expandPlayer(false)
            }
        }

        /**
         * Back while the player sheet is expanded is handled by FullPlayerSheet's own
         * BackHandlers (composed inside the AnimatedVisibility above). Keeping a
         * competing enabled BackHandler here would win the LIFO dispatch and swallow
         * Back meant for the fullscreen lyrics layer.
         */

        availableUpdate?.let { updateInfo ->
            UpdateDialog(
                updateInfo = updateInfo,
                onDownloadClick = {
                    /* Keep the dialog (and its saved state) alive so it
                       can show download progress; dismiss clears it. */
                    UpdateManager.getInstance(context).startDownloadAndInstall(updateInfo)
                },
                onDismiss = {
                    UpdateManager.getInstance(context).markUpdateDismissed(updateInfo.versionName)
                    savedUpdateVersion = ""
                    savedUpdateNotes = ""
                    savedUpdateUrl = ""
                    savedUpdateApkName = ""
                    savedUpdateApkSize = 0L
                }
            )
        }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun MiniPlayerContainer(
    viewModel: MusicViewModel,
    track: Track,
    isPlaying: Boolean,
    isLoading: Boolean,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    modifier: Modifier = Modifier
) {
    /* Progress ratio stays a State end to end and is read only in the
       MiniPlayer progress bar's drawBehind: the playback tick invalidates
       that draw, never this container or the hero morph surface. */
    val progressState = rememberPlaybackProgressRatioState(viewModel)
    MiniPlayer(
        track = track,
        isPlaying = isPlaying,
        isLoading = isLoading,
        progressState = progressState,
        onPlayPauseClick = { viewModel.togglePlayPause() },
        onSkipNextClick = { viewModel.skipNext() },
        onSkipPreviousClick = { viewModel.skipPrevious() },
        onFavoriteClick = { viewModel.toggleFavorite(track) },
        onAudioOutputClick = { viewModel.openAudioOutputSettings() },
        onSwipeDown = {
            if (isPlaying) {
                viewModel.togglePlayPause()
            }
        },
        onClick = { viewModel.expandPlayer(true) },
        sharedTransitionScope = sharedTransitionScope,
        animatedVisibilityScope = animatedVisibilityScope,
        modifier = modifier
    )
}
