package com.ayashii.kuro.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DragIndicator
import androidx.compose.material.icons.outlined.Equalizer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.ayashii.kuro.R
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.ui.motion.KuroMotion
import com.ayashii.kuro.ui.motion.rememberKuroHaptics
import com.ayashii.kuro.ui.theme.ArtworkBucket
import com.ayashii.kuro.ui.theme.KuroAppTheme
import com.ayashii.kuro.ui.theme.artworkUrl
import com.ayashii.kuro.ui.theme.Typography
import com.ayashii.kuro.viewmodel.MusicViewModel
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import kotlin.math.abs

/**
 * LANE-B: upcoming queue entry with its stable LazyColumn key (previous lane's
 * track.id + duplicate-suffix fix) and absolute queue index.
 * [segmentPos] is the entry's position in the original upcoming order — used as a
 * stable identity while committing the buffered drag order back to the ViewModel.
 */
private data class UpcomingEntry(
    val queueIndex: Int,
    val track: Track,
    val key: String,
    val segmentPos: Int
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueBottomSheet(
    viewModel: MusicViewModel,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val colors = KuroAppTheme.colors
    val haptic = rememberKuroHaptics()
    val queueTracks by viewModel.queueState.collectAsState()
    val currentTrack by viewModel.currentTrack.collectAsState()
    /* LANE-B: reactive queue index via the existing queueIndexState StateFlow —*/
    /* replaces the old one-shot getCurrentQueueIndex() call (consumes the lane TODO).*/
    val currentIndex by viewModel.queueIndexState.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val removedMessage = stringResource(R.string.queue_removed)
    val undoLabel = stringResource(R.string.action_undo)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        dragHandle = null
    ) {
        Box(modifier = Modifier.fillMaxWidth().fillMaxHeight(0.78f)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .width(38.dp)
                            .height(4.dp)
                            .clip(CircleShape)
                            .background(colors.textMuted.copy(alpha = 0.36f))
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.player_queue),
                        style = Typography.titleLarge.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                        color = colors.textPrimary
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                            tint = colors.textPrimary
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                if (queueTracks.isEmpty() && currentTrack == null) {
                    Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.player_queue_empty),
                            style = Typography.bodyMedium,
                            color = colors.textMuted
                        )
                    }
                } else {
                    val lazyListState = rememberLazyListState()

                    /* ── Drag reorder (reorderable 3.1.0) ────────────────────────────*/
                    /* Upcoming segment rebuilt reactively with stable keys*/
                    /* ("track:<id>#<n>", run-3 #43) so rows are reused across*/
                    /* reorders/removals and item animations are preserved.*/
                    /* LANE-B: remember keys omit drag state — onMove below reorders the*/
                    /* LOCAL dragOrder buffer, and the ViewModel commit happens ONCE in*/
                    /* onDragStopped (not per onMove).*/
                    /* Dibangun sekali per perubahan queue/index/track dan
                       dipakai bersama dragOrder + commit (batch C):
                       sebelumnya buildUpcoming jalan lagi di setiap
                       recompose, di luar remember dragOrder. */
                    val upcoming = remember(queueTracks, currentIndex, currentTrack?.id) {
                        buildUpcoming(queueTracks, currentIndex, currentTrack?.id)
                    }
                    var dragOrder by remember(upcoming) {
                        mutableStateOf(upcoming)
                    }

                    /* LazyColumn items before the first upcoming row:*/
                    /* currentTrack != null → [np-header, np-row, upnext-header] = 3, else 1.*/
                    val upcomingListStart = if (currentTrack != null) 3 else 1

                    val reorderableState = rememberReorderableLazyListState(lazyListState) { from, to ->
                        val fromPos = from.index - upcomingListStart
                        val toPos = to.index - upcomingListStart
                        if (fromPos in dragOrder.indices && toPos in dragOrder.indices) {
                            dragOrder = dragOrder.toMutableList().apply { add(toPos, removeAt(fromPos)) }
                            haptic.tick()
                        }
                    }

                    /* LANE-B: commit the buffered order with the fewest possible*/
                    /* moveQueueItem calls, simulating remove-then-insert semantics*/
                    /* locally so every from/to index stays valid against the live queue.*/
                    val commitDragOrder: () -> Unit = {
                        if (upcoming.isNotEmpty() && dragOrder.size == upcoming.size) {
                            val base = upcoming.first().queueIndex
                            val segmentIntact = queueTracks.size >= base + upcoming.size &&
                                queueTracks.subList(base, base + upcoming.size)
                                    .map { it.id } == upcoming.map { it.track.id }
                            if (segmentIntact) {
                                val sim = upcoming.map { it.segmentPos }.toMutableList()
                                dragOrder.forEachIndexed { targetPos, entry ->
                                    val cur = sim.indexOf(entry.segmentPos)
                                    if (cur != targetPos) {
                                        viewModel.moveQueueItem(base + cur, base + targetPos)
                                        sim.add(targetPos, sim.removeAt(cur))
                                    }
                                }
                            }
                        }
                    }

                    LazyColumn(
                        state = lazyListState,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        currentTrack?.let { nowPlaying ->
                            item(key = "now_playing_header", contentType = "header") {
                                Text(
                                    text = stringResource(R.string.player_now_playing),
                                    style = Typography.labelSmall.copy(
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.sp
                                    ),
                                    color = colors.textMuted,
                                    modifier = Modifier.padding(bottom = 6.dp)
                                )
                            }
                            item(key = "now_playing_row", contentType = "now_playing") {
                                QueueItemRow(
                                    track = nowPlaying,
                                    isCurrent = true,
                                    onClick = { onDismiss() }
                                )
                                Spacer(modifier = Modifier.height(14.dp))
                            }
                        }

                        item(key = "up_next_header", contentType = "header") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(bottom = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.player_queue_up_next),
                                    style = Typography.labelSmall.copy(
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 0.sp
                                    ),
                                    color = colors.textMuted
                                )
                                if (upcoming.isNotEmpty()) {
                                    TextButton(
                                        onClick = { viewModel.clearUpcomingQueue() },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = stringResource(R.string.player_queue_clear),
                                            style = Typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                            color = colors.accent
                                        )
                                    }
                                }
                            }
                        }

                        if (upcoming.isEmpty()) {
                            item(key = "up_next_empty", contentType = "empty") {
                                Text(
                                    text = stringResource(R.string.player_queue_auto_radio),
                                    style = Typography.bodySmall,
                                    color = colors.textSecondary,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                            }
                        } else {
                            itemsIndexed(
                                items = dragOrder,
                                key = { _, entry -> entry.key },
                                contentType = { _, _ -> "queue_track" }
                            ) { _, entry ->
                                ReorderableItem(reorderableState, entry.key) { isDragging ->
                                    /* Long-press anywhere on the row lifts it (longPress*/
                                    /* haptic); commit buffered order + rigid on drop.*/
                                    /* Modifier.animateItem() is applied by ReorderableItem's*/
                                    /* default animateItemModifier (Compose 1.7 API).*/
                                    Box(modifier = Modifier.longPressDraggableHandle(
                                        onDragStarted = { haptic.longPress() },
                                        onDragStopped = {
                                            commitDragOrder()
                                            haptic.rigid()
                                        }
                                    )) {
                                        QueueItemRow(
                                            track = entry.track,
                                            isCurrent = false,
                                            modifier = Modifier.graphicsLayer {
                                                alpha = if (isDragging) 0.92f else 1f
                                            },
                                            onClick = { viewModel.playTrackAtIndex(entry.queueIndex) },
                                            onRemove = {
                                                /* LANE-B undo: entry is captured so a newer*/
                                                /* removal can't hijack this snackbar's UNDO.*/
                                                val removed = viewModel.removeFromQueue(entry.queueIndex)
                                                if (removed) {
                                                    scope.launch {
                                                        val result = snackbarHostState.showSnackbar(
                                                            message = removedMessage,
                                                            actionLabel = undoLabel,
                                                            duration = SnackbarDuration.Short /* ~4 s*/
                                                        )
                                                        if (result == SnackbarResult.ActionPerformed) {
                                                            viewModel.restoreQueueItem(entry.queueIndex, entry.track)
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 24.dp)
            )
        }
    }
}

/** LANE-B: upcoming segment (absolute queue index + stable key + original position). */
private fun buildUpcoming(
    queueTracks: List<Track>,
    currentIndex: Int,
    currentTrackId: String?
): List<UpcomingEntry> {
    /* Satu loop tanpa list Pair perantara (mapIndexed + drop/filter):
       hasil, urutan, queueIndex, key, dan segmentPos persis sama.
       currentIndex >= 0: semua sesudah index itu; selain itu semua
       track kecuali currentTrackId. */
    val capacity = if (currentIndex >= 0) {
        (queueTracks.size - currentIndex - 1).coerceAtLeast(0)
    } else {
        queueTracks.size
    }
    val result = ArrayList<UpcomingEntry>(capacity)
    val keyCounts = HashMap<String, Int>()
    var pos = 0
    for (qIdx in queueTracks.indices) {
        if (currentIndex >= 0 && qIdx <= currentIndex) continue
        val t = queueTracks[qIdx]
        if (currentIndex < 0 && t.id == currentTrackId) continue
        val n = keyCounts.merge(t.id, 1, Int::plus) ?: 1
        result.add(
            UpcomingEntry(
                queueIndex = qIdx,
                track = t,
                /* Run-3 #43: every key is namespaced and suffixed, including
                   the first occurrence. A raw id could equal a static header
                   key ("up_next_header") or another entry's suffixed key
                   (ids ["x", "x", "x#2"] -> x, x#2, x#2) and crash the
                   LazyColumn with a duplicate key. "track:<id>#<n>" is
                   injective: the last '#' splits off the occurrence number,
                   so no id, however crafted, can collide with a header key
                   or another entry. */
                key = "track:${t.id}#$n",
                segmentPos = pos
            )
        )
        pos++
    }
    return result
}

@Composable
private fun QueueItemRow(
    track: Track,
    isCurrent: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onRemove: (() -> Unit)? = null
) {
    val colors = KuroAppTheme.colors
    val haptic = rememberKuroHaptics()
    val scope = rememberCoroutineScope()
    var dragOffsetX by remember { mutableFloatStateOf(0f) }
    var thresholdArmed by remember { mutableStateOf(false) }
    val collapseProgress = remember { Animatable(1f) }
    val latestOnRemove by rememberUpdatedState(onRemove)
    val artworkRequest = remember(track.thumbnailUrl) {
        track.artworkUrl(ArtworkBucket.SMALL)
    }

    val animatedSwipeX by animateFloatAsState(
        targetValue = dragOffsetX,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "queue_item_swipe"
    )

    /* LANE-B: removal collapses the row with a stiff spring; items below glide up*/
    /* via Modifier.animateItem placement, then the ViewModel removal commits.*/
    val triggerRemove: () -> Unit = {
        if (collapseProgress.value == 1f) {
            haptic.rigid()
            scope.launch {
                collapseProgress.animateTo(0f, animationSpec = KuroMotion.snapSpring())
                latestOnRemove?.invoke()
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                val progress = collapseProgress.value
                alpha = progress
                val scale = 0.75f + 0.25f * progress
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(12.dp))
    ) {
        if (!isCurrent && onRemove != null && abs(animatedSwipeX) > 10f) {
            val badgeAlpha = (abs(animatedSwipeX) / 90f).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(colors.error.copy(alpha = 0.18f * badgeAlpha))
                    .padding(horizontal = 16.dp),
                contentAlignment = if (animatedSwipeX > 0f) Alignment.CenterStart else Alignment.CenterEnd
            ) {
                Icon(
                    imageVector = Icons.Default.DeleteOutline,
                    contentDescription = null,
                    tint = colors.error.copy(alpha = badgeAlpha),
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer {
                    translationX = animatedSwipeX * 0.5f
                }
                .clip(RoundedCornerShape(12.dp))
                .background(if (isCurrent) colors.card else colors.background)
                .clickable { onClick() }
                .then(
                    if (!isCurrent && onRemove != null) {
                        Modifier.pointerInput(track.id) {
                            detectHorizontalDragGestures(
                                onDragStart = { dragOffsetX = 0f },
                                onDragEnd = {
                                    if (abs(dragOffsetX) > 95f) {
                                        triggerRemove()
                                    }
                                    dragOffsetX = 0f
                                    thresholdArmed = false
                                },
                                onDragCancel = {
                                    dragOffsetX = 0f
                                    thresholdArmed = false
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    val next = (dragOffsetX + dragAmount).coerceIn(-180f, 180f)
                                    /* Threshold haptic fires exactly once per crossing.*/
                                    if (!thresholdArmed && abs(next) > 95f) {
                                        thresholdArmed = true
                                        haptic.threshold()
                                    } else if (thresholdArmed && abs(next) <= 95f) {
                                        thresholdArmed = false
                                    }
                                    dragOffsetX = next
                                    change.consume()
                                }
                            )
                        }
                    } else {
                        Modifier
                    }
                )
                .padding(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AsyncImage(
                model = artworkRequest,
                contentDescription = track.title,
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(6.dp)),
                contentScale = ContentScale.Crop
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    style = Typography.titleMedium.copy(
                        fontSize = 14.sp,
                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold
                    ),
                    color = colors.textPrimary,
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

            if (isCurrent) {
                Icon(
                    imageVector = Icons.Outlined.Equalizer,
                    contentDescription = "Now Playing",
                    tint = colors.textPrimary,
                    modifier = Modifier.size(20.dp).padding(end = 4.dp)
                )
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    /* Visual affordance: long-press anywhere on the row to lift & drag.*/
                    Icon(
                        imageVector = Icons.Default.DragIndicator,
                        contentDescription = "Reorder",
                        tint = colors.textMuted,
                        modifier = Modifier
                            .size(28.dp)
                            .padding(end = 4.dp)
                    )
                    if (onRemove != null) {
                        IconButton(
                            onClick = triggerRemove,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Remove",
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
