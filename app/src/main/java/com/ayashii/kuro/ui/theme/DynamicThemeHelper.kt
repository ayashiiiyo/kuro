package com.ayashii.kuro.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.ayashii.kuro.data.model.ArtworkUrls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Dynamic theme helper that extracts ambient dominant colors from album artwork
 * using AndroidX Palette with fast 32x32 downsampling and in-memory LRU caching.
 */
object DynamicThemeHelper {
    private val colorCache = LruCache<String, Color>(64)

    fun getCachedColor(imageUrl: String?): Color? {
        if (imageUrl.isNullOrBlank()) return null
        return colorCache.get(imageUrl)
    }

    fun extractDominantColorFast(imageUrl: String?): Color? = getCachedColor(imageUrl)

    suspend fun extractDominantColor(context: Context, imageUrl: String?): Color? = withContext(Dispatchers.IO) {
        /* Finding 45: never fetch an unvalidated thumbnail URL, even
           though callers normally pass thumbnailUrlForDisplay output. */
        val validatedUrl = ArtworkUrls.sanitizedArtworkUrl(imageUrl, context.filesDir)
            ?: return@withContext null

        colorCache.get(validatedUrl)?.let { return@withContext it }

        try {
            val loader = context.imageLoader
            /* Color extraction only: tiny decode, and skip the shared image memory cache*/
            /* so a full-quality artwork request is never evicted by these 32x32 probes.*/
            val request = ImageRequest.Builder(context)
                .data(validatedUrl)
                .size(32, 32)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.DISABLED)
                /* A 32x32 color probe must not fill the shared disk cache
                   with a full-size download (finding 45). */
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()

            val result = loader.execute(request)
            if (result is SuccessResult) {
                val softwareBitmap = result.drawable.toBitmap(
                    width = 32,
                    height = 32,
                    config = Bitmap.Config.ARGB_8888
                )

                val palette = Palette.from(softwareBitmap)
                    .maximumColorCount(16)
                    .generate()

                val swatch = palette.darkVibrantSwatch
                    ?: palette.dominantSwatch
                    ?: palette.vibrantSwatch
                    ?: palette.mutedSwatch

                val extractedColor = swatch?.let { Color(it.rgb) } ?: return@withContext null
                colorCache.put(validatedUrl, extractedColor)
                return@withContext extractedColor
            }
        } catch (_: Exception) {}

        null
    }
}

/**
 * Composable helper that remembers and animates the dominant album artwork color,
 * providing a smooth 450ms crossfade between track transitions.
 */
@Composable
fun rememberDynamicDominantColor(
    imageUrl: String?,
    defaultColor: Color = DarkCard
): Color {
    val context = LocalContext.current
    /* Keyed on imageUrl so a fast track skip never shows the previous artwork's color*/
    /* for a frame before the new color resolves.*/
    var dominantColor by remember(imageUrl) {
        mutableStateOf(DynamicThemeHelper.getCachedColor(imageUrl) ?: defaultColor)
    }

    LaunchedEffect(imageUrl) {
        val cached = DynamicThemeHelper.getCachedColor(imageUrl)
        if (cached != null) {
            dominantColor = cached
        }
        if (!imageUrl.isNullOrBlank()) {
            dominantColor = DynamicThemeHelper.extractDominantColor(context, imageUrl) ?: defaultColor
        } else {
            dominantColor = defaultColor
        }
    }

    val animatedColor by animateColorAsState(
        targetValue = dominantColor,
        animationSpec = tween(durationMillis = 450, easing = FastOutSlowInEasing),
        label = "dynamic_ambient_color"
    )

    return animatedColor
}
