package com.ayashii.kuro.ui.components

import android.content.Context
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.PlaylistBrowseDetails
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.offline.OfflineMusicManager
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.PureBlack
import com.ayashii.kuro.ui.theme.PureWhite
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.dominantGradientBackground
import com.ayashii.kuro.ui.theme.rememberDynamicDominantColor
import com.ayashii.kuro.viewmodel.MusicViewModel

/* Share text/URL are built only from validated ids: a remote title or id
   must not inject newlines, extra links, or query parameters into the
   message sent under the user's identity. */
private val SHARE_PLAYLIST_ID_REGEX = Regex("^[A-Za-z0-9_-]{2,128}$")
private val SHARE_VIDEO_ID_REGEX = Regex("^[A-Za-z0-9_-]{6,20}$")

private fun playlistShareUrl(details: PlaylistBrowseDetails): String? {
    val shareId = details.playlistId
        ?: details.browseId?.takeIf { it.startsWith("VL") }?.removePrefix("VL")
    if (!shareId.isNullOrBlank() && SHARE_PLAYLIST_ID_REGEX.matches(shareId)) {
        return "https://music.youtube.com/playlist?list=$shareId"
    }
    val firstTrackId = details.tracks.firstOrNull()?.id
    return firstTrackId?.takeIf { SHARE_VIDEO_ID_REGEX.matches(it) }
        ?.let { "https://www.youtube.com/watch?v=$it" }
}

/* The sheet ellipsizes the remote title, so anything past the visible part
   must not ride along in shared text: cap it short, strip embedded links
   (scheme, www., or bare domain), and remove bidi/control/zero-width
   characters that could disguise the real content (audit run-2 #57).
   Only the shared text is sanitized; the displayed title is untouched. */
private const val MAX_SHARE_TITLE_LENGTH = 100

private val SHARE_EMBEDDED_LINK_REGEX = Regex(
    """(?i)(?:\b(?:https?|ftp)://\S+|\bmailto:\S+|\bwww\.\S+""" +
        """|\b(?:[a-z0-9-]+\.)+(?:com|net|org|io|co|me|ly|gg|xyz|top|info|site|online|click|link|app|dev|id|tv|cc|biz|pro|vip|live|store|tech|club|work|life|world|today|zip|mov|be|gl|sh|to|ru|cn|tk|ml|ga|cf|gq|pw|ws|social|media|chat|video|music|tube|stream|download|free|win|lol|ninja|rocks)(?:/\S*)?)"""
)

private fun sanitizeShareTitle(rawTitle: String): String {
    val withoutControls = buildString(rawTitle.length) {
        for (ch in rawTitle) {
            when {
                ch == '\n' || ch == '\r' || ch == '\t' -> append(' ')
                ch.isISOControl() ||
                    ch in '\u200B'..'\u200F' ||
                    ch in '\u202A'..'\u202E' ||
                    ch in '\u2060'..'\u2069' ||
                    ch == '\u061C' ||
                    ch == '\uFEFF' -> Unit
                else -> append(ch)
            }
        }
    }
    val withoutLinks = SHARE_EMBEDDED_LINK_REGEX.replace(withoutControls, " ")
    val collapsed = withoutLinks.replace(Regex("\\s+"), " ").trim()
    var capped = collapsed.take(MAX_SHARE_TITLE_LENGTH).trim()
    if (capped.lastOrNull()?.isHighSurrogate() == true) {
        capped = capped.dropLast(1).trim()
    }
    return capped.ifBlank { "Playlist" }
}

private fun sharePlaylist(context: Context, details: PlaylistBrowseDetails) {
    val shareUrl = playlistShareUrl(details) ?: return
    val safeTitle = sanitizeShareTitle(details.title)
    runCatching {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            putExtra(Intent.EXTRA_TEXT, "$safeTitle - $shareUrl")
            type = "text/plain"
        }
        val chooser = Intent.createChooser(sendIntent, safeTitle).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PlaylistDetailSheet(
    details: PlaylistBrowseDetails,
    isLoading: Boolean,
    currentTrackId: String?,
    viewModel: MusicViewModel,
    onDismiss: () -> Unit,
    onTrackMoreClick: (Track) -> Unit
) {
    val colors = KuroAppTheme.colors
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    /* Keyed by a stable identity, not the display title: two different mixes can
       share a title and would otherwise inherit each other's saved/downloaded
       check state. */
    val detailsKey = details.browseId ?: details.playlistId ?: details.title
    var isSavedToLibrary by remember(detailsKey) { mutableStateOf(false) }
    var isBatchDownloading by remember(detailsKey) { mutableStateOf(false) }
    val downloadProgressState = viewModel.downloadProgress.collectAsState()
    val downloadErrorsState = viewModel.downloadErrors.collectAsState()

    BackHandler {
        onDismiss()
    }

    /* Playlist hero artwork is remote-supplied like track thumbnails.
       Bucket LARGE untuk hero 196dp; URL mentah dari server bisa jauh
       lebih besar dari itu (audit efisiensi #17). */
    val heroThumb = ArtworkUrls.sanitizedArtworkUrl(details.thumbnailUrl)
        .artworkUrl(ArtworkBucket.LARGE)
        ?: details.tracks.firstOrNull()?.artworkUrl(ArtworkBucket.LARGE).orEmpty()
    /* The batch check mark is tied to live progress: it clears as soon as none
       of the queued tracks (nor any rejected one) are still pending, so a stuck
       tick can never outlive the download it represents. */
    LaunchedEffect(detailsKey, isBatchDownloading) {
        if (isBatchDownloading) {
            val watchedIds = details.tracks.take(25).map { it.id }
            snapshotFlow {
                val progress = downloadProgressState.value
                val errors = downloadErrorsState.value
                watchedIds.none { id -> progress.containsKey(id) || errors.containsKey(id) }
            }.collect { allSettled ->
                if (allSettled) isBatchDownloading = false
            }
        }
    }
    /* State warna dominan hanya dibaca di leaf background (fase draw),
       bukan di composition sheet (audit efisiensi #2). */
    val dominantState = rememberDynamicDominantColor(heroThumb, colors.card)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .dominantGradientBackground(dominantState) { dominant ->
                val topGlow = androidx.compose.ui.graphics.lerp(
                    colors.background,
                    dominant,
                    if (colors.isDark) 0.34f else 0.16f
                )
                Brush.verticalGradient(
                    0.0f to topGlow,
                    0.38f to colors.background,
                    1.0f to colors.background
                )
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.ArrowBack,
                        contentDescription = "Back",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Text(
                    text = details.title,
                    style = Typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 8.dp)
                )

                IconButton(
                    onClick = { sharePlaylist(context, details) },
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Share,
                        contentDescription = "Share",
                        tint = colors.textPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 140.dp)
            ) {
                item(key = "playlist_detail_hero") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(196.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(colors.card)
                                .border(1.dp, colors.border.copy(alpha = 0.5f), RoundedCornerShape(16.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (heroThumb.isNotBlank()) {
                                AsyncImage(
                                    model = heroThumb,
                                    contentDescription = details.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = details.title,
                            style = Typography.headlineMedium,
                            color = colors.textPrimary,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )

                        Spacer(modifier = Modifier.height(6.dp))

                        val metaText = buildString {
                            if (details.subtitle.isNotBlank()) {
                                append(details.subtitle)
                            }
                            if (details.tracks.isNotEmpty()) {
                                if (isNotEmpty()) append(" • ")
                                append(stringResource(R.string.common_song_count, details.tracks.size))
                            }
                        }
                        if (metaText.isNotBlank()) {
                            Text(
                                text = metaText,
                                style = Typography.bodySmall.copy(fontSize = 12.sp),
                                color = colors.textMuted,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (details.description.isNotBlank()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = details.description,
                                style = Typography.bodySmall.copy(fontSize = 12.sp),
                                color = colors.textSecondary,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.height(18.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .alpha(if (details.tracks.isEmpty()) 0.4f else 1f),
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(colors.card)
                                    .border(1.dp, colors.border, CircleShape)
                                    .clickable(enabled = details.tracks.isNotEmpty()) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        isBatchDownloading = true
                                        /* Batch entry point, not 25 single
                                           downloads: OfflineMusicManager gates
                                           resolve + transfer behind a
                                           Semaphore(2) so the batch does not
                                           compete with playback (efficiency
                                           audit #6). Queued tracks keep their
                                           progress entry, which the batch
                                           check above watches. */
                                        OfflineMusicManager.getInstance(context)
                                            .downloadTracks(details.tracks.take(25))
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isBatchDownloading) Icons.Default.Check else Icons.Outlined.Download,
                                    contentDescription = "Download Mix",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(if (isSavedToLibrary) colors.accent else colors.card)
                                    .border(1.dp, colors.border, CircleShape)
                                    .clickable(enabled = details.tracks.isNotEmpty() && !isSavedToLibrary) {
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        viewModel.saveBrowseDetailsAsPlaylist(details)
                                        isSavedToLibrary = true
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isSavedToLibrary) Icons.Default.Check else Icons.Outlined.LibraryAdd,
                                    contentDescription = "Save to Library",
                                    tint = if (isSavedToLibrary) colors.background else colors.textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(colors.accent)
                                    .clickable(enabled = details.tracks.isNotEmpty()) {
                                        if (details.tracks.isNotEmpty()) {
                                            val playable = details.tracks.filter { !it.isCollection && !it.isArtistProfile }
                                            val listToPlay = playable.ifEmpty { details.tracks }
                                            viewModel.playTrack(listToPlay.first(), listToPlay)
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PlayArrow,
                                    contentDescription = "Play",
                                    tint = colors.background,
                                    modifier = Modifier.size(34.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(colors.card)
                                    .border(1.dp, colors.border, CircleShape)
                                    .clickable(enabled = details.tracks.isNotEmpty()) {
                                        val playable = details.tracks.filter { !it.isCollection && !it.isArtistProfile }
                                        val listToShuffle = playable.ifEmpty { details.tracks }
                                        if (listToShuffle.isNotEmpty()) {
                                            val shuffled = listToShuffle.shuffled()
                                            viewModel.playTrack(shuffled.first(), shuffled)
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Shuffle,
                                    contentDescription = "Shuffle",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .background(colors.card)
                                    .border(1.dp, colors.border, CircleShape)
                                    .clickable { sharePlaylist(context, details) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Share,
                                    contentDescription = "Share",
                                    tint = colors.textPrimary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                    }
                }

                if (isLoading && details.tracks.isEmpty()) {
                    item(key = "playlist_detail_loading") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator(
                                color = colors.textPrimary,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                } else if (details.tracks.isEmpty()) {
                    item(key = "playlist_detail_empty") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 48.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "No tracks found in this mix.",
                                style = Typography.bodyMedium,
                                color = colors.textMuted
                            )
                        }
                    }
                } else {
                    itemsIndexed(details.tracks, key = { idx, t -> "${idx}_${t.id}" }) { _, track ->
                        val isPlaying = currentTrackId == track.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = {
                                        if (track.isCollection || track.isArtistProfile) {
                                            viewModel.openBrowseItemDetails(track)
                                        } else {
                                            val playable = details.tracks.filter { !it.isCollection && !it.isArtistProfile }
                                            viewModel.playTrack(track, playable.ifEmpty { listOf(track) })
                                        }
                                    },
                                    onLongClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                        onTrackMoreClick(track)
                                    }
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(colors.card),
                                contentAlignment = Alignment.Center
                            ) {
                                AsyncImage(
                                    model = track.artworkUrl(ArtworkBucket.SMALL),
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

                            Spacer(modifier = Modifier.width(12.dp))

                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = track.title,
                                    style = Typography.titleSmall.copy(
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold
                                    ),
                                    color = if (isPlaying) colors.accent else colors.textPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                val sub = if (track.durationSeconds > 0) {
                                    "${track.artist} • ${track.formattedDuration}"
                                } else {
                                    track.artist
                                }
                                Text(
                                    text = sub,
                                    style = Typography.bodySmall.copy(fontSize = 12.sp),
                                    color = colors.textMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            IconButton(
                                onClick = { onTrackMoreClick(track) },
                                modifier = Modifier.size(34.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "Options",
                                    tint = colors.textMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
