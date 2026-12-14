package com.ayashii.kuro.ui.motion

import android.content.ContentResolver
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * Reduce-motion helper: true bila user mematikan animasi sistem
 * (Settings > Accessibility > "Remove animations", atau skala animasi
 * di Developer options diset 0).
 *
 * Sinyalnya [Settings.Global.ANIMATOR_DURATION_SCALE] dan
 * [Settings.Global.TRANSITION_ANIMATION_SCALE]: bila salah satu 0,
 * anggap reduce motion. "Remove animations" menyetel keduanya 0;
 * mengecek keduanya juga menghormati user yang hanya mematikan salah satu.
 *
 * Perubahan setting didengarkan lewat [ContentObserver] supaya toggle
 * di Settings langsung berlaku tanpa restart app. Observer hanya
 * terpicu saat setting berubah (sangat jarang), jadi biayanya nol
 * saat idle; registrasi dibersihkan di [DisposableEffect] onDispose.
 * Tidak butuh permission apa pun (membaca Settings.Global bebas).
 *
 * Pemakaian: panggil sekali di level layar/komponen yang menganimasi,
 * lalu pakai hasilnya untuk memilih spec instan (snap/None) atau
 * melewati animasi dekoratif. Animasi yang mengikuti jam audio
 * (progress/lirik) tidak perlu dimatikan.
 */
@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    val contentResolver = remember(context) { context.applicationContext.contentResolver }

    var reduceMotion by remember(contentResolver) {
        mutableStateOf(readReduceMotion(contentResolver))
    }

    DisposableEffect(contentResolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduceMotion = readReduceMotion(contentResolver)
            }
        }
        contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer
        )
        contentResolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.TRANSITION_ANIMATION_SCALE),
            false,
            observer
        )
        // Baca ulang SETELAH observer terdaftar: perubahan setting yang
        // terjadi antara komposisi awal dan registrasi tidak hilang di
        // celah read->register (observer sudah menangkapnya, dan bacaan
        // ini mengambil nilai terbarunya).
        reduceMotion = readReduceMotion(contentResolver)
        onDispose {
            contentResolver.unregisterContentObserver(observer)
        }
    }

    return reduceMotion
}

/** Default 1f (animasi normal) bila setting belum pernah diset. */
private fun readReduceMotion(contentResolver: ContentResolver): Boolean {
    return try {
        val animatorScale = Settings.Global.getFloat(
            contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f
        )
        val transitionScale = Settings.Global.getFloat(
            contentResolver,
            Settings.Global.TRANSITION_ANIMATION_SCALE,
            1f
        )
        animatorScale <= 0f || transitionScale <= 0f
    } catch (e: Exception) {
        // Gagal baca setting tidak boleh menjatuhkan UI; anggap animasi normal.
        false
    }
}
