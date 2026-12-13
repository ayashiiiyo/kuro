package com.ayashii.kuro.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.drawable.toBitmap
import androidx.palette.graphics.Palette
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.ayashii.kuro.data.model.ArtworkUrls
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private val COLOR_WH_REGEX = Regex("=w\\d+-h\\d+[^&?]*")
private val COLOR_S_REGEX = Regex("=s\\d+[^&?]*")
private val COLOR_TRAILING_PARAM_REGEX = Regex("=[^=&?]*$")
private val COLOR_YT_VARIANT_REGEX =
    Regex("/(maxresdefault|sddefault|hqdefault|mqdefault|default)\\.(jpg|webp)")

/**
 * Kunci cache warna yang dinormalisasi: parameter ukuran
 * googleusercontent/ggpht (`=w..-h..`, `=s..`) dan nama varian ytimg
 * dibuang, jadi artwork yang sama dalam bucket ukuran apa pun berbagi
 * satu warna hasil ekstraksi (audit efisiensi #2). Tanpa ini, tile
 * Speed Dial (160), mini player (160) dan FullPlayer (640) untuk lagu
 * yang sama mengekstrak warna tiga kali.
 */
internal fun normalizedArtworkColorKey(imageUrl: String): String =
    imageUrl
        .replace(COLOR_WH_REGEX, "")
        .replace(COLOR_S_REGEX, "")
        .replace(COLOR_YT_VARIANT_REGEX, "/thumb.$2")

/**
 * Varian terkecil yang masih aman untuk ekstraksi warna: bucket
 * [ArtworkBucket.SMALL] untuk googleusercontent/ggpht dan `mqdefault`
 * untuk ytimg. Sengaja sama persis dengan varian yang dimuat slot UI
 * kecil, supaya request ekstraksi mengenai disk cache Coil dari artwork
 * yang baru saja ditampilkan alih-alih mengunduh ulang.
 */
private fun smallestArtworkVariant(validatedUrl: String): String {
    val host = try {
        java.net.URI(validatedUrl).host?.lowercase().orEmpty()
    } catch (_: Exception) {
        ""
    }
    if (host == "ytimg.com" || host.endsWith(".ytimg.com")) {
        return validatedUrl
            .replace("/maxresdefault.jpg", "/mqdefault.jpg")
            .replace("/maxresdefault.webp", "/mqdefault.webp")
            .replace("/sddefault.jpg", "/mqdefault.jpg")
            .replace("/sddefault.webp", "/mqdefault.webp")
            .replace("/hqdefault.jpg", "/mqdefault.jpg")
            .replace("/hqdefault.webp", "/mqdefault.webp")
    }
    val isGoogleHost = host == "googleusercontent.com" || host.endsWith(".googleusercontent.com") ||
        host == "ggpht.com" || host.endsWith(".ggpht.com")
    if (!isGoogleHost) return validatedUrl

    val queryIdx = validatedUrl.indexOf('?')
    val pathPart = if (queryIdx >= 0) validatedUrl.substring(0, queryIdx) else validatedUrl
    val queryPart = if (queryIdx >= 0) validatedUrl.substring(queryIdx) else ""
    val sizeParam = "=w${ArtworkBucket.SMALL.pixels}-h${ArtworkBucket.SMALL.pixels}-l90-rj"
    val resizedPath = when {
        pathPart.contains(COLOR_WH_REGEX) -> pathPart.replace(COLOR_WH_REGEX, sizeParam)
        pathPart.contains(COLOR_S_REGEX) -> pathPart.replace(COLOR_S_REGEX, sizeParam)
        pathPart.contains("=") -> pathPart.replace(COLOR_TRAILING_PARAM_REGEX, sizeParam)
        else -> "$pathPart$sizeParam"
    }
    return resizedPath + queryPart
}

/**
 * Dynamic theme helper that extracts ambient dominant colors from album artwork
 * using AndroidX Palette with fast 32x32 downsampling and in-memory LRU caching.
 */
object DynamicThemeHelper {
    private val colorCache = LruCache<String, Color>(64)

    /* Dedupe in-flight per artwork: beberapa tile/sheet yang meminta
       warna artwork yang sama bersamaan berbagi satu ekstraksi.
       Scope independen supaya satu pemanggil yang batal (tile keluar
       komposisi) tidak membatalkan ekstraksi untuk pemanggil lain;
       hasilnya tetap masuk cache. */
    private val extractionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = ConcurrentHashMap<String, Deferred<Color?>>()

    /* Batas konkurensi ekstraksi: Speed Dial bisa memunculkan ~12 tile
       sekaligus; tanpa batas semuanya fetch+decode+Palette bersamaan
       dan berebut CPU dengan scroll. Antrean di semaphore tetap
       menyelesaikan semuanya, hanya tidak serentak. */
    private val extractionGate = Semaphore(4)

    fun getCachedColor(imageUrl: String?): Color? {
        if (imageUrl.isNullOrBlank()) return null
        return colorCache.get(normalizedArtworkColorKey(imageUrl))
    }

    fun extractDominantColorFast(imageUrl: String?): Color? = getCachedColor(imageUrl)

    suspend fun extractDominantColor(context: Context, imageUrl: String?): Color? {
        /* Finding 45: never fetch an unvalidated thumbnail URL, even
           though callers normally pass thumbnailUrlForDisplay output. */
        val validatedUrl = ArtworkUrls.sanitizedArtworkUrl(imageUrl, context.filesDir)
            ?: return null

        val cacheKey = normalizedArtworkColorKey(validatedUrl)
        colorCache.get(cacheKey)?.let { return it }

        val appContext = context.applicationContext
        val deferred = inFlight.computeIfAbsent(cacheKey) {
            extractionScope.async {
                extractionGate.withPermit {
                    extractUncached(appContext, validatedUrl, cacheKey)
                }
            }
        }
        /* Bersihkan entri saat ekstraksi selesai, bahkan bila pemanggil
           ini batal menunggu; pemanggil berikutnya memakai colorCache. */
        deferred.invokeOnCompletion { inFlight.remove(cacheKey, deferred) }
        return deferred.await()
    }

    private suspend fun extractUncached(
        context: Context,
        validatedUrl: String,
        cacheKey: String
    ): Color? = withContext(Dispatchers.IO) {
        /* Pemanggil lain bisa saja selesai selagi antre di semaphore. */
        colorCache.get(cacheKey)?.let { return@withContext it }
        try {
            val loader = context.imageLoader
            /* Color extraction only: tiny decode of the smallest artwork
               variant. READ_ONLY (bukan DISABLED): boleh membaca disk
               cache Coil — varian kecil ini biasanya sudah diunduh slot
               UI — tapi probe 32x32 tidak menulis cache dan tidak
               mengusir artwork kualitas penuh dari memory cache. */
            val request = ImageRequest.Builder(context)
                .data(smallestArtworkVariant(validatedUrl))
                .size(32, 32)
                .allowHardware(false)
                .memoryCachePolicy(CachePolicy.READ_ONLY)
                .diskCachePolicy(CachePolicy.READ_ONLY)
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
                colorCache.put(cacheKey, extractedColor)
                return@withContext extractedColor
            }
        } catch (_: Exception) {}

        null
    }
}

/**
 * Composable helper that remembers and animates the dominant album artwork color,
 * providing a smooth 450ms crossfade between track transitions.
 *
 * Mengembalikan [State], bukan [Color] (audit efisiensi #2): pemanggil
 * TIDAK boleh membaca `state.value` di composition layar, karena itu
 * me-recompose seluruh layar di setiap frame tween 450ms. Baca hanya di
 * leaf background — lewat [dominantGradientBackground] /
 * [dominantBorder] (baca di fase draw) atau composable background kecil
 * tersendiri.
 */
@Composable
fun rememberDynamicDominantColor(
    imageUrl: String?,
    defaultColor: Color = DarkCard
): State<Color> {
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

    return animateColorAsState(
        targetValue = dominantColor,
        animationSpec = tween(durationMillis = 450, easing = FastOutSlowInEasing),
        label = "dynamic_ambient_color"
    )
}

/**
 * Background gradient dari warna dominan yang dibaca hanya di fase draw:
 * selama tween warna berjalan, yang invalid hanya draw leaf ini, bukan
 * composition layar pemanggil.
 */
fun Modifier.dominantGradientBackground(
    dominantColor: State<Color>,
    brushFor: (Color) -> Brush
): Modifier = drawBehind {
    drawRect(brush = brushFor(dominantColor.value))
}

/**
 * Border membulat dari warna dominan, dibaca hanya di fase draw
 * (pasangan [dominantGradientBackground] untuk kartu yang border-nya
 * ikut berwarna artwork).
 */
fun Modifier.dominantBorder(
    dominantColor: State<Color>,
    width: Dp,
    cornerRadius: Dp,
    colorFor: (Color) -> Color
): Modifier = drawBehind {
    val strokePx = width.toPx()
    drawRoundRect(
        color = colorFor(dominantColor.value),
        topLeft = Offset(strokePx / 2f, strokePx / 2f),
        size = Size(size.width - strokePx, size.height - strokePx),
        cornerRadius = CornerRadius((cornerRadius.toPx() - strokePx / 2f).coerceAtLeast(0f)),
        style = Stroke(strokePx)
    )
}
