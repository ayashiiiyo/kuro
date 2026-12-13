package com.ayashii.kuro

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.LocaleList
import android.os.Process
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import coil.request.CachePolicy
import com.ayashii.kuro.data.auth.AuthManager
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.remote.KuroDownloader
import org.schabi.newpipe.extractor.NewPipe
import java.io.IOException
import java.util.Locale

class KuroApp : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        /* Captured before anything else so context-less callers
           (PlaybackService/widget cold start without a ViewModel,
           MusicRepository.ensureExtractorReady) can always reach
           ensureNewPipeInitialized() with a real context. */
        applicationContextRef = applicationContext
        /* Auth + settings stay synchronous: the first frame needs the
           account state and the saved language, and Home's first fetch
           needs the session cookie. refreshAccountInfoIfNeeded below
           already does its network work on Dispatchers.IO. */
        try {
            AuthManager.init(this)
        } catch (_: Throwable) {}
        try {
            val settings = com.ayashii.kuro.data.settings.SettingsManager.init(this)
            val savedLang = settings.language.value
            if (savedLang.code.isNotEmpty()) {
                val locale = settings.resolveEffectiveLocale(savedLang)
                Locale.setDefault(locale)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val tag = if (savedLang.code == "in") "id" else savedLang.code
                    getSystemService(LocaleManager::class.java)?.applicationLocales =
                        LocaleList.forLanguageTags(tag)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                getSystemService(LocaleManager::class.java)?.applicationLocales =
                    LocaleList.getEmptyLocaleList()
            }
        } catch (_: Throwable) {}
        /* NewPipe/KuroDownloader are only needed when a stream, related
           tracks or comments are resolved — never for the first frame.
           Building the downloader (second OkHttpClient + 30MB disk Cache)
           and loading the extractor classes used to block the main thread
           here, so run it on a background thread started immediately.
           ensureNewPipeInitialized() is idempotent and also called from
           newImageLoader(), which Coil invokes for the first artwork —
           before any UI-initiated playback can happen. */
        Thread({ ensureNewPipeInitialized(this) }, "kuro-newpipe-init").apply {
            isDaemon = true
            start()
        }
        try {
            AuthManager.getInstance().refreshAccountInfoIfNeeded(force = false)
        } catch (_: Throwable) {}
    }

    override fun newImageLoader(): ImageLoader {
        /* First artwork load: make sure the extractor is ready before the
           user can tap anything playable. Normally a no-op volatile read
           because the background thread from onCreate already finished;
           worst case it waits for that thread, i.e. no slower than the
           old synchronous init. */
        ensureNewPipeInitialized(this)
        val is64BitRuntime = try {
            Process.is64Bit()
        } catch (_: Throwable) {
            false
        }
        val allowHardwareBitmaps = is64BitRuntime && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val imageHttpClient = com.ayashii.kuro.data.remote.HttpClientProvider.baseClient.newBuilder()
            /* Findings 38/42/43/45/48: this loader only ever fetches
               artwork/avatars. A network interceptor runs again for every
               redirect hop, so an allowlisted host cannot bounce Coil to
               an arbitrary, private or loopback destination. Local
               offline-thumbnail files never reach OkHttp. */
            .addNetworkInterceptor { chain ->
                val url = chain.request().url
                if (url.scheme != "https" || !ArtworkUrls.isAllowedRemoteArtworkHost(url.host)) {
                    throw IOException("Blocked non-allowlisted artwork URL host: ${url.host}")
                }
                chain.proceed(chain.request())
            }
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"
                    )
                    .build()
                chain.proceed(req)
            }
            .build()

        return ImageLoader.Builder(this)
            .okHttpClient(imageHttpClient)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(if (is64BitRuntime) 0.08 else 0.06)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("image_cache"))
                    .maxSizeBytes(40L * 1024 * 1024)
                    .build()
            }
            .allowHardware(allowHardwareBitmaps)
            .bitmapConfig(if (is64BitRuntime) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565)
            .networkCachePolicy(CachePolicy.ENABLED)
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .crossfade(false)
            .respectCacheHeaders(false)
            .build()
    }

    companion object {
        @Volatile
        private var newPipeInitialized = false
        private val newPipeInitLock = Any()

        @Volatile
        private var applicationContextRef: Context? = null

        /* Application context captured in onCreate, for callers that
           have no context of their own (cold-start service/widget
           paths that never created a ViewModel). Null only before
           Application.onCreate, which no app code precedes. */
        fun applicationContextOrNull(): Context? = applicationContextRef

        /* Context-less variant: works whenever onCreate has run,
           which includes every service/widget cold start. */
        fun ensureNewPipeInitialized() {
            applicationContextRef?.let { ensureNewPipeInitialized(it) }
        }

        /* One-time extractor setup. KuroDownloader.init(context)
           attaches its 30MB http_cache even if a cache-less instance
           was created first via getInstance() (see KuroDownloader),
           so no call order can lock the process into a cache-less
           downloader. The flag is only set on success so a later
           call can retry after a transient failure, matching the old
           swallow-and-continue behaviour in onCreate. */
        fun ensureNewPipeInitialized(context: Context) {
            if (newPipeInitialized) return
            synchronized(newPipeInitLock) {
                if (newPipeInitialized) return
                try {
                    val downloader = KuroDownloader.init(context.applicationContext)
                    NewPipe.init(downloader)
                    newPipeInitialized = true
                } catch (_: Throwable) {}
            }
        }
    }
}
