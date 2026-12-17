package com.ayashii.kuro.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.BarChart
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Logout
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.auth.AuthManager
import com.ayashii.kuro.data.auth.UserAccount
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileMenuSheet(
    account: UserAccount?,
    viewModel: MusicViewModel,
    onLoginClick: () -> Unit = {},
    onLogoutClick: () -> Unit = {},
    onOpenSettingsClick: () -> Unit = {},
    onDismiss: () -> Unit
) {
    val colors = KuroAppTheme.colors
    var showStatsDialog by remember { mutableStateOf(false) }
    var showRecentsDialog by remember { mutableStateOf(false) }
    var avatarError by remember(account?.avatarUrl) { mutableStateOf(false) }

    val recentlyPlayed by viewModel.recentlyPlayed.collectAsState()
    /* Subtitle hanya butuh ukuran (batch C): perubahan isi recents yang
       ukurannya sama tidak me-recompose sheet. Daftar penuh di atas
       hanya dibaca di dalam dialog stats/recents. */
    val initialRecentsSize = remember(viewModel) { viewModel.recentlyPlayed.value.size }
    val recentsSize by remember(viewModel) {
        viewModel.recentlyPlayed
            .map { it.size }
            .distinctUntilChanged()
    }.collectAsState(initial = initialRecentsSize)

    LaunchedEffect(account?.cookie) {
        if (account != null && (account.avatarUrl.isBlank() || account.name.isBlank() || account.name == "YouTube User")) {
            AuthManager.getInstance().refreshAccountInfoIfNeeded(force = true)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.background,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(vertical = 10.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(CircleShape)
                    .background(colors.border)
            )
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(colors.card)
                    .border(1.dp, colors.border, RoundedCornerShape(16.dp))
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            if (account == null) {
                                onLoginClick()
                                onDismiss()
                            } else {
                                AuthManager.getInstance().refreshAccountInfoIfNeeded(force = true)
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val validatedAvatarUrl = remember(account?.avatarUrl) {
                        ArtworkUrls.sanitizedRemoteArtworkUrl(account?.avatarUrl)
                            .artworkUrl(ArtworkBucket.SMALL)
                    }
                    if (account != null && validatedAvatarUrl != null && !avatarError) {
                        AsyncImage(
                            model = validatedAvatarUrl,
                            contentDescription = account.name,
                            onError = { avatarError = true },
                            modifier = Modifier
                                .size(54.dp)
                                .clip(CircleShape)
                                .border(1.5.dp, colors.accent, CircleShape),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(54.dp)
                                .clip(CircleShape)
                                .background(colors.border),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AccountCircle,
                                contentDescription = null,
                                tint = colors.textPrimary,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(16.dp))

                    val displayName = account?.name
                        ?.takeIf { it.isNotBlank() && it != "YouTube User" }
                        ?: account?.channelHandle?.removePrefix("@")?.takeIf { it.isNotBlank() }
                        ?: account?.email?.substringBefore("@")?.takeIf { it.isNotBlank() }
                        ?: if (account != null) "YouTube Music User" else stringResource(R.string.profile_default_name)

                    val displaySub = if (account != null) {
                        account.email.ifBlank {
                            account.channelHandle.ifBlank { stringResource(R.string.profile_google_connected) }
                        }
                    } else {
                        stringResource(R.string.profile_tap_to_login)
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = displayName,
                            style = Typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = displaySub,
                            style = Typography.bodyMedium,
                            color = colors.textMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))
                HorizontalDivider(color = colors.border, thickness = 1.dp)
                Spacer(modifier = Modifier.height(14.dp))

                if (account != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onLogoutClick()
                                onDismiss()
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(colors.border),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Logout,
                                contentDescription = "Logout",
                                tint = colors.textPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.profile_switch_account),
                            style = Typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = colors.textPrimary
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onLoginClick()
                                onDismiss()
                            },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(colors.accent),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Add",
                                tint = colors.background,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = stringResource(R.string.profile_connect_google),
                            style = Typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = colors.textPrimary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                DrawerMenuItem(
                    icon = Icons.Outlined.BarChart,
                    title = stringResource(R.string.profile_stats),
                    subtitle = stringResource(R.string.profile_stats_sub),
                    onClick = { showStatsDialog = true }
                )

                DrawerMenuItem(
                    icon = Icons.Outlined.History,
                    title = stringResource(R.string.home_recently_played),
                    subtitle = stringResource(R.string.profile_recents_sub, recentsSize),
                    onClick = { showRecentsDialog = true }
                )

                DrawerMenuItem(
                    icon = Icons.Outlined.Settings,
                    title = stringResource(R.string.profile_settings_privacy),
                    subtitle = stringResource(R.string.profile_settings_sub),
                    onClick = {
                        onDismiss()
                        onOpenSettingsClick()
                    }
                )
            }
        }
    }

    val favorites by viewModel.favorites.collectAsState()

    if (showStatsDialog) {
        /* Satu lintasan recents lalu favorites (urutan gabungan lama),
           tanpa list perantara. Semantik persis: trim sama, filter
           blank/"Unknown Artist" sama, unik dihitung dari lowercase,
           top-artist case-sensitive dari hasil trim, dan seri pada
           sortedByDescending (stabil) tetap urutan kemunculan pertama
           karena LinkedHashMap mempertahankan urutan sisip seperti
           groupingBy.eachCount. */
        val (totalPlays, uniqueArtists, topArtists) =
            remember(showStatsDialog, recentlyPlayed, favorites) {
                val uniqueLowercase = HashSet<String>()
                val counts = LinkedHashMap<String, Int>()
                for (track in recentlyPlayed) {
                    val artist = track.artist.trim()
                    if (artist.isBlank() || artist == "Unknown Artist") continue
                    uniqueLowercase.add(artist.lowercase())
                    counts[artist] = (counts[artist] ?: 0) + 1
                }
                for (track in favorites) {
                    val artist = track.artist.trim()
                    if (artist.isBlank() || artist == "Unknown Artist") continue
                    uniqueLowercase.add(artist.lowercase())
                    counts[artist] = (counts[artist] ?: 0) + 1
                }
                Triple(
                    recentlyPlayed.size,
                    uniqueLowercase.size,
                    counts.entries
                        .sortedByDescending { it.value }
                        .take(5)
                        .map { Pair(it.key, it.value) }
                )
            }

        AlertDialog(
            onDismissRequest = { showStatsDialog = false },
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Outlined.BarChart,
                        contentDescription = null,
                        tint = colors.textPrimary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = stringResource(R.string.profile_stats),
                        style = Typography.titleLarge,
                        color = colors.textPrimary
                    )
                }
            },
            text = {
                ListeningStatsDiagram(
                    totalPlays = totalPlays,
                    uniqueArtists = uniqueArtists,
                    topArtists = topArtists
                )
            },
            confirmButton = {
                TextButton(onClick = { showStatsDialog = false }) {
                    Text(stringResource(R.string.action_close), color = colors.textPrimary)
                }
            },
            containerColor = colors.background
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
                        items(
                            recentlyPlayed,
                            key = { it.id },
                            contentType = { "track" }
                        ) { track ->
                            val artworkRequest = remember(track.thumbnailUrl) {
                                track.artworkUrl(ArtworkBucket.SMALL)
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.card)
                                    .clickable {
                                        viewModel.playTrack(track, recentlyPlayed)
                                        showRecentsDialog = false
                                        onDismiss()
                                    }
                                    .padding(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AsyncImage(
                                    model = artworkRequest,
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
}

@Composable
private fun DrawerMenuItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val colors = KuroAppTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(colors.card),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = colors.textPrimary,
                modifier = Modifier.size(22.dp)
            )
        }
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = Typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.textPrimary
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                style = Typography.bodySmall,
                color = colors.textMuted
            )
        }
    }
}

@Composable
fun ListeningStatsDiagram(
    totalPlays: Int,
    uniqueArtists: Int,
    topArtists: List<Pair<String, Int>>,
    modifier: Modifier = Modifier
) {
    val colors = KuroAppTheme.colors

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.card)
                    .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.profile_total_plays),
                    style = Typography.bodySmall,
                    color = colors.textMuted
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.profile_total_plays_val, totalPlays),
                    style = Typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.textPrimary
                )
            }

            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.card)
                    .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Text(
                    text = stringResource(R.string.profile_artists_heard),
                    style = Typography.bodySmall,
                    color = colors.textMuted
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.profile_artists_heard_val, uniqueArtists),
                    style = Typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = colors.textPrimary
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))

        if (topArtists.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.profile_stats_not_enough),
                    style = Typography.bodyMedium,
                    color = colors.textMuted,
                    textAlign = TextAlign.Center
                )
            }
        } else {
            val maxCount = topArtists.maxOf { it.second }.coerceAtLeast(1)

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.card)
                    .border(1.dp, colors.border, RoundedCornerShape(12.dp))
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.profile_chart_title),
                        style = Typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.sp),
                        color = colors.textMuted
                    )
                    Text(
                        text = stringResource(R.string.profile_top_artists, topArtists.size),
                        style = Typography.labelSmall.copy(fontSize = 12.sp),
                        color = colors.textSecondary
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(130.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Bottom
                ) {
                    topArtists.forEachIndexed { index, (_, count) ->
                        val barHeightFraction = (count.toFloat() / maxCount.toFloat()).coerceIn(0.12f, 1f)

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Bottom,
                            modifier = Modifier
                                .weight(1f)
                                .height(130.dp)
                        ) {
                            Text(
                                text = "${count}x",
                                style = Typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                                color = colors.textPrimary
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Box(
                                modifier = Modifier
                                    .width(22.dp)
                                    .height(86.dp)
                                    .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                                    .background(colors.border),
                                contentAlignment = Alignment.BottomCenter
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .fillMaxHeight(barHeightFraction)
                                        .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                                        .background(colors.accent)
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "#${index + 1}",
                                style = Typography.labelSmall.copy(fontSize = 12.sp, fontWeight = FontWeight.Bold),
                                color = colors.textPrimary
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Text(
                text = stringResource(R.string.profile_top_ranking),
                style = Typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = colors.textPrimary,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            topArtists.forEachIndexed { index, (artist, count) ->
                val pct = if (totalPlays > 0) (count * 100 / totalPlays) else 0
                val progressFraction = (count.toFloat() / maxCount.toFloat()).coerceIn(0.05f, 1f)

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "#${index + 1}  $artist",
                            style = Typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                            color = colors.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "${count}x ($pct%)",
                            style = Typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                            color = colors.textMuted
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(colors.border)
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progressFraction)
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(colors.accent)
                        )
                    }
                }
            }
        }
    }
}
