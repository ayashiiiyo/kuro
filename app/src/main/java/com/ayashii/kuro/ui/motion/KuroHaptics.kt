package com.ayashii.kuro.ui.motion

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/**
 * Kuro haptic vocabulary (ringkasan riset haptics.md / Apple HIG):
 *  - [tick]     : seleksi berulang (scrub detent, snap baris lirik, reorder transit).
 *  - [threshold]: titik commit gesture (swipe armed, pull-to-refresh tercapai).
 *  - [soft]     : aksi positif ringan (like, add-to-queue).
 *  - [rigid]    : konfirmasi/drop tegas (reorder drop, seek jauh).
 *  - [longPress]: lift drag reorder.
 *
 * Diterapkan lewat View-level HapticFeedbackConstants (bukan Compose UI 1.8
 * HapticFeedbackType) supaya bekerja penuh di minSdk 26 dan tidak tergantung
 * versi Compose. performHapticFeedback otomatis menghormati setelan sistem.
 *
 * Aturan pakai: fire tepat pada momen visual berubah (jangan delay),
 * hanya pada aksi bermakna — jangan setiap tombol.
 */
class KuroHaptics(private val view: View) {

    /** Tick seleksi halus untuk berulang (scrub, snap, transit reorder). */
    fun tick() {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /** Titik commit gesture: swipe-armed, threshold tercapai. */
    fun threshold() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            view.performHapticFeedback(HapticFeedbackConstants.GESTURE_START)
        } else {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }

    /** Aksi positif ringan: like, add to queue. */
    fun soft() {
        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** Konfirmasi/drop tegas: reorder drop, aksi destruktif ringan. */
    fun rigid() {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /** Lift drag reorder (long-press angkat). */
    fun longPress() {
        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}

@Composable
fun rememberKuroHaptics(): KuroHaptics {
    val view = LocalView.current
    return remember(view) { KuroHaptics(view) }
}
