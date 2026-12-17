package com.ayashii.kuro.widget

import android.graphics.Bitmap
import android.widget.RemoteViews
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import com.ayashii.kuro.R

/** One small palette per cover. RemoteViews keeps these filters across progress-only updates. */
internal data class WidgetPalette(val glow: Int, val accent: Int) {
    fun applyTo(views: RemoteViews, favorite: Boolean) {
        views.setInt(R.id.widget_glow, "setColorFilter", glow)
        views.setInt(R.id.widget_contours, "setColorFilter", accent)
        views.setInt(R.id.widget_disc, "setColorFilter", accent)
        views.setInt(R.id.widget_equalizer, "setColorFilter", accent)
        views.setInt(R.id.widget_progress_wave, "setColorFilter", accent)
        views.setInt(R.id.widget_favorite, "setColorFilter", if (favorite) accent else 0xFFE6E4E9.toInt())
    }

    companion object {
        val Default = WidgetPalette(0xFFCB534E.toInt(), 0xFFFFA085.toInt())
        private val Silver = WidgetPalette(0xFF636979.toInt(), 0xFFD1D7E4.toInt())

        /** Called off the UI thread on the already decoded cover. Prefer a substantial
         * color region to tiny saturated details or a plain black/white border. */
        fun fromCover(cover: Bitmap): WidgetPalette {
            val swatches = Palette.from(cover).clearFilters()
                .resizeBitmapArea(48 * 48).maximumColorCount(12).generate().swatches
            val minPixels = swatches.sumOf { it.population } / 25
            val seed = swatches.filter { it.population >= minPixels }
                .maxByOrNull { it.population * (0.15f + it.hsl[1]) }
                ?: return Default
            val (hue, saturation, lightness) = seed.hsl
            if (saturation < 0.12f || lightness < 0.045f || lightness > 0.96f) return Silver

            // Limit the wash behind white text and keep the dark transport icon readable.
            val chroma = saturation.coerceIn(0.42f, 0.92f)
            val glow = ColorUtils.HSLToColor(floatArrayOf(hue, chroma * 0.85f, 0.44f))
            val accent = ColorUtils.HSLToColor(floatArrayOf(hue, chroma, 0.75f))
            return WidgetPalette(glow, accent)
        }
    }
}
