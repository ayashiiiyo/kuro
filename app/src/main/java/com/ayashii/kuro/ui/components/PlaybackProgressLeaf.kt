package com.ayashii.kuro.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import com.ayashii.kuro.viewmodel.MusicViewModel

/**
 * Rasio progress MiniPlayer sebagai [State] (audit efisiensi batch C):
 * tick posisi (250/1000ms) tidak lagi dibaca di composition, jadi tidak
 * ada recompose 1x/detik di MiniPlayerContainer/MiniPlayer. State ini
 * hanya boleh dibaca di fase draw (drawBehind bar progress); perubahan
 * nilai sesudah itu hanya menginvalidasi draw bar tersebut.
 *
 * Rumusnya persis nilai yang sebelumnya digambar lewat
 * `progressProvider = { viewModel.getProgress() }`: posisi/durasi
 * di-coerce 0..1, durasi player belum diketahui jatuh ke
 * `currentTrack.durationSeconds` (fallback getProgress), dan 0 bila
 * keduanya tidak diketahui. Durasi dibaca sebagai `.value` di dalam
 * kalkulasi derived (bukan State terpisah), jadi frekuensi update
 * tetap mengikuti tick posisi seperti sebelumnya.
 */
@Composable
internal fun rememberPlaybackProgressRatioState(
    viewModel: MusicViewModel
): State<Float> {
    val playbackPositionState = viewModel.playbackPosition.collectAsState()
    return remember(viewModel, playbackPositionState) {
        derivedStateOf {
            val durationMs = viewModel.duration.value.takeIf { it > 0 }
                ?: ((viewModel.currentTrack.value?.durationSeconds ?: 0L) * 1000L)
            if (durationMs > 0) {
                (playbackPositionState.value.toFloat() / durationMs.toFloat())
                    .coerceIn(0f, 1f)
            } else {
                0f
            }
        }
    }
}
