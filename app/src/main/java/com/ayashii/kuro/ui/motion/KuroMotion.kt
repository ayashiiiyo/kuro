package com.ayashii.kuro.ui.motion

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import android.os.Build
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroCascadeSection
import com.ayashii.kuro.ui.motion.KuroFlowEngine.kuroFlowPagerTransition

/**
 * Kuro motion tokens (Material 3 Expressive-inspired, per riset desain 2026).
 *
 * Aturan dasar:
 *  - SPATIAL (posisi/ukuran/rotasi) -> spring; overshoot kecil diizinkan pada
 *    elemen kecil, permukaan besar (sheet/hero/artwork) memakai damping tinggi
 *    agar tidak terlihat murah.
 *  - EFFECTS (warna/opacity) -> tween 150-300 ms, tanpa overshoot.
 *  - Semua transisi harus interruptible/retargetable (spring), kecuali yang
 *    harus mengikuti jam audio (scrub/lirik) -> tween/easing linear.
 *
 * Catatan versi: MotionScheme material3 resmi butuh material3 >= 1.4.0-alpha;
 * project di BOM 2024.09.00 (material3 1.3.0), jadi token di-hardcode di sini.
 * Saat upgrade material3 >= 1.5.0, objek ini bisa didelegasikan ke motionScheme.
 */
object KuroMotion {

    /* ---------- Spatial springs ----------*/

    /** Permukaan besar: sheet, hero artwork, morph player. Tanpa bounce terlihat. */
    fun <T> spatialSpring(): androidx.compose.animation.core.SpringSpec<T> =
        spring(dampingRatio = 0.9f, stiffness = 380f)

    /** Elemen kecil: ikon, chip, indikator, press-scale. Responsif, boleh bounce tipis. */
    fun <T> fastSpring(): androidx.compose.animation.core.SpringSpec<T> =
        spring(dampingRatio = 0.75f, stiffness = 700f)

    /** Spring tanpa overshoot: snap ke nilai akhir (detent, reorder drop). */
    fun <T> snapSpring(): androidx.compose.animation.core.SpringSpec<T> =
        spring(dampingRatio = 1f, stiffness = 600f)

    /* ---------- Effects (tanpa overshoot) ----------*/

    /** Warna/alpha cepat: ikon toggle, highlight aktif. */
    fun <T> fastEffects(): androidx.compose.animation.core.TweenSpec<T> = tween(150)

    /** Warna/alpha default: crossfade ganti lagu, theming artwork. */
    fun <T> defaultEffects(): androidx.compose.animation.core.TweenSpec<T> = tween(200)

    /** Warna/alpha lambat: background ambien, gradient fullscreen. */
    fun <T> slowEffects(): androidx.compose.animation.core.TweenSpec<T> = tween(300)

    /** Crossfade artwork FullPlayer saat ganti lagu (250-300 ms). */
    fun <T> artworkCrossfade(): androidx.compose.animation.core.TweenSpec<T> =
        tween(280, easing = emphasized)

    /** Judul/artis geser naik tipis + fade saat ganti lagu (200-250 ms). */
    fun <T> trackTitleEffects(): androidx.compose.animation.core.TweenSpec<T> =
        tween(240, easing = emphasized)

    /* ---------- Easing ----------*/

    /** Emphasized easing M3: masuk decelerate tajam, keluar accelerate halus. */
    val emphasized: CubicBezierEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** Durasi kanonik. Transisi kecil 200-350 ms; >400 ms hanya fullscreen. */
    const val DURATION_SMALL = 200
    const val DURATION_MEDIUM = 300
    const val DURATION_LARGE = 450

    /* ---------- Easing & spring dari KuroFlowEngine (facade lama di Theme.kt
       disatukan ke sini tahap 3; satu sumber token motion). ---------- */

    val EmphasizedDecelerate = KuroFlowEngine.EmphasizedDecelerate
    val EmphasizedAccelerate = KuroFlowEngine.EmphasizedAccelerate
    val StandardEasing = KuroFlowEngine.StandardEasing
    val AppleDecelerate = KuroFlowEngine.EmphasizedDecelerate

    val is64BitDevice: Boolean = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()

    fun <T> appleFluidSpring(): SpringSpec<T> = KuroFlowEngine.fluidSpring()

    fun <T> appleSnappySpring(): SpringSpec<T> = KuroFlowEngine.snappySpring()

    fun <T> appleInteractiveSpring(): SpringSpec<T> = KuroFlowEngine.elasticSpring()

    fun Modifier.pagerMotionBlurTransition(
        pageOffsetProvider: () -> Float,
        @Suppress("UNUSED_PARAMETER") maxBlurPx: Float = 0f
    ): Modifier = this.kuroFlowPagerTransition(pageOffsetProvider = pageOffsetProvider)

    fun Modifier.cascadeSection(
        stage: Int,
        pageOffsetProvider: () -> Float
    ): Modifier = this.kuroCascadeSection(stage = stage, pageOffsetProvider = pageOffsetProvider)
}

/**
 * Press-scale membal kecil untuk tombol play/pause (FullPlayer & MiniPlayer).
 *
 * State pressed dibaca di scope [composed] dan nilai animasi dibaca di dalam
 * lambda [graphicsLayer] (fase draw), jadi animasi per-frame tidak
 * me-recompose layar induk — hanya layer tombolnya yang berubah.
 * [reduceMotion] true -> modifier dikembalikan apa adanya, tanpa scale.
 */
fun Modifier.kuroPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.94f,
    reduceMotion: Boolean = false
): Modifier {
    if (reduceMotion) return this
    return composed {
        val isPressed by interactionSource.collectIsPressedAsState()
        val scaleState = animateFloatAsState(
            targetValue = if (isPressed) pressedScale else 1f,
            animationSpec = KuroMotion.fastSpring(),
            label = "kuro_press_scale"
        )
        graphicsLayer {
            val pressScale = scaleState.value
            scaleX = pressScale
            scaleY = pressScale
        }
    }
}
