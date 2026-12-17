package com.ayashii.kuro.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroIcons
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.artworkUrl

@Composable
internal fun HomeSpotlight(
    track: Track,
    playing: Boolean,
    liked: Boolean,
    onFavorite: () -> Unit,
    onPlay: () -> Unit
) {
    val colors = KuroAppTheme.colors
    val ink = colors.textPrimary
    val panel = if (colors.isDark) {
        listOf(Color(0xFF191919), Color(0xFF282828), Color(0xFF656565))
    } else {
        listOf(Color(0xFFF6F6F6), Color(0xFFEAEAEA), Color(0xFFBDBDBD))
    }
    val shape = RoundedCornerShape(24.dp)
    BoxWithConstraints(
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Brush.linearGradient(panel))
            .border(1.dp, ink.copy(alpha = 0.1f), shape)
    ) {
        val narrow = maxWidth < 320.dp || LocalDensity.current.fontScale > 1.15f
        val disc = (maxWidth * 0.55f).coerceAtMost(220.dp)
        val inset = if (narrow) 16.dp else 20.dp
        val reserve = disc * if (narrow) 0.57f else 0.73f
        Box(Modifier.matchParentSize()) {
            VinylArtwork(track, Modifier.align(Alignment.CenterEnd)
                .offset(x = disc - reserve).requiredSize(disc))
        }
        Column(Modifier.fillMaxWidth().padding(start = inset, end = reserve + 4.dp, top = 17.dp, bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(KuroIcons.Spark, null, tint = ink, modifier = Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.home_picks_for_you), color = ink,
                    style = Typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(10.dp))
            Text(track.title, color = ink, style = Typography.headlineMedium.copy(
                fontSize = if (narrow) 21.sp else 26.sp, lineHeight = if (narrow) 24.sp else 29.sp,
                fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp
            ), maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(track.artist, color = ink.copy(0.78f), style = Typography.bodyMedium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(onClick = onPlay, shape = CircleShape, color = ink, contentColor = colors.background,
                    modifier = Modifier.widthIn(max = 140.dp).weight(1f, fill = false)) {
                    Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        Icon(if (playing) KuroIcons.Pause else KuroIcons.Play, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(if (playing) R.string.widget_pause else R.string.search_action_play), style = Typography.labelLarge,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                IconButton(onClick = onFavorite) {
                    Icon(if (liked) KuroIcons.Liked else KuroIcons.Heart,
                        stringResource(if (liked) R.string.widget_unfavorite else R.string.home_add_favorite),
                        Modifier.size(22.dp), tint = ink)
                }
            }
        }
    }
}

@Composable
private fun VinylArtwork(track: Track, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val radius = size.minDimension / 2f
            val black = Color(0xFF080808)
            val sheen = Color(0xFF494949)
            drawCircle(Brush.sweepGradient(listOf(black, sheen, black, black, sheen, black, black)))
            drawCircle(Color.White.copy(0.22f), radius, style = Stroke(1.dp.toPx()))
            repeat(14) {
                drawCircle(Color.White.copy(alpha = if (it % 4 == 0) 0.17f else 0.09f),
                    radius * (0.62f + it * 0.027f), style = Stroke(0.55.dp.toPx()))
            }
            drawCircle(Color.Black.copy(0.72f), radius * 0.605f)
            drawCircle(Color(0xFF969696), radius * 0.57f)
            drawCircle(Color.Black.copy(0.18f), radius * 0.47f, style = Stroke(1.dp.toPx()))
        }
        AsyncImage(model = track.artworkUrl(ArtworkBucket.MEDIUM), contentDescription = null,
            modifier = Modifier.fillMaxSize(0.57f).clip(CircleShape), contentScale = ContentScale.Crop)
        Box(Modifier.size(10.dp).background(Color.Black.copy(0.8f), CircleShape)
            .padding(2.dp).background(Color(0xFFEAEAEA), CircleShape))
    }
}
