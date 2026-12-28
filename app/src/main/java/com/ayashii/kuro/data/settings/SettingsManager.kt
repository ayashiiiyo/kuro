package com.ayashii.kuro.data.settings

import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.annotation.StringRes
import com.ayashii.kuro.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class ThemeMode {
    SYSTEM, DARK, LIGHT
}

enum class AppLanguage(val code: String, val displayName: String, val hlCode: String, val glCode: String) {
    SYSTEM("", "System Default", "", ""),
    INDONESIAN("in", "Bahasa Indonesia", "id", "ID"),
    ENGLISH("en", "English", "en", "US"),
    JAPANESE("ja", "日本語 (Japanese)", "ja", "JP"),
    KOREAN("ko", "한국어 (Korean)", "ko", "KR"),
    CHINESE("zh", "中文 (Chinese)", "zh-CN", "SG"),
    SPANISH("es", "Español (Spanish)", "es", "ES"),
    FRENCH("fr", "Français (French)", "fr", "FR"),
    GERMAN("de", "Deutsch (German)", "de", "DE"),
    PORTUGUESE("pt", "Português (Portuguese)", "pt", "BR"),
    RUSSIAN("ru", "Русский (Russian)", "ru", "RU"),
    ARABIC("ar", "العربية (Arabic)", "ar", "SA")
}

enum class LyricsLanguage(val deeplCode: String, val googleCode: String, val displayName: String) {
    INDONESIAN("id", "id", "Bahasa Indonesia"),
    ENGLISH("en", "en", "English"),
    JAPANESE("ja", "ja", "日本語 (Japanese)"),
    KOREAN("ko", "ko", "한국어 (Korean)"),
    CHINESE("zh", "zh-CN", "中文 (Chinese)"),
    SPANISH("es", "es", "Español (Spanish)"),
    FRENCH("fr", "fr", "Français (French)"),
    GERMAN("de", "de", "Deutsch (German)"),
    PORTUGUESE("pt", "pt", "Português (Portuguese)"),
    RUSSIAN("ru", "ru", "Русский (Russian)"),
    ARABIC("ar", "ar", "العربية (Arabic)"),
    TURKISH("tr", "tr", "Türkçe (Turkish)"),
    ITALIAN("it", "it", "Italiano (Italian)"),
    DUTCH("nl", "nl", "Nederlands (Dutch)"),
    POLISH("pl", "pl", "Polski (Polish)"),
    SWEDISH("sv", "sv", "Svenska (Swedish)"),
    UKRAINIAN("uk", "uk", "Українська (Ukrainian)"),
    VIETNAMESE("vi", "vi", "Tiếng Việt (Vietnamese)"),
    THAI("th", "th", "ไทย (Thai)")
}

enum class AudioQuality(
    val title: String,
    val description: String,
    @StringRes val titleRes: Int,
    @StringRes val descRes: Int
) {
    HIGH(
        "High Quality (Opus 160 / M4A 256 kbps)",
        "Crisp sound, best audio fidelity",
        R.string.settings_quality_high_title,
        R.string.settings_quality_high_desc
    ),
    MEDIUM(
        "Normal Quality (128 kbps)",
        "Balanced speed & data usage",
        R.string.settings_quality_med_title,
        R.string.settings_quality_med_desc
    ),
    LOW(
        "Data Saver (48 - 70 kbps)",
        "Fastest buffer, minimal data usage",
        R.string.settings_quality_low_title,
        R.string.settings_quality_low_desc
    )
}

enum class AudioSubQuality(
    val parent: AudioQuality,
    val badge: String,
    val subtitleId: String,
    val subtitleEn: String,
    val targetBitrate: Int,
    val preferOpus: Boolean
) {
    HIGH_OPUS_160(
        AudioQuality.HIGH,
        "WebM Opus • ~160 kbps",
        "Kualitas tertinggi YouTube Music (setara 256 kbps AAC)",
        "Highest YouTube Music clarity (itag 251 / 774)",
        160,
        true
    ),
    HIGH_M4A_256(
        AudioQuality.HIGH,
        "M4A AAC • 128–256 kbps",
        "Hardware decoder ramah TWS & hemat baterai (itag 141 / 140)",
        "Hardware decoder friendly & low battery usage (itag 141 / 140)",
        256,
        false
    ),
    MED_M4A_128(
        AudioQuality.MEDIUM,
        "M4A AAC • 128 kbps",
        "Standar seimbang & kompatibilitas tinggi (itag 140)",
        "Balanced standard AAC stream (itag 140)",
        128,
        false
    ),
    MED_OPUS_128(
        AudioQuality.MEDIUM,
        "WebM Opus • ~128 kbps",
        "Karakter vokal & separasi instrumen lebih tajam",
        "Crisp vocal & instrument separation",
        128,
        true
    ),
    LOW_OPUS_70(
        AudioQuality.LOW,
        "WebM Opus • ~70 kbps",
        "Hemat kuota dengan suara tetap jernih (itag 250)",
        "Data saver with clean vocals (itag 250)",
        70,
        true
    ),
    LOW_OPUS_50(
        AudioQuality.LOW,
        "WebM Opus • ~50 kbps",
        "Ultra hemat kuota (itag 249)",
        "Ultra data saver (itag 249)",
        50,
        true
    ),
    LOW_M4A_48(
        AudioQuality.LOW,
        "M4A HE-AAC • ~48 kbps",
        "Buffer paling cepat di sinyal lemah (itag 139)",
        "Fastest buffer on weak mobile signal (itag 139)",
        48,
        false
    );

    companion object {
        fun optionsFor(quality: AudioQuality): List<AudioSubQuality> =
            values().filter { it.parent == quality }

        fun defaultFor(quality: AudioQuality): AudioSubQuality = when (quality) {
            AudioQuality.HIGH -> HIGH_OPUS_160
            AudioQuality.MEDIUM -> MED_M4A_128
            AudioQuality.LOW -> LOW_OPUS_70
        }
    }
}

class SettingsManager private constructor(private val context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    private val _themeMode = MutableStateFlow(loadThemeMode())
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    private val _language = MutableStateFlow(loadLanguage())
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    private val _lyricsLanguage = MutableStateFlow(loadLyricsLanguage())
    val lyricsLanguage: StateFlow<LyricsLanguage> = _lyricsLanguage.asStateFlow()

    private val _audioQuality = MutableStateFlow(loadAudioQuality())
    val audioQuality: StateFlow<AudioQuality> = _audioQuality.asStateFlow()

    private val _audioSubQuality = MutableStateFlow(loadAudioSubQuality())
    val audioSubQuality: StateFlow<AudioSubQuality> = _audioSubQuality.asStateFlow()

    /* Default off: translation uploads lyric lines to third parties,
       so it starts only when the user turns the Translate toggle on
       (README describes it that way). An explicitly stored choice
       is still honoured. */
    private val _autoTranslate = MutableStateFlow(prefs.getBoolean(KEY_AUTO_TRANSLATE, false))
    val autoTranslate: StateFlow<Boolean> = _autoTranslate.asStateFlow()

    /* Automatic lyrics fetching sends track metadata to third parties;
       default on (existing behaviour) but disclosed and opt-out-able. */
    private val _lyricsFetchEnabled = MutableStateFlow(prefs.getBoolean(KEY_LYRICS_FETCH_ENABLED, true))
    val lyricsFetchEnabled: StateFlow<Boolean> = _lyricsFetchEnabled.asStateFlow()

    private val _downloadTreeUri = MutableStateFlow(prefs.getString(KEY_DOWNLOAD_TREE_URI, null))
    val downloadTreeUri: StateFlow<String?> = _downloadTreeUri.asStateFlow()

    private val _downloadSubQuality = MutableStateFlow(loadDownloadSubQuality())
    val downloadSubQuality: StateFlow<AudioSubQuality> = _downloadSubQuality.asStateFlow()

    private fun loadDownloadSubQuality(): AudioSubQuality {
        val name = prefs.getString(KEY_DOWNLOAD_SUB_QUALITY, AudioSubQuality.HIGH_M4A_256.name) ?: AudioSubQuality.HIGH_M4A_256.name
        return try {
            AudioSubQuality.valueOf(name)
        } catch (_: Exception) {
            AudioSubQuality.HIGH_M4A_256
        }
    }

    /* Batch 4: tree URIs the user has since replaced/reset, whose
       persistable grants are deliberately NOT released yet. The
       offline index may still reference documents under them;
       releasing the grant (the old SettingsDialog behaviour)
       made those downloads unreadable and undeletable, orphaning
       the files in the user's folder. OfflineMusicManager
       releases a retained grant only once the loaded index
       provably references nothing under it. */
    fun retainedDownloadTreeUris(): List<String> =
        runCatching {
            prefs.getStringSet(KEY_RETAINED_DOWNLOAD_TREE_URIS, emptySet())
                ?.filter { it.isNotBlank() }
                ?: emptyList()
        }.getOrDefault(emptyList())

    fun forgetRetainedDownloadTreeUri(uri: String) {
        val retained = retainedDownloadTreeUris().toMutableSet()
        if (retained.remove(uri)) {
            prefs.edit()
                .putStringSet(KEY_RETAINED_DOWNLOAD_TREE_URIS, retained)
                .apply()
        }
    }

    /* Returns false when the choice could not be committed, so
       the caller can refuse the change instead of pointing the
       next download at a folder prefs do not agree on. Commit,
       not apply: process death right after picking a folder
       must not resurrect the previous tree (whose grant the old
       code had already released before this write even landed).
       The replaced tree moves to the retained set in the same
       commit; its grant stays alive for the downloads already
       recorded under it. */
    fun setDownloadTreeUri(uri: String?): Boolean {
        val previous = _downloadTreeUri.value
        val retained = retainedDownloadTreeUris().toMutableSet()
        if (!previous.isNullOrBlank() && previous != uri) {
            retained.add(previous)
        }
        if (!uri.isNullOrBlank()) {
            retained.remove(uri)
        }
        val committed = prefs.edit()
            .putString(KEY_DOWNLOAD_TREE_URI, uri)
            .putStringSet(KEY_RETAINED_DOWNLOAD_TREE_URIS, retained)
            .commit()
        if (committed) {
            _downloadTreeUri.value = uri
        }
        return committed
    }

    fun setDownloadSubQuality(subQuality: AudioSubQuality) {
        _downloadSubQuality.value = subQuality
        prefs.edit().putString(KEY_DOWNLOAD_SUB_QUALITY, subQuality.name).apply()
    }

    private fun loadThemeMode(): ThemeMode {
        val name = prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name
        return try {
            ThemeMode.valueOf(name)
        } catch (_: Exception) {
            ThemeMode.SYSTEM
        }
    }

    private fun loadLanguage(): AppLanguage {
        val code = prefs.getString(KEY_LANGUAGE, "") ?: ""
        if (code == "id") return AppLanguage.INDONESIAN
        return AppLanguage.values().firstOrNull { it.code == code } ?: AppLanguage.SYSTEM
    }

    private fun loadLyricsLanguage(): LyricsLanguage {
        val code = prefs.getString(KEY_LYRICS_LANGUAGE, "id") ?: "id"
        return LyricsLanguage.values().firstOrNull { it.deeplCode.equals(code, ignoreCase = true) }
            ?: LyricsLanguage.INDONESIAN
    }

    private fun loadAudioQuality(): AudioQuality {
        val name = prefs.getString(KEY_AUDIO_QUALITY, AudioQuality.HIGH.name) ?: AudioQuality.HIGH.name
        return try {
            AudioQuality.valueOf(name)
        } catch (_: Exception) {
            AudioQuality.HIGH
        }
    }

    private fun loadAudioSubQuality(): AudioSubQuality {
        /* Read the quality once: loadAudioQuality() is also invoked for _audioQuality*/
        /* in the constructor; reading it again here was a double prefs round-trip.*/
        val q = _audioQuality.value
        val defaultSub = AudioSubQuality.defaultFor(q)
        val name = prefs.getString(KEY_AUDIO_SUB_QUALITY, defaultSub.name) ?: defaultSub.name
        return try {
            val parsed = AudioSubQuality.valueOf(name)
            if (parsed.parent == q) parsed else defaultSub
        } catch (_: Exception) {
            defaultSub
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    fun setLanguage(lang: AppLanguage) {
        _language.value = lang
        prefs.edit().putString(KEY_LANGUAGE, lang.code).commit()
        try {
            val locale = resolveEffectiveLocale(lang)
            Locale.setDefault(locale)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val localeManager = context.getSystemService(LocaleManager::class.java)
                if (lang.code.isEmpty()) {
                    localeManager?.applicationLocales = LocaleList.getEmptyLocaleList()
                } else {
                    val tag = if (lang.code == "in") "id" else lang.code
                    localeManager?.applicationLocales = LocaleList.forLanguageTags(tag)
                }
            }
        } catch (_: Throwable) {}
    }

    fun setLyricsLanguage(lang: LyricsLanguage) {
        _lyricsLanguage.value = lang
        prefs.edit().putString(KEY_LYRICS_LANGUAGE, lang.deeplCode).apply()
    }

    fun setAudioQuality(quality: AudioQuality) {
        _audioQuality.value = quality
        val nextSub = if (_audioSubQuality.value.parent == quality) {
            _audioSubQuality.value
        } else {
            AudioSubQuality.defaultFor(quality)
        }
        _audioSubQuality.value = nextSub
        prefs.edit()
            .putString(KEY_AUDIO_QUALITY, quality.name)
            .putString(KEY_AUDIO_SUB_QUALITY, nextSub.name)
            .apply()
    }

    fun setAudioSubQuality(subQuality: AudioSubQuality) {
        _audioQuality.value = subQuality.parent
        _audioSubQuality.value = subQuality
        prefs.edit()
            .putString(KEY_AUDIO_QUALITY, subQuality.parent.name)
            .putString(KEY_AUDIO_SUB_QUALITY, subQuality.name)
            .apply()
    }

    fun setAutoTranslate(enabled: Boolean) {
        _autoTranslate.value = enabled
        prefs.edit().putBoolean(KEY_AUTO_TRANSLATE, enabled).apply()
    }

    fun setLyricsFetchEnabled(enabled: Boolean) {
        _lyricsFetchEnabled.value = enabled
        prefs.edit().putBoolean(KEY_LYRICS_FETCH_ENABLED, enabled).apply()
    }

    fun resolveEffectiveLocale(lang: AppLanguage = _language.value): Locale {
        if (lang == AppLanguage.SYSTEM || lang.code.isEmpty()) {
            val locales = android.content.res.Resources.getSystem().configuration.locales
            val sysLoc = if (!locales.isEmpty) locales.get(0) else null
            return sysLoc ?: Locale.getDefault()
        }
        return if (lang.code == "in" || lang.code == "id") {
            Locale("in", "ID")
        } else {
            Locale(lang.code)
        }
    }

    fun createLocalizedContext(base: Context, lang: AppLanguage = _language.value): Context {
        return try {
            val locale = resolveEffectiveLocale(lang)
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            base.createConfigurationContext(config)
        } catch (_: Throwable) {
            base
        }
    }

    fun getLocalizedString(@StringRes resId: Int, vararg formatArgs: Any): String {
        val localizedCtx = createLocalizedContext(context)
        return try {
            if (formatArgs.isEmpty()) {
                localizedCtx.getString(resId)
            } else {
                localizedCtx.getString(resId, *formatArgs)
            }
        } catch (_: Throwable) {
            context.getString(resId)
        }
    }

    fun getEffectiveHlAndGl(): Pair<String, String> {
        val lang = _language.value
        if (lang != AppLanguage.SYSTEM && lang.hlCode.isNotEmpty()) {
            return Pair(lang.hlCode, lang.glCode)
        }
        val sys = resolveEffectiveLocale(AppLanguage.SYSTEM)
        val l = sys.language.lowercase()
        return when (l) {
            "in", "id" -> Pair("id", "ID")
            "ja" -> Pair("ja", "JP")
            "ko" -> Pair("ko", "KR")
            "zh" -> Pair("zh-CN", "SG")
            "es" -> Pair("es", "ES")
            "fr" -> Pair("fr", "FR")
            "de" -> Pair("de", "DE")
            "pt" -> Pair("pt", "BR")
            "ru" -> Pair("ru", "RU")
            "ar" -> Pair("ar", "SA")
            else -> Pair("en", "US")
        }
    }

    /* Efficiency #10: every cache directory the app creates, in one
       place so size and clear can never drift apart again. This now
       includes exo_stream_cache (the largest, up to 128 MB) and the
       current lyrics_cache_v10 plus all older lyrics versions, which
       the old lists missed. http_cache/image_cache are owned by
       OkHttp/Coil: they count toward size, but clearing goes through
       their own APIs below instead of deleting files under an open
       cache. */
    private fun cacheDirs(includeManaged: Boolean): List<File> {
        val names = mutableListOf(
            "exo_stream_cache",
            "lyrics_cache_v10",
            "lyrics_cache_v9",
            "lyrics_cache_v8",
            "lyrics_cache_v7",
            "lyrics_cache_v6",
            "lyrics_cache_v5",
            "lyrics_cache_v4",
            "lyrics_cache_v3",
            "lyrics_cache_v2",
            "lyrics_cache_v1",
            "lyrics_cache"
        )
        if (includeManaged) {
            names.add("http_cache")
            names.add("image_cache")
        }
        return names.map { File(context.cacheDir, it) }
    }

    fun getCacheSizeBytes(): Long {
        var total = 0L
        try {
            cacheDirs(includeManaged = true).forEach { dir ->
                if (dir.exists()) {
                    total += calculateDirSize(dir)
                }
            }
        } catch (_: Exception) {}
        return total
    }

    private fun calculateDirSize(dir: File): Long {
        var bytes = 0L
        dir.listFiles()?.forEach { file ->
            bytes += if (file.isDirectory) calculateDirSize(file) else file.length()
        }
        return bytes
    }

    suspend fun getFormattedCacheSizeAsync(): String = withContext(Dispatchers.IO) {
        val bytes = getCacheSizeBytes()
        if (bytes <= 0) return@withContext "0.0 MB"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        String.format("%.1f MB", mb)
    }

    fun getFormattedCacheSize(): String {
        val bytes = getCacheSizeBytes()
        if (bytes <= 0) return "0.0 MB"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format("%.1f MB", mb)
    }

    suspend fun clearCacheAsync(): Boolean = withContext(Dispatchers.IO) {
        clearCacheInternal()
    }

    fun clearCache(): Boolean {
        /* Synchronous variant kept for compatibility. Prefer clearCacheAsync() from*/
        /* callers: this performs disk I/O (listFiles/deleteRecursively) and Coil cache*/
        /* clearing and should not run on the main thread.*/
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            android.util.Log.w("SettingsManager", "clearCache() called on main thread; prefer clearCacheAsync()")
        }
        return clearCacheInternal()
    }

    private fun clearCacheInternal(): Boolean {
        return try {
            /* Contents only, journal/lock files preserved: exo_stream_cache
               may still be open in PlaybackService's SimpleCache, and
               deleting its journal under it would corrupt the index.
               Span files removed under the open cache surface as cache
               misses (FLAG_IGNORE_CACHE_ON_ERROR), not playback errors. */
            cacheDirs(includeManaged = false).forEach { dir ->
                if (dir.exists()) {
                    dir.listFiles()?.forEach { file ->
                        if (file.name != "journal" && !file.name.endsWith(".lock")) {
                            file.deleteRecursively()
                        }
                    }
                }
            }
            runCatching {
                val loader = coil.Coil.imageLoader(context)
                loader.memoryCache?.clear()
                loader.diskCache?.clear()
            }
            runCatching {
                /* Ensure extractor init first: calling
                   KuroDownloader.getInstance() before KuroApp's init
                   thread ran used to create the cache-less instance
                   and lock http_cache out for the process lifetime.
                   ensureNewPipeInitialized waits for (or performs)
                   that init with a context, so the downloader being
                   cleared always has its cache attached. */
                com.ayashii.kuro.KuroApp.ensureNewPipeInitialized(context)
                com.ayashii.kuro.data.remote.KuroDownloader
                    .init(context)
                    .clearHttpCache()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val PREF_NAME = "kuro_settings"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_LANGUAGE = "app_language"
        private const val KEY_LYRICS_LANGUAGE = "lyrics_target_language"
        private const val KEY_AUDIO_QUALITY = "audio_quality"
        private const val KEY_AUDIO_SUB_QUALITY = "audio_sub_quality"
        private const val KEY_AUTO_TRANSLATE = "lyrics_auto_translate"
        private const val KEY_LYRICS_FETCH_ENABLED = "lyrics_fetch_enabled"
        private const val KEY_DOWNLOAD_TREE_URI = "download_tree_uri"
        private const val KEY_RETAINED_DOWNLOAD_TREE_URIS =
            "retained_download_tree_uris"
        private const val KEY_DOWNLOAD_SUB_QUALITY = "download_sub_quality"

        @Volatile
        private var instance: SettingsManager? = null

        fun init(context: Context): SettingsManager {
            return instance ?: synchronized(this) {
                val safeCtx = context.applicationContext ?: context
                instance ?: SettingsManager(safeCtx).also { instance = it }
            }
        }

        fun getInstance(): SettingsManager {
            return checkNotNull(instance) { "SettingsManager must be initialized before use" }
        }
    }
}
