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
import androidx.compose.ui.platform.LocalConfiguration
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
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.dominantGradientBackground
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel

private fun formatMixBadgeLabel(artist: String): String {
    val clean = artist.trim().ifBlank { "Kuro" }
    val primary = clean.split(",", "&", " feat.", " ft.", " x ", " X ", "•")
        .firstOrNull()?.trim().orEmpty().ifBlank { clean }
    return if (primary.length <= 16) {
        "$primary Mix"
    } else {
        val cutAtSpace = primary.take(15).substringBeforeLast(' ', "")
        val base = if (cutAtSpace.length >= 4) cutAtSpace else primary.take(14).trim()
        "$base Mix"
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun SpeedDialGridPage(
    tracks: List<Track>,
    currentTrackId: String?,
    onTrackClick: (Track) -> Unit,
    onLongClick: (Track) -> Unit
) {
    val colors = KuroAppTheme.colors
    val rows = tracks.chunked(2)

    /* Lebar halaman = lebar layar - padding tepi 16dp x2. Tidak boleh
       fillMaxWidth: di dalam LazyRow constraint lebarnya tak terbatas,
       tile jadi melebar keluar layar dan section terlihat kosong. */
    val pageWidth = (LocalConfiguration.current.screenWidthDp - 32).dp
    Column(
        modifier = Modifier.width(pageWidth),
        verticalArrangement = Arrangement.spacedBy(KuroSpacing.sm)
    ) {
        rows.forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(KuroSpacing.sm)
            ) {
                rowItems.forEach { track ->
                    val isPlaying = currentTrackId == track.id
                    val tileShape = RoundedCornerShape(KuroRadius.xl)
                    val tileInteraction = remember { MutableInteractionSource() }
                    /* Warna dominan artwork digelapkan ke card: tile terasa
                       menyatu dengan artwork, bukan kotak ditempel di atas abu.
                       State-nya hanya dibaca di leaf background tile (fase
                       draw) dan ekstraksinya memakai varian SMALL yang sama
                       dengan gambar tile, ter-dedupe + terbatas konkurensinya
                       di DynamicThemeHelper (audit efisiensi #2). */
                    val dominantState = rememberDynamicDominantColor(
                        imageUrl = track.artworkUrl(ArtworkBucket.SMALL),
                        defaultColor = colors.card
                    )

                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(KuroSpacing.giant)
                            .clip(tileShape)
                            .dominantGradientBackground(dominantState) { dominant ->
                                Brush.horizontalGradient(
                                    listOf(lerp(dominant, colors.card, 0.55f), colors.card)
                                )
                            }
                            .border(
                                width = 1.dp,
                                color = colors.border.copy(alpha = 0.35f),
                                shape = tileShape
                            )
                            .combinedClickable(
                                interactionSource = tileInteraction,
                                indication = null,
                                onClick = { onTrackClick(track) },
                                onLongClick = { onLongClick(track) }
                            )
                    ) {
                        Row(
                            modifier = Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            /* Artwork full-bleed menempel tepi kiri, tanpa inset;
                               sudut kirinya mengikuti radius tile lewat clip. */
                            Box(
                                modifier = Modifier
                                    .size(KuroSpacing.giant)
                                    .background(colors.surface)
                            ) {
                                AsyncImage(
                                    model = ArtworkUrls.sanitizedArtworkUrl(track.artworkUrl(ArtworkBucket.SMALL)),
                                    contentDescription = track.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                                /* Tepi kanan artwork memudar ke warna tile. */
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .dominantGradientBackground(dominantState) { dominant ->
                                            Brush.horizontalGradient(
                                                0.55f to Color.Transparent,
                                                1.0f to lerp(dominant, colors.card, 0.55f)
                                            )
                                        }
                                )
                                if (isPlaying) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(PureBlack.copy(alpha = 0.52f)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.PlayArrow,
                                            contentDescription = "Playing",
                                            tint = PureWhite,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = KuroSpacing.md),
                                verticalArrangement = Arrangement.Center
                            ) {
                                Text(
                                    text = track.title,
                                    style = Typography.labelLarge.copy(
                                        fontWeight = FontWeight.SemiBold,
                                        fontSize = 14.sp,
                                        lineHeight = 18.sp
                                    ),
                                    color = colors.textPrimary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (track.artist.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(KuroSpacing.xxs))
                                    Text(
                                        text = track.artist,
                                        style = Typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
                                        color = colors.textSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }

                            if (track.isCollection || track.isArtistProfile) {
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = colors.textMuted,
                                    modifier = Modifier
                                        .padding(end = KuroSpacing.sm)
                                        .size(16.dp)
                                )
                            }
                        }

                        /* Signature: hairline putih tipis penanda yang berbunyi. */
                        if (isPlaying) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .height(2.dp)
                                    .background(colors.accent)
                            )
                        }
                    }
                }

                repeat((2 - rowItems.size).coerceAtLeast(0)) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WideVideoMusicCard(
    track: Track,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val cardInteraction = remember { MutableInteractionSource() }
    Column(
        modifier = Modifier
            .width(232.dp)
            .kuroElasticPress(cardInteraction, pressedScale = 0.96f)
            .combinedClickable(
                interactionSource = cardInteraction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(130.dp)
                .clip(RoundedCornerShape(KuroRadius.xl))
                .background(colors.card)
                .border(1.dp, colors.border.copy(alpha = 0.35f), RoundedCornerShape(KuroRadius.xl))
        ) {
            AsyncImage(
                model = ArtworkUrls.sanitizedArtworkUrl(track.artworkUrl(ArtworkBucket.LARGE)),
                contentDescription = track.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (isPlaying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PureBlack.copy(alpha = 0.52f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_kuro_play),
                        contentDescription = "Playing",
                        tint = PureWhite,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = track.title,
            style = Typography.bodyMedium.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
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

@Composable
internal fun HomeExploreQuickRow(
    onSelectGenre: (String) -> Unit
) {
    val colors = KuroAppTheme.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 24.dp)
    ) {
        Text(
            text = "Explore",
            style = Typography.headlineSmall.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
            color = colors.textPrimary
        )
        Spacer(modifier = Modifier.height(KuroSpacing.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(KuroSpacing.sm)
        ) {
            val tiles = listOf(
                Triple(Icons.Outlined.NewReleases, "New releases", "FEmusic_new_releases"),
                Triple(Icons.Outlined.TrendingUp, "Charts", "FEmusic_charts"),
                Triple(Icons.Outlined.Mood, "Moods & genres", "FEmusic_moods_and_genres")
            )
            val haptic = LocalHapticFeedback.current
            tiles.forEach { (icon, label, targetBrowseId) ->
                val tileInteraction = remember { MutableInteractionSource() }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .kuroElasticPress(tileInteraction, pressedScale = 0.95f)
                        .clip(RoundedCornerShape(KuroRadius.xl))
                        .background(colors.card)
                        .border(1.dp, colors.border.copy(alpha = 0.5f), RoundedCornerShape(KuroRadius.xl))
                        .clickable(interactionSource = tileInteraction, indication = null) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectGenre(targetBrowseId)
                        }
                        .padding(horizontal = KuroSpacing.md, vertical = KuroSpacing.md),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = label,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = label,
                        style = Typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = colors.textPrimary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun YtmMusicCard(
    track: Track,
    isPlaying: Boolean,
    onClick: () -> Unit,
    onPlayBadgeClick: (() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val colors = KuroAppTheme.colors
    val isArtist = track.isArtistProfile
    val shape = if (isArtist) CircleShape else RoundedCornerShape(KuroRadius.xl)

    val cardInteraction = remember { MutableInteractionSource() }
    Column(
        modifier = modifier
            .width(144.dp)
            .kuroElasticPress(cardInteraction, pressedScale = 0.95f)
            .combinedClickable(
                interactionSource = cardInteraction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            ),
        horizontalAlignment = if (isArtist) Alignment.CenterHorizontally else Alignment.Start
    ) {
        Box(
            modifier = Modifier
                .size(144.dp)
                .clip(shape)
                .background(colors.card)
                .border(1.dp, colors.border.copy(alpha = 0.35f), shape)
        ) {
            AsyncImage(
                model = ArtworkUrls.sanitizedArtworkUrl(track.artworkUrl(ArtworkBucket.MEDIUM)),
                contentDescription = track.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )

            val overlayAlpha by animateFloatAsState(
                targetValue = if (isPlaying) 1f else 0f,
                animationSpec = MotionTokens.fastEffects(),
                label = "card_playing_alpha"
            )
            val overlayScale by animateFloatAsState(
                targetValue = if (isPlaying) 1f else 0.9f,
                animationSpec = MotionTokens.fastSpring(),
                label = "card_playing_scale"
            )
            if (overlayAlpha > 0.001f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            alpha = overlayAlpha
                            scaleX = overlayScale
                            scaleY = overlayScale
                        }
                        .background(PureBlack.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_kuro_play),
                        contentDescription = "Playing",
                        tint = PureWhite,
                        modifier = Modifier.size(32.dp)
                    )
                }
            }
            if (!isPlaying && track.isCollection && onPlayBadgeClick != null) {
                val badgeInteraction = remember { MutableInteractionSource() }
                val badgeHaptic = LocalHapticFeedback.current
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.55f to Color.Transparent,
                                1.0f to PureBlack.copy(alpha = 0.55f)
                            )
                        )
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(PureBlack.copy(alpha = 0.65f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_notification),
                        contentDescription = null,
                        tint = PureWhite,
                        modifier = Modifier.size(13.dp)
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(32.dp)
                        .kuroElasticPress(badgeInteraction, pressedScale = 0.85f)
                        .clip(CircleShape)
                        .background(PureBlack.copy(alpha = 0.78f))
                        .border(0.8.dp, PureWhite.copy(alpha = 0.25f), CircleShape)
                        .clickable(interactionSource = badgeInteraction, indication = null) {
                            badgeHaptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onPlayBadgeClick()
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = "Play Mix",
                        tint = PureWhite,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = track.title,
            style = Typography.bodyMedium.copy(fontSize = 14.sp),
            fontWeight = FontWeight.SemiBold,
            color = colors.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (isArtist) TextAlign.Center else TextAlign.Start
        )

        Spacer(modifier = Modifier.height(2.dp))

        Text(
            text = track.artist.ifBlank { formatMixBadgeLabel(track.title) },
            style = Typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
            fontWeight = FontWeight.Normal,
            color = colors.textMuted,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = if (isArtist) TextAlign.Center else TextAlign.Start
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HomeCompactTrackRow(
    track: Track,
    isPlaying: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onMoreClick: () -> Unit,
    onPlayNext: (() -> Unit)? = null,
    onAddQueue: (() -> Unit)? = null
) {
    val colors = KuroAppTheme.colors
    val rowInteraction = remember { MutableInteractionSource() }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .kuroElasticPress(rowInteraction, pressedScale = 0.97f)
            .combinedClickable(
                interactionSource = rowInteraction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick
            )
            .padding(vertical = KuroSpacing.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(KuroSpacing.huge)
                .clip(RoundedCornerShape(KuroRadius.lg))
                .background(colors.card)
                .border(1.dp, colors.border.copy(alpha = 0.35f), RoundedCornerShape(KuroRadius.lg)),
            contentAlignment = Alignment.Center
        ) {
            AsyncImage(
                model = ArtworkUrls.sanitizedArtworkUrl(track.artworkUrl(ArtworkBucket.SMALL)),
                contentDescription = track.title,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            if (isPlaying) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(PureBlack.copy(alpha = 0.55f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_kuro_play),
                        contentDescription = "Playing",
                        tint = PureWhite,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
        Spacer(modifier = Modifier.width(KuroSpacing.md))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                style = Typography.titleSmall.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold),
                color = if (isPlaying) colors.accent else colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = track.artist,
                style = Typography.bodySmall.copy(fontSize = 12.sp),
                color = colors.textMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(
            onClick = onMoreClick,
            modifier = Modifier.size(KuroSpacing.huge)
        ) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = "Options",
                tint = colors.textMuted,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
