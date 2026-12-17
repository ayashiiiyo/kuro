package com.ayashii.kuro.ui.screens

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroElasticPress
import com.ayashii.kuro.ui.motion.KuroMotion as MotionTokens
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.KuroIcons
import com.ayashii.kuro.ui.theme.KuroRadius
import com.ayashii.kuro.ui.theme.KuroSpacing
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.artworkUrl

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
    columns: Int,
    tracks: List<Track>,
    currentTrackId: String?,
    onTrackClick: (Track) -> Unit,
    onLongClick: (Track) -> Unit
) {
    val colors = KuroAppTheme.colors
    val shape = RoundedCornerShape(15.dp)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        tracks.chunked(columns).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { track ->
                    val active = track.id == currentTrackId
                    val surface = colors.card
                    Row(
                        modifier = Modifier.weight(1f)
                            .clip(shape)
                            .background(if (active) lerp(surface, colors.accent, 0.09f) else surface)
                            .border(1.dp, if (active) colors.accent.copy(0.52f)
                                else colors.textPrimary.copy(0.06f), shape)
                            .combinedClickable(onClick = { onTrackClick(track) }, onLongClick = { onLongClick(track) })
                            .heightIn(min = 60.dp)
                            .padding(start = 6.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(Modifier.size(44.dp)
                            .clip(if (track.isArtistProfile) CircleShape else RoundedCornerShape(10.dp))
                            .background(colors.border), contentAlignment = Alignment.Center) {
                            Icon(KuroIcons.Record, null, tint = colors.textSecondary)
                            AsyncImage(model = track.artworkUrl(ArtworkBucket.SMALL),
                                contentDescription = null, contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize())
                            if (active) {
                                Box(Modifier.fillMaxSize().background(PureBlack.copy(0.55f)))
                                Icon(KuroIcons.Wave, stringResource(R.string.player_now_playing),
                                    Modifier.size(21.dp), tint = PureWhite)
                            }
                        }
                        Spacer(Modifier.width(9.dp))
                        Column(Modifier.weight(1f)) {
                            Text(track.title, style = Typography.labelLarge.copy(lineHeight = 18.sp,
                                fontWeight = FontWeight.SemiBold), color = if (active) colors.accent else colors.textPrimary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (track.artist.isNotBlank()) {
                                Spacer(Modifier.height(2.dp))
                                Text(track.artist, style = Typography.bodySmall.copy(lineHeight = 16.sp),
                                    color = colors.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                if (pair.size < columns) Spacer(Modifier.weight(1f))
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
                        imageVector = KuroIcons.Wave,
                        contentDescription = stringResource(R.string.player_now_playing),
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
            text = stringResource(R.string.home_explore),
            style = Typography.headlineSmall.copy(fontSize = 20.sp, fontWeight = FontWeight.SemiBold),
            color = colors.textPrimary
        )
        Spacer(modifier = Modifier.height(KuroSpacing.sm))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(KuroSpacing.sm)
        ) {
            val tiles = listOf(
                Triple(KuroIcons.Record, stringResource(R.string.home_releases), "FEmusic_new_releases"),
                Triple(KuroIcons.Chart, stringResource(R.string.search_cat_charts), "FEmusic_charts"),
                Triple(KuroIcons.Grid, stringResource(R.string.home_genres), "FEmusic_moods_and_genres")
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
                        imageVector = KuroIcons.Wave,
                        contentDescription = stringResource(R.string.player_now_playing),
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
                        imageVector = KuroIcons.Play,
                        contentDescription = stringResource(R.string.search_action_play),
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
            .padding(vertical = 6.dp),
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
                        imageVector = KuroIcons.Wave,
                        contentDescription = stringResource(R.string.player_now_playing),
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
                color = colors.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (track.durationSeconds > 0) {
            Text(track.formattedDuration, style = Typography.bodySmall, color = colors.textSecondary,
                modifier = Modifier.padding(start = 8.dp))
        }
        IconButton(
            onClick = onMoreClick,
            modifier = Modifier.size(KuroSpacing.huge)
        ) {
            Icon(
                imageVector = KuroIcons.More,
                contentDescription = stringResource(R.string.action_more),
                tint = colors.textSecondary,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}
