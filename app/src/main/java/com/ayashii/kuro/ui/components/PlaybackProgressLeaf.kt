package com.ayashii.kuro.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.ayashii.kuro.viewmodel.MusicViewModel

/**
 * Playback position leaf: the ONLY composable on the MiniPlayer path that reads
 * the 250/1000ms progress tick from [MusicViewModel.playbackPosition]. Reading
 * that State here confines recomposition to this single-line leaf instead of
 * the whole MiniPlayerContainer subtree, which also hosts the hero sharedBounds
 * morph surface. The morphed container therefore stays idle while the progress
 * bar redraws.
 *
 * [fallbackProgress] carries the caller's pre-computed provider value for the
 * degenerate case where both duration and position are unknown (ratio 0/0);
 * the draw pass still refreshes via progressProvider whenever it is supplied.
 */
@Composable
internal fun rememberPlaybackProgressRatio(
    viewModel: MusicViewModel,
    fallbackProgress: Float = 0f
): Float {
    val playbackPosition by viewModel.playbackPosition.collectAsState()
    val durationMs = viewModel.duration.value
    return if (durationMs > 0) {
        (playbackPosition.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else {
        if (playbackPosition > 0L) playbackPosition / 1000f % 1f else fallbackProgress
    }
}
