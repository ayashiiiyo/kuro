package com.ayashii.kuro.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    /* Run-3 finding 45: mirror ArtworkUrls host normalization
       (trailing dot) and strip any #fragment before rewriting, so a
       crafted fragment/trailing-dot URL cannot defeat downsizing
       and force a full-size fetch for the 32px color probe. */
    val host = try {
        java.net.URI(validatedUrl).host?.lowercase(java.util.Locale.ROOT)?.removeSuffix(".").orEmpty()
    } catch (_: Exception) {
        ""
    }
    val noFragment = validatedUrl.substringBefore('#')
    if (host == "ytimg.com" || host.endsWith(".ytimg.com")) {
        return noFragment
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

    val queryIdx = noFragment.indexOf('?')
    val pathPart = if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
    val queryPart = if (queryIdx >= 0) noFragment.substring(queryIdx) else ""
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

    /* Run-2 findings 27/31: ekstraksi yang gagal/timeout/tanpa swatch
       tidak boleh di-fetch ulang setiap tile masuk komposisi lagi.
       Negative cache berbatas (128 kunci, TTL 2 menit): cukup menahan
       retry beruntun saat scroll bolak-balik, tapi kegagalan transien
       (mis. jaringan putus sesaat) tidak mengunci warna selamanya.
       Nilai = batas expiry monotonic (nanoTime). */
    private val negativeCache = LruCache<String, Long>(128)

    /* Satu ekstraksi bersama per artwork (coalesce). waiters dihitung
       supaya antrean yang belum jalan bisa dibatalkan saat pemanggil
       terakhir pergi (tile keluar komposisi); yang sudah memegang
       permit dibiarkan selesai masuk cache — jumlahnya maks 4 dan
       dibatasi timeout ekstraksi, jadi tidak bisa mengunci antrean
       selamanya seperti slow-drip sebelumnya. Semua field dijaga
       inFlightLock. */
    private class ExtractionEntry {
        lateinit var deferred: Deferred<Color?>
        var waiters = 0
        var started = false
    }

    private val extractionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightLock = Any()
    private val inFlight = HashMap<String, ExtractionEntry>()

    /* Batas konkurensi ekstraksi: Speed Dial bisa memunculkan ~12 tile
       sekaligus; tanpa batas semuanya fetch+decode+Palette bersamaan
       dan berebut CPU dengan scroll. */
    private val extractionGate = Semaphore(4)

    /* Batas total in-flight (jalan + antre). Scroll daftar remote yang
       panjang tidak lagi menumpuk Deferred tanpa batas: permintaan
       baru di atas batas dibuang (return null, TANPA negative cache)
       dan tile memakai warna default; masuk komposisi lagi nanti
       boleh mencoba lagi. */
    private const val MAX_IN_FLIGHT_EXTRACTIONS = 32

    /* Batas waktu satu ekstraksi yang sudah memegang permit (fetch +
       decode 32x32 + Palette). Antrean tidak ikut dihitung: permit
       selalu bebas dalam batas ini, jadi antrean berbatas di atas
       pasti terkuras. Backstop jaringan ada di KuroApp (callTimeout
       + cap byte respons pada client gambar). */
    private const val EXTRACTION_TIMEOUT_MS = 15_000L
    private const val NEGATIVE_CACHE_TTL_NANOS = 2L * 60L * 1_000_000_000L

    fun getCachedColor(imageUrl: String?): Color? {
        if (imageUrl.isNullOrBlank()) return null
        return colorCache.get(normalizedArtworkColorKey(imageUrl))
    }

    fun extractDominantColorFast(imageUrl: String?): Color? = getCachedColor(imageUrl)

    private fun recordNegative(cacheKey: String) {
        /* Sukses yang balapan dengan timeout sudah masuk colorCache;
           jangan timpa dengan catatan gagal. */
        if (colorCache.get(cacheKey) != null) return
        negativeCache.put(cacheKey, System.nanoTime() + NEGATIVE_CACHE_TTL_NANOS)
    }

    suspend fun extractDominantColor(context: Context, imageUrl: String?): Color? {
        /* Finding 45: never fetch an unvalidated thumbnail URL, even
           though callers normally pass thumbnailUrlForDisplay output. */
        val validatedUrl = ArtworkUrls.sanitizedArtworkUrl(imageUrl, context.filesDir)
            ?: return null

        val cacheKey = normalizedArtworkColorKey(validatedUrl)
        colorCache.get(cacheKey)?.let { return it }

        /* Pemanggil yang sudah batal tidak menciptakan pekerjaan baru. */
        currentCoroutineContext().ensureActive()

        val appContext = context.applicationContext
        val entry = synchronized(inFlightLock) {
            colorCache.get(cacheKey)?.let { return it }
            val negativeUntil = negativeCache.get(cacheKey)
            if (negativeUntil != null) {
                if (System.nanoTime() < negativeUntil) return null
                negativeCache.remove(cacheKey)
            }
            val existing = inFlight[cacheKey]
            if (existing != null) {
                existing.waiters++
                return@synchronized existing
            }
            if (inFlight.size >= MAX_IN_FLIGHT_EXTRACTIONS) return null
            val newEntry = ExtractionEntry()
            newEntry.waiters = 1
            inFlight[cacheKey] = newEntry
            newEntry.deferred = extractionScope.async {
                try {
                    val result = extractionGate.withPermit {
                        synchronized(inFlightLock) { newEntry.started = true }
                        withTimeoutOrNull(EXTRACTION_TIMEOUT_MS) {
                            extractUncached(appContext, validatedUrl, cacheKey)
                        }
                    }
                    /* null di sini = gagal/error/tanpa swatch/timeout
                       ekstraksi (pembatalan antrean melempar
                       CancellationException, bukan null). */
                    if (result == null) recordNegative(cacheKey)
                    result
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    recordNegative(cacheKey)
                    null
                }
            }
            /* Bersihkan entri saat ekstraksi selesai; pemanggil
               berikutnya memakai colorCache/negativeCache. */
            newEntry.deferred.invokeOnCompletion {
                synchronized(inFlightLock) {
                    if (inFlight[cacheKey] === newEntry) inFlight.remove(cacheKey)
                }
            }
            newEntry
        }
        var cancelQueued = false
        try {
            return entry.deferred.await()
        } finally {
            synchronized(inFlightLock) {
                entry.waiters--
                if (entry.waiters == 0 && !entry.started && !entry.deferred.isCompleted) {
                    /* Tidak ada lagi yang menunggu antrean ini: buang
                       dari map dulu supaya pemanggil baru memulai
                       ekstraksi segar, lalu batalkan di luar lock. */
                    if (inFlight[cacheKey] === entry) inFlight.remove(cacheKey)
                    cancelQueued = true
                }
            }
            if (cancelQueued) entry.deferred.cancel()
        }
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
                negativeCache.remove(cacheKey)
                return@withContext extractedColor
            }
        } catch (e: CancellationException) {
            /* Timeout ekstraksi / pembatalan harus benar-benar
               menghentikan fetch Coil, bukan ditelan jadi null. */
            throw e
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
    defaultColor: Color = DarkCard,
    /* Reduce motion diteruskan pemanggil yang sudah membacanya sekali
       di level layar (helper ini dipanggil per tile di tempat lain,
       jadi tidak membaca setting/observer sendiri per pemanggil). */
    reduceMotion: Boolean = false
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
            /* Cache-hit: warna yang sama persis dengan hasil ekstraksi,
               jadi jangan masuk jalur suspend ekstraksi sama sekali. */
            dominantColor = cached
            return@LaunchedEffect
        }
        if (!imageUrl.isNullOrBlank()) {
            dominantColor = DynamicThemeHelper.extractDominantColor(context, imageUrl) ?: defaultColor
        } else {
            dominantColor = defaultColor
        }
    }

    val colorSpec: AnimationSpec<Color> = if (reduceMotion) {
        snap()
    } else {
        tween(durationMillis = 450, easing = FastOutSlowInEasing)
    }
    return animateColorAsState(
        targetValue = dominantColor,
        animationSpec = colorSpec,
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
