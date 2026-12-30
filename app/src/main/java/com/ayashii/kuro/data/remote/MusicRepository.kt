package com.ayashii.kuro.data.remote

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import com.ayashii.kuro.KuroApp
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.cache.HistoryStore
import com.ayashii.kuro.data.model.ArtworkUrls
import com.ayashii.kuro.data.model.CommentsResult
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.HomeSectionType
import com.ayashii.kuro.data.model.PlaylistBrowseDetails
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.model.YtmComment
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.util.concurrent.atomic.AtomicInteger

data class ResolvedStream(
    val url: String,
    val mimeType: String? = null
)

/* Result of a user-playlist sync fetch. [complete] is true only when the
   account's playlist enumeration finished and every candidate playlist was
   fetched successfully within the sync caps, so the caller may reconcile
   deletions. A partial result must only be upserted.
   [accountFingerprint]/[accountGeneration] identify the account session
   the fetch started under; the writer (PlaylistManager) re-checks them
   at write time so a result fetched for a previous account is never
   written into the next account's library. Null on a failed/empty
   result that carries no account data. */
data class UserPlaylistsSync(
    val playlists: List<Triple<String, String, List<Track>>>,
    val complete: Boolean,
    val accountFingerprint: String? = null,
    val accountGeneration: Long? = null
)

class MusicRepository {

    /* Lazy (batch 6 follow-up): touching ServiceList runs the clinit of
       every NewPipe service. The repository is created for the first
       frame, but the extractor is only needed when a stream, related
       tracks, comments or a fallback search actually resolves, so defer
       that class loading to first extractor use. Every use site calls
       ensureExtractorReady() first, which also guarantees
       NewPipe.init() has run (KuroApp starts it on a background thread;
       without the wait an early resolve could race that init). */
    private val service by lazy { ServiceList.YouTube }
    private val CACHE_EXPIRY_MS = 20 * 60 * 1000L
    /* Full home loads (with explore rails) stay fresh 5 min, matching the
       ViewModel foreground reload window. Refresh results are narrower
       (no explore), so they are cached for a shorter window: long enough
       that a foreground/language reload right after a pull-to-refresh
       does not refetch, short enough that the explore rails return on
       the next real load. */
    private val HOME_CACHE_TTL = 5 * 60 * 1000L
    private val HOME_REFRESH_CACHE_TTL = 2 * 60 * 1000L
    private val SEARCH_CACHE_TTL = 5 * 60 * 1000L
    /* Per-params search components, suggestions and mood/explore
       shelves share the same 5 min freshness window as the merged
       search/home caches, so no layer can serve content older than
       the window the UI already promises. */
    private val SEARCH_COMPONENT_CACHE_TTL = 5 * 60 * 1000L
    private val SUGGESTIONS_CACHE_TTL = 5 * 60 * 1000L
    private val SHELVES_CACHE_TTL = 5 * 60 * 1000L
    private val RADIO_CACHE_TTL = 30 * 60 * 1000L

    /* Run-3 #17: thread-safe countdown shared by every fetch in
       one playlist sync run, including the parallel chunk fetches.
       tryAcquire claims one authenticated browse request. */
    private class SyncRequestBudget(limit: Int) {
        private val remaining = AtomicInteger(limit)

        fun tryAcquire(): Boolean = remaining.getAndDecrement() > 0

        val exhausted: Boolean
            get() = remaining.get() <= 0
    }

    companion object {
        private const val YTM_CLIENT_NAME = "WEB_REMIX"
        private const val YTM_CLIENT_VERSION = "1.20260401.01.00"
        private const val YTM_USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

        private const val YTM_PARAMS_SONGS = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="
        private const val YTM_PARAMS_VIDEOS = "EgWKAQJQAWoKEAkQBRAKEAMQBA=="
        private const val YTM_PARAMS_ALBUMS = "EgWKAQIYAWoKEAkQBRAKEAMQBA=="
        private const val YTM_PARAMS_ARTISTS = "EgWKAQIgAWoKEAkQBRAKEAMQBA=="
        private const val YTM_PARAMS_PLAYLISTS = "EgWKAQIoAWoKEAkQBRAKEAMQBA=="

        /* Home feed continuation depth (efficiency #4): initial load and
           pull-to-refresh both stop after 3 continuation pages. A cold
           start used to page 8 deep (home + explore + 8 continuations =
           up to 10 /browse calls before the first screen settled); the
           first pages already fill the visible shelves. */
        private const val MAX_CONT_PAGES_INITIAL = 3
        private const val MAX_CONT_PAGES_REFRESH = 3

        /* Hard bounds for one playlist sync run, so a malicious or broken
           browse response cannot fan out into unbounded authenticated
           fetches or accumulate unbounded tracks in memory. */
        private const val MAX_SYNCED_PLAYLISTS = 100
        private const val MAX_SYNCED_TRACKS_PER_PLAYLIST = 5_000
        private const val MAX_SYNCED_TRACKS_TOTAL = 20_000
        /* Run-3 #17 aggregate request budget for one whole sync
           run (enumeration + every playlist page), shared across
           the parallel chunk fetches. The per-playlist page cap
           alone allowed ~100 x 50 authenticated fetches when
           pages yielded no new tracks. 400 is still generous: a
           full 20,000-track sync at ~100 tracks per page needs
           roughly 200-300 requests. Exhaustion marks the run
           incomplete and omits unfinished playlists, so existing
           local copies are preserved (partial-sync path). */
        private const val MAX_SYNC_REQUESTS_TOTAL = 400
        private const val MAX_LIKED_TRACKS = 10_000

        /* Hard cap for InnerTube JSON bodies (search/browse/next/comments/
           player). Real responses are a few MB at most; anything past this
           is treated as a fetch failure instead of being buffered whole.
           8 MB (efficiency #3) still leaves generous headroom over real
           payloads while halving the worst-case buffer + DOM parse on
           low-RAM devices. */
        private const val MAX_INNERTUBE_BYTES = 8L * 1024L * 1024L

        /* Pre-parse DOM budget (run-2 #48): the byte cap alone admits
           millions of empty objects / flat entries, which org.json
           materializes as millions of HashMap/list nodes before any
           collection cap can apply. JsonGuard's node count bounds
           the DOM directly; half the old structural-token budget
           (nodes run at roughly half the { } [ ] , : token count)
           while staying well above real InnerTube payloads (a few
           MB at most, with far lower node density than a crafted
           minified body). Over-budget bodies are a fetch failure,
           exactly like an over-size body. */
        private const val MAX_JSON_NODES = 375_000

        /* Per-response collection caps (run-2 #17/#62). Real shelves,
           search pages and queues are far smaller; these bounds keep
           parsing and the shelf variant dedup (quadratic in kept
           tracks) cheap on low-end devices even for a crafted body
           that passes the DOM budget above. */
        private const val MAX_HOME_SECTIONS_PER_RESPONSE = 24
        private const val MAX_HOME_SECTIONS_EXAMINED = 64
        private const val MAX_HOME_SECTIONS_TOTAL = 64
        /* Continuation paging stops once 12 sections are in hand:
           the home UI renders at most 6 shelves (MAX_HOME_SHELVES),
           so 12 already gives personalization a 2x pool for dedup
           and shelf rotation. Paging on toward the 64 cap only
           downloaded shelves that could never be shown. The initial
           response and the explore rails are unaffected. */
        private const val MAX_HOME_SECTIONS_BEFORE_CONTINUATION = 12
        private const val MAX_HOME_ITEMS_PER_SHELF = 96
        private const val MAX_HOME_TRACKS_PER_SHELF = 48
        private const val MAX_SEARCH_TRACKS = 256
        private const val MAX_SEARCH_ITEMS_EXAMINED = 512
        private const val MAX_WATCH_QUEUE_TRACKS = 1_000
        private const val MAX_WATCH_QUEUE_ITEMS_EXAMINED = 2_000
        private const val MAX_BROWSE_TRACKS = 2_000
        private const val MAX_BROWSE_ITEMS_PER_PAGE = 1_000
        private const val MAX_SYNC_ITEMS_PER_PAGE = 6_000
        private const val MAX_SUGGESTIONS = 20
        private const val MAX_SUGGESTION_CHARS = 200
        private const val MAX_MOOD_CHIPS = 64

        /* Per-field caps for server-supplied track strings (#62):
           title matches the Rust parser's 512-char clean_title cap;
           artist/thumbnail/id caps are generous over real values.
           Over-long thumbnail/id values are dropped, not truncated,
           because a truncated URL/id is simply broken. */
        private const val MAX_TRACK_TITLE_CHARS = 512
        private const val MAX_TRACK_ARTIST_CHARS = 256
        private const val MAX_TRACK_ID_CHARS = 256
        private const val MAX_THUMBNAIL_URL_CHARS = 2_048
        private const val MAX_RUNS_TEXT_CHARS = 8_192
        private const val MAX_RUNS_EXAMINED = 128
        private const val MAX_CONTINUATION_TOKEN_CHARS = 8_192

        /* visitorData is replayed as a header and in payloads (#19);
           real values are a few hundred header-safe characters. */
        private const val MAX_VISITOR_DATA_CHARS = 1_024

        /* Comments (#18/#20): the caller tries at most 3 continuation
           tokens and the sheet renders the whole list, so both the
           token walk and the published comments are bounded. */
        private const val MAX_COMMENT_TOKENS = 3
        private const val MAX_COMMENT_TOKEN_NODES = 20_000
        private const val MAX_COMMENTS = 200
        private const val MAX_COMMENT_TEXT_CHARS = 5_000
        private const val MAX_COMMENT_AUTHOR_CHARS = 200
        private const val MAX_COMMENT_META_CHARS = 100
        private const val MAX_COMMENT_ID_CHARS = 256
        /* Outgoing draft cap (audit run-2 #26), matching the platform
           comment limit and the sheet's field cap; enforced again here
           so no caller can send an oversized request body. */
        private const val MAX_COMMENT_DRAFT_CHARS = 10_000

        /* After a failed visitorData fetch, concurrent/nearby callers
           return null immediately instead of serially retrying the same
           failing request (single-flight lock below). */
        private const val VISITOR_DATA_FAILURE_BACKOFF_MS = 30_000L

        private val THUMB_WH_CHECK_REGEX = Regex("=w\\d+-h\\d+")
        private val THUMB_WH_REGEX = Regex("=w\\d+-h\\d+[^&?]*")
        private val THUMB_S_CHECK_REGEX = Regex("=s\\d+")
        private val THUMB_S_REGEX = Regex("=s\\d+[^&?]*")
        private val THUMB_EQ_REGEX = Regex("=[^=]*$")
        /* Accepts m:ss, mm:ss, mmm:ss and h:mm:ss with zero-padded seconds.*/
        /* Minutes may run past 99 (long mixes, podcasts), so 100:23 must parse*/
        /* to 6023 seconds instead of collapsing to 0 and desyncing progress and*/
        /* lyric timing. Seconds stay two digits so a lone rating like "4.5"*/
        /* (normalized to "4:5") is still rejected as junk.*/
        private val DURATION_TEXT_REGEX = Regex("^\\d{1,3}:\\d{2}(?::\\d{2})?$")

        /* Radio fallback demote (cermin penalti Rust): kata kunci judul
           varian yang biasanya bukan rekaman studio aslinya. Tokenisasi
           per kata supaya "alive"/"discover" tidak ikut kena "live"/"cover". */
        private val RADIO_TITLE_TOKEN_SPLIT_REGEX = Regex("[^\\p{L}\\p{N}]+")
        private val RADIO_TITLE_KEYWORDS = setOf(
            "cover", "live", "nightcore", "karaoke", "remix"
        )

        private val METADATA_TYPE_LABELS = setOf(
            "song", "video", "lagu", "video musik", "music video", "single",
            "album", "ep", "episode", "podcast", "playlist", "artist", "artis",
            "•", "·", "-", "|", "explicit", "e"
        )

        private val streamUrlCache = LruCache<String, Pair<String, Long>>(60)
        /* Keys of comment posts currently in flight, so a double-tap (or a
           second caller) cannot submit the same comment twice. */
        private val inFlightCommentPosts = HashSet<String>()

        /* Home cache entry; [fromRefresh] entries are narrower (the
           refresh path skips FEmusic_explore) and get a shorter TTL.
           [key] binds the entry to the language/region and account
           it was fetched for: a language or account change must
           never be served the previous entry from cache, even if
           an invalidation was missed. */
        private class HomeCacheEntry(
            val sections: List<HomeSection>,
            val storedAtMs: Long,
            val fromRefresh: Boolean,
            val key: String
        )

        private var homeCache: HomeCacheEntry? = null
        private val homeCacheLock = Any()
        private val searchCache = LruCache<String, Pair<List<Track>, Long>>(30)
        /* Per-params search components (songs/general/videos plus the
           category filters), keyed by account generation + gl +
           normalized query + params. searchTracks fires three of
           these per query and searchByCategoryFilter re-asks for one
           of them, so sharing the components means switching to the
           Songs/Videos chip (or back) within the TTL costs no extra
           /search POST. 12 entries = four full queries' components.
           Only non-empty results are stored: an empty component is
           usually a failed request and must stay retryable. */
        private val searchComponentCache =
            LruCache<String, Pair<List<Track>, Long>>(12)
        /* Suggestions keyed by account generation + hl/gl + normalized
           query: they embed the account's search history, so the
           generation in the key (plus eviction in invalidateHomeCache
           on account/language change) keeps one account's history
           suggestions from ever being served to the next. */
        private val suggestionsCache =
            LruCache<String, Pair<List<String>, Long>>(20)
        /* Mood (filterParams) and explore (browseId) shelves, keyed
           by the home cache key (language/region + account) plus the
           params/browseId. Only the last few chips are kept: tapping
           back to a recent mood/explore within the TTL is free,
           without retaining every shelf list the user ever opened.
           Only non-empty results are stored. */
        private val shelvesCache =
            LruCache<String, Pair<List<HomeSection>, Long>>(3)
        /* Slightly larger pool so an ongoing playlist fetch doesn't evict the*/
        /* radio queue entries of the currently playing track.*/
        private val radioCache = LruCache<String, Pair<List<Track>, Long>>(100)
        /* Efficiency #5: resolved best-thumbnail URL per track id, so
           replaying a track does not repeat the maxresdefault HEAD
           probe. The answer for a given video id does not change. */
        private val bestThumbnailCache = LruCache<String, String>(200)

        /* Run-3 #35: account fingerprint the extractor http_cache was
           last evicted for (null = anonymous / not yet evicted).
           invalidateHomeCache evicts that cache only when this
           changes, so like toggles and language changes -- which also
           invalidate -- do not throw away the extractor cache. */
        @Volatile
        private var httpCacheEvictedForFingerprint: String? = null

        /* Single-flight radio fetches (efficiency #15): the ViewModel and
           PlaybackService routinely ask for the same track's radio at the
           same time. Keyed by account generation + cache key so work is
           never shared across accounts. The Deferred lives in
           [repositoryScope], not in a caller's job: one caller cancelling
           does not kill the fetch for the others, and the result still
           lands in radioCache for the next caller. */
        private val repositoryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val radioInFlight = HashMap<String, Deferred<List<Track>>>()
        /* Efisiensi batch 1: single-flight resolve stream, pola sama radio. */
        private val streamInFlight = HashMap<String, Deferred<String?>>()

        private val VISITOR_DATA_REGEX = Regex("\"VISITOR_DATA\"\\s*:\\s*\"([^\"]{16,$MAX_VISITOR_DATA_CHARS})\"")

        @Volatile
        private var cachedVisitorData: String? = null

        /* Single-flight guard for ensureVisitorData(): search alone fires
           three parallel requests that each used to fetch visitorData. */
        private val visitorDataLock = Any()

        @Volatile
        private var lastVisitorDataFailureAtMs = -VISITOR_DATA_FAILURE_BACKOFF_MS

        /* Application context captured from whichever caller provides
           one (ViewModel, PlaybackService, widget). Only used to run
           KuroApp.ensureNewPipeInitialized() before extractor use.
           When no caller provided one — service/widget cold start
           with no ViewModel ever created — ensureExtractorReady
           falls back to the context KuroApp captured in onCreate,
           so extractor init never depends on a ViewModel existing. */
        @Volatile
        private var appContext: Context? = null

        @Volatile
        private var INSTANCE: MusicRepository? = null

        fun getInstance(context: Context? = null): MusicRepository {
            /* Never overwrite a captured context with null (a Service
               passed before attach has a null applicationContext). */
            context?.applicationContext?.let { appContext = it }
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: MusicRepository().also { INSTANCE = it }
            }
        }
    }

    /* Account-session generation helpers. Every personalized fetch/write
       captures the generation at start; cache writes and remote writes are
       dropped when it no longer matches, so work started under a previous
       account cannot repopulate caches or act for the next account. Null
       means AuthManager was not initialized (should not happen after
       Application.onCreate) and is treated as "cannot tell". */
    private fun accountGenerationOrNull(): Long? = runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountGeneration()
    }.getOrNull()

    private fun isGenerationCurrent(generation: Long?): Boolean =
        generation == null || accountGenerationOrNull() == generation

    /* Single entry point for parsing an untrusted InnerTube body
       (run-2 #21/#22/#48). JsonGuard rejects nesting deep enough to
       overflow org.json's recursive parser (StackOverflowError is an
       Error, so catch (Exception) at call sites never stopped it);
       JsonGuard's node scan then bounds DOM amplification from
       millions of tiny nodes inside the byte cap; the parse itself
       still catches StackOverflowError as defense in depth. Returns
       null on any rejection, which every call site already treats
       as a fetch failure. */
    private fun parseInnerTubeJson(text: String): org.json.JSONObject? {
        /* One combined scan for depth + node budget instead of two
           passes over a multi-MB body. */
        if (text.isBlank() ||
            JsonGuard.exceeds(text, JsonGuard.MAX_JSON_DEPTH, MAX_JSON_NODES)
        ) return null
        return try {
            org.json.JSONObject(text)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null
        }
    }

    /* Charset allowlist for server-supplied ids (run-3 #14). Real
       YouTube video ids, playlist ids (PL/RD/OLAK5uy_/LL/...) and
       browse ids (VL/UC/MPREb_/FEmusic_.../MPLAUC...) are all drawn
       from [A-Za-z0-9_-], so rejecting anything else at this boundary
       cannot break a legitimate id, while percent-encoding would keep
       a bogus id alive in JSON payloads, cache keys and filenames.
       An invalid track id drops the track; an invalid browse/playlist
       id is dropped as a field only, so a valid song keeps playing.
       Stored tracks from older versions are not re-validated here
       (they never pass through sanitizeTrack on load); the URL
       interpolation sites that can still see them guard separately. */
    private fun isValidRemoteId(id: String): Boolean =
        id.isNotEmpty() && id.length <= MAX_TRACK_ID_CHARS && id.all { c ->
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '-' || c == '_'
        }

    /* Bounds server-supplied track fields at the repository boundary
       (#62). Applied to native-parser results too: the Rust side
       caps title but not artist/thumbnail, and its track list is
       already materialized by the time it reaches here, so this
       bounds what is retained/cached/rendered, not that unpack. */
    private fun sanitizeTrack(track: Track): Track? {
        if (!isValidRemoteId(track.id)) return null
        val browseId = track.browseId?.takeIf { isValidRemoteId(it) }
        val playlistId = track.playlistId?.takeIf { isValidRemoteId(it) }
        val artistBrowseId = track.artistBrowseId?.takeIf { isValidRemoteId(it) }
        val thumb = track.thumbnailUrl.takeIf { it.length <= MAX_THUMBNAIL_URL_CHARS }.orEmpty()
        /* Rebuild the URL canonically from the validated ids instead
           of trusting the supplied one (run-3 #14): an extractor or
           InnerTube url can carry extra query parameters the app
           never intended to replay or share. A track whose own id is
           its playlist/browse id is a collection/artist entry and
           keeps a playlist URL; any other track is a video. */
        val url = if (track.id == browseId || track.id == playlistId) {
            "https://music.youtube.com/playlist?list=${playlistId ?: browseId ?: track.id}"
        } else {
            "https://www.youtube.com/watch?v=${track.id}"
        }
        return track.copy(
            url = url,
            title = track.title.take(MAX_TRACK_TITLE_CHARS),
            artist = track.artist.take(MAX_TRACK_ARTIST_CHARS),
            thumbnailUrl = thumb,
            browseId = browseId,
            playlistId = playlistId,
            artistBrowseId = artistBrowseId
        )
    }

    private fun sanitizeTracks(tracks: List<Track>, maxTracks: Int): List<Track> =
        tracks.asSequence().take(maxTracks).mapNotNull { sanitizeTrack(it) }.toList()

    /* Header-safe visitorData (#19): bounded length and a charset
       that can never break out of the X-Goog-Visitor-Id header or
       the JSON payload. Anything else is treated as a failed fetch
       and never cached. */
    private fun validatedVisitorData(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.length < 16 || value.length > MAX_VISITOR_DATA_CHARS) return null
        val safe = value.all { c ->
            c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '-' || c == '_' || c == '.' || c == '%' || c == '+' ||
                c == '=' || c == '/'
        }
        return if (safe) value else null
    }

    /* A 400 from an InnerTube endpoint that carried our visitorData
       may mean the cached value went stale/invalid; drop it so the
       next request refetches instead of replaying it all session.
       Only clears the exact value that was sent, never a fresher
       one another caller already fetched. */
    private fun invalidateVisitorDataIfCurrent(used: String?) {
        if (used.isNullOrBlank()) return
        synchronized(visitorDataLock) {
            if (cachedVisitorData == used) cachedVisitorData = null
        }
    }

    /* Must run before any `service`/StreamInfo/CommentsInfo access:
       waits for (or performs) the one-time NewPipe.init() that KuroApp
       starts on a background thread, so an early resolve cannot race it
       and fail with an uninitialized extractor. No-op once initialized.
       Works without a ViewModel: falls back to the application context
       KuroApp captured in onCreate, which precedes any service/widget
       cold start. */
    private fun ensureExtractorReady() {
        val ctx = appContext ?: KuroApp.applicationContextOrNull()
        if (ctx != null) {
            appContext = ctx
            KuroApp.ensureNewPipeInitialized(ctx)
        } else {
            KuroApp.ensureNewPipeInitialized()
        }
    }

    /* Clears every personalized cache, not just home/search: signed stream
       URLs, personalized radio queues, visitor data and home chip tokens
       are all account-scoped and must not survive logout/account switch. */
    fun invalidateHomeCache() {
        synchronized(homeCacheLock) {
            homeCache = null
        }
        synchronized(searchCache) {
            searchCache.evictAll()
        }
        synchronized(searchComponentCache) {
            searchComponentCache.evictAll()
        }
        /* Suggestions carry account search history and mood/explore
           shelves are account/language-scoped: neither survives an
           account or language change. */
        synchronized(suggestionsCache) {
            suggestionsCache.evictAll()
        }
        synchronized(shelvesCache) {
            shelvesCache.evictAll()
        }
        synchronized(radioCache) {
            radioCache.evictAll()
        }
        synchronized(streamUrlCache) {
            streamUrlCache.evictAll()
        }
        /* Run-3 #16: a poisoned/wrong best-thumbnail entry must not
           survive an account switch (it is keyed by track id alone). */
        synchronized(bestThumbnailCache) {
            bestThumbnailCache.evictAll()
        }
        /* Run-3 #35: evict the extractor http_cache when the account
           changed since the last eviction, so a response fetched
           under the previous account (e.g. the cookie-bearing
           liked-playlist GET, if it was cacheable) cannot be served
           to the next account. Cookie-bearing extractor requests
           also bypass the cache outright in KuroDownloader; this
           eviction additionally purges entries stored before that
           bypass existed. evictAll() is disk IO and callers may be
           on the main thread, so it runs on repositoryScope. */
        val fingerprint = runCatching {
            com.ayashii.kuro.data.auth.AuthManager.getInstance()
                .currentAccountFingerprint()
        }.getOrNull()
        if (fingerprint != httpCacheEvictedForFingerprint) {
            httpCacheEvictedForFingerprint = fingerprint
            repositoryScope.launch(Dispatchers.IO) {
                runCatching { KuroDownloader.getInstance().clearHttpCache() }
            }
        }
        cachedVisitorData = null
        /* A new account/session must be able to fetch visitorData right
           away, not sit out the previous session's failure backoff. */
        lastVisitorDataFailureAtMs = -VISITOR_DATA_FAILURE_BACKOFF_MS
        homeChipTokens = emptyMap()
    }

    /* Single-flight (efficiency #15): the first caller fetches while
       holding the lock, everyone else waits and then reads the cache,
       instead of up to three parallel sw.js_data downloads per search.
       A failure arms a short backoff so waiters return null immediately
       rather than serially retrying the same failing request.
       Run-3 #15/#36: the fetch runs on apiClient, whose total
       callTimeout bounds how long the lock can be held by a slow-drip
       response, and redirect hops are validated against the InnerTube
       allowlist before connecting, so this anonymous request can no
       longer be bounced to a cleartext/private host whose body would
       then be parsed and cached as visitorData. */
    private fun ensureVisitorData(): String? {
        cachedVisitorData?.let { return it }
        synchronized(visitorDataLock) {
            cachedVisitorData?.let { return it }
            if (SystemClock.elapsedRealtime() - lastVisitorDataFailureAtMs <
                VISITOR_DATA_FAILURE_BACKOFF_MS
            ) {
                return null
            }
            val generation = accountGenerationOrNull()
            val fetched = try {
                val req = okhttp3.Request.Builder()
                    .url("https://music.youtube.com/sw.js_data")
                    .header("User-Agent", YTM_USER_AGENT)
                    .header("Referer", "https://music.youtube.com/")
                    .build()
                HttpClientProvider.apiClient
                    .executeWithValidatedRedirects(req, TrustedHosts::isInnerTubeUrl)
                    .use { resp ->
                    if (!resp.isSuccessful) {
                        null
                    } else {
                        val raw = resp.body.readStringCapped(MAX_INNERTUBE_BYTES).orEmpty()
                        validatedVisitorData(
                            VISITOR_DATA_REGEX.find(raw)?.groupValues?.getOrNull(1)
                        ) ?: validatedVisitorData(
                            Regex("\"visitorData\"\\s*:\\s*\"([^\"]{16,$MAX_VISITOR_DATA_CHARS})\"")
                                .find(raw)?.groupValues?.getOrNull(1)
                        )
                    }
                }
            } catch (_: Exception) {
                null
            }
            if (!fetched.isNullOrBlank()) {
                if (!isGenerationCurrent(generation)) return null
                cachedVisitorData = fetched
                return fetched
            }
            /* A failure under a since-switched account must not back off
               the new account's first fetch. */
            if (isGenerationCurrent(generation)) {
                lastVisitorDataFailureAtMs = SystemClock.elapsedRealtime()
            }
            return null
        }
    }

    /* Home cache key: effective language/region + account identity.
       Generation changes on login/logout/switch; the fingerprint
       distinguishes accounts even if a generation were ever reused. */
    private fun homeCacheKey(generation: Long?): String {
        val (hlCode, glCode) = resolveHlGl()
        val fingerprint = runCatching {
            com.ayashii.kuro.data.auth.AuthManager.getInstance()
                .currentAccountFingerprint()
        }.getOrNull().orEmpty()
        return "$hlCode|$glCode|${generation ?: -1L}|$fingerprint"
    }

    private fun resolveHlGl(): Pair<String, String> {
        return try {
            com.ayashii.kuro.data.settings.SettingsManager.getInstance().getEffectiveHlAndGl()
        } catch (_: Throwable) {
            Pair("en", "US")
        }
    }

    private fun getLocString(resId: Int, fallback: String): String {
        return try {
            com.ayashii.kuro.data.settings.SettingsManager.getInstance().getLocalizedString(resId)
        } catch (_: Throwable) {
            fallback
        }
    }

    private fun cleanTrackTitle(raw: String): String {
        /* Cap before the native clean so a megabyte title is never
           copied through JNI just to be truncated afterwards. */
        return com.ayashii.kuro.data.native.KuroNativeCore
            .sanitizeTitle(raw.take(MAX_TRACK_TITLE_CHARS))
    }

    fun upgradeThumbnailUrl(rawUrl: String): String {
        if (rawUrl.isBlank()) return rawUrl
        /* Over-long artwork URLs are dropped, not regex-rewritten:
           the rewrites below scan/copy the whole string. */
        if (rawUrl.length > MAX_THUMBNAIL_URL_CHARS) return ""
        var u = rawUrl.trim()
        if (u.startsWith("//")) {
            u = "https:$u"
        }
        if (u.contains("googleusercontent.com")) {
            val queryIdx = u.indexOf('?')
            val pathPart = if (queryIdx >= 0) u.substring(0, queryIdx) else u
            val queryPart = if (queryIdx >= 0) u.substring(queryIdx) else ""
            val resizedPath = if (pathPart.contains(THUMB_WH_CHECK_REGEX)) {
                pathPart.replace(THUMB_WH_REGEX, "=w1080-h1080-l90-rj")
            } else if (pathPart.contains(THUMB_S_CHECK_REGEX)) {
                pathPart.replace(THUMB_S_REGEX, "=w1080-h1080-l90-rj")
            } else if (pathPart.contains("=")) {
                pathPart.replace(THUMB_EQ_REGEX, "=w1080-h1080-l90-rj")
            } else {
                "$pathPart=w1080-h1080-l90-rj"
            }
            return resizedPath + queryPart
        }
        if (u.contains("ytimg.com")) {
            return u
                .replace("/default.jpg", "/hqdefault.jpg")
                .replace("/default.webp", "/hqdefault.webp")
                .replace("/mqdefault.jpg", "/hqdefault.jpg")
                .replace("/mqdefault.webp", "/hqdefault.webp")
        }
        return u
    }

    /* Best-effort artwork upgrade. Callers must not await this before
       starting playback (efficiency #5): the HEAD probe below can take
       seconds on a slow network, so PlaybackService publishes the
       track with its existing thumbnail and applies this result
       asynchronously when it lands. */
    suspend fun resolveBestThumbnail(track: Track): String = withContext(Dispatchers.IO) {
        if (track.id.isNotBlank()) {
            synchronized(bestThumbnailCache) {
                bestThumbnailCache.get(track.id)?.let { return@withContext it }
            }
        }
        val upgraded = upgradeThumbnailUrl(track.thumbnailUrl)
        val alreadyHighRes = upgraded.contains("googleusercontent.com") ||
            upgraded.contains("=w1080") ||
            upgraded.contains("maxresdefault")
        var best = upgraded
        var cacheable = alreadyHighRes
        if (!alreadyHighRes && upgraded.contains("ytimg.com") &&
            isValidRemoteId(track.id) && track.id.length <= 20
        ) {
            val maxres = "https://i.ytimg.com/vi/${track.id}/maxresdefault.jpg"
            try {
                val req = okhttp3.Request.Builder()
                    .url(maxres)
                    .head()
                    .header("User-Agent", "Mozilla/5.0")
                    .build()
                val client = HttpClientProvider.apiClient
                /* Cancellable: skipping the track aborts the probe
                   instead of letting it run to the socket timeout.
                   Redirect hops stay on strict-https ytimg.com hosts,
                   validated before connecting (run-3 #34/#36). */
                client.executeCancellableWithValidatedRedirects(
                    req,
                    TrustedHosts::isThumbnailProbeUrl
                ).use { resp ->
                    if (resp.isSuccessful) {
                        best = maxres
                        cacheable = true
                    } else if (resp.code == 404) {
                        /* Verified: no maxres for this video. A transient
                           failure must not be cached as that answer. */
                        cacheable = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
        }
        /* Run-3 #16: only cache artwork whose parsed host passes the
           allowlist. The alreadyHighRes substring checks above can be
           satisfied by an attacker-chosen URL merely containing
           "googleusercontent.com"/"=w1080"/"maxresdefault"; caching
           that under the track id would serve wrong (or downstream-
           rejected) artwork for every later play of the same id. */
        val sanitizedBest = ArtworkUrls.sanitizedRemoteArtworkUrl(best)
        if (cacheable && track.id.isNotBlank() && sanitizedBest != null) {
            synchronized(bestThumbnailCache) {
                bestThumbnailCache.put(track.id, sanitizedBest)
            }
        }
        best
    }

    private fun parseDurationToSeconds(durationStr: String): Long {
        if (durationStr.isBlank()) return 0L
        val clean = durationStr.replace(".", ":").trim()
        if (!DURATION_TEXT_REGEX.matches(clean)) return 0L
        val parts = clean.split(":")
        return try {
            when (parts.size) {
                2 -> (parts[0].toLong() * 60) + parts[1].toLong()
                3 -> (parts[0].toLong() * 3600) + (parts[1].toLong() * 60) + parts[2].toLong()
                else -> 0L
            }
        } catch (_: Exception) {
            0L
        }
    }

    private fun isMetadataNoiseToken(text: String): Boolean {
        val lower = text.trim().lowercase()
        if (lower.isEmpty()) return true
        if (lower in METADATA_TYPE_LABELS) return true
        if (DURATION_TEXT_REGEX.matches(lower.replace(".", ":"))) return true
        if (lower.contains("views") || lower.contains("ditonton") || lower.contains("plays") || lower.contains("diputar") || lower.contains("rb x") || lower.contains("jt x")) {
            return true
        }
        return false
    }

    private fun extractArtistAndDuration(cols: org.json.JSONArray?, fixedCols: org.json.JSONArray?): Pair<String, Long> {
        var artist = ""
        var fallbackArtist = ""
        var durationSec = 0L

        if (fixedCols != null) {
            for (f in 0 until minOf(fixedCols.length(), 8)) {
                val fRuns = fixedCols.optJSONObject(f)
                    ?.optJSONObject("musicResponsiveListItemFixedColumnRenderer")
                    ?.optJSONObject("text")
                    ?.optJSONArray("runs") ?: continue
                for (rIdx in 0 until minOf(fRuns.length(), MAX_RUNS_EXAMINED)) {
                    val txt = fRuns.optJSONObject(rIdx)?.optString("text", "")?.trim().orEmpty()
                    val parsed = parseDurationToSeconds(txt)
                    if (parsed > 0L) {
                        durationSec = parsed
                        break
                    }
                }
            }
        }

        if (cols != null && cols.length() > 1) {
            for (cIdx in 1 until minOf(cols.length(), 8)) {
                val runs = cols.optJSONObject(cIdx)
                    ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                    ?.optJSONObject("text")
                    ?.optJSONArray("runs") ?: continue
                for (rIdx in 0 until minOf(runs.length(), MAX_RUNS_EXAMINED)) {
                    val runObj = runs.optJSONObject(rIdx) ?: continue
                    val txt = runObj.optString("text", "").trim().take(MAX_TRACK_ARTIST_CHARS)
                    if (txt.isEmpty()) continue

                    val parsedDur = parseDurationToSeconds(txt)
                    if (parsedDur > 0L && durationSec <= 0L) {
                        durationSec = parsedDur
                        continue
                    }

                    if (isMetadataNoiseToken(txt)) continue

                    val browseId = runObj.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("browseEndpoint")
                        ?.optString("browseId", "")
                        .orEmpty()
                    if (browseId.startsWith("UC") || browseId.contains("artist", ignoreCase = true)) {
                        if (artist.isBlank()) {
                            artist = txt
                        }
                    } else if (fallbackArtist.isBlank()) {
                        fallbackArtist = txt
                    }
                }
            }
        }

        val finalArtist = artist.ifBlank { fallbackArtist }.ifBlank { "Unknown Artist" }
            .replace(" - Topic", "")
            .trim()
            .take(MAX_TRACK_ARTIST_CHARS)
        return Pair(finalArtist, durationSec)
    }

    private fun extractVideoIdFromResponsiveItem(r: org.json.JSONObject, cols: org.json.JSONArray?): String {
        val fromPlaylistData = r.optJSONObject("playlistItemData")?.optString("videoId", "").orEmpty()
        if (isValidRemoteId(fromPlaylistData)) return fromPlaylistData

        if (cols != null) {
            for (c in 0 until minOf(cols.length(), 8)) {
                val runs = cols.optJSONObject(c)
                    ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                    ?.optJSONObject("text")
                    ?.optJSONArray("runs") ?: continue
                for (k in 0 until minOf(runs.length(), MAX_RUNS_EXAMINED)) {
                    val vid = runs.optJSONObject(k)
                        ?.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId", "")
                        .orEmpty()
                    if (isValidRemoteId(vid)) return vid
                }
            }
        }

        val fromOverlay = r.optJSONObject("overlay")
            ?.optJSONObject("musicItemThumbnailOverlayRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("musicPlayButtonRenderer")
            ?.optJSONObject("playNavigationEndpoint")
            ?.optJSONObject("watchEndpoint")
            ?.optString("videoId", "")
            .orEmpty()
        if (isValidRemoteId(fromOverlay)) return fromOverlay

        val fromDirectNav = r.optJSONObject("navigationEndpoint")
            ?.optJSONObject("watchEndpoint")
            ?.optString("videoId", "")
            .orEmpty()
        if (isValidRemoteId(fromDirectNav)) return fromDirectNav

        val menuItems = r.optJSONObject("menu")?.optJSONObject("menuRenderer")?.optJSONArray("items")
        if (menuItems != null) {
            for (m in 0 until minOf(menuItems.length(), 32)) {
                val navVid = menuItems.optJSONObject(m)
                    ?.optJSONObject("menuNavigationItemRenderer")
                    ?.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId", "")
                    .orEmpty()
                if (isValidRemoteId(navVid)) return navVid
            }
        }

        return ""
    }

    suspend fun searchTracks(query: String): List<Track> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val generation = accountGenerationOrNull()
        val q = query.trim().lowercase()
        val now = System.currentTimeMillis()
        synchronized(searchCache) {
            searchCache.get(q)?.let { (cached, time) ->
                if (now - time < SEARCH_CACHE_TTL) {
                    return@withContext cached
                }
            }
        }

        val ytmTracks = coroutineScope {
            val songsDeferred = async { searchYouTubeMusicByParams(query, YTM_PARAMS_SONGS, generation) }
            val generalDeferred = async { searchYouTubeMusicByParams(query, null, generation) }
            val videosDeferred = async { searchYouTubeMusicByParams(query, YTM_PARAMS_VIDEOS, generation) }

            val songsList = songsDeferred.await()
            val generalList = generalDeferred.await()
            val videosList = videosDeferred.await()

            val merged = LinkedHashMap<String, Track>()
            /* Each source list is already capped; the merge is too, so
               three capped lists cannot triple the retained result. */
            /* Prioritize official YouTube Music Songs (Official Audio) at #1-#5 */
            for (t in songsList.take(8)) {
                if (t.id.isNotBlank() && !merged.containsKey(t.id)) {
                    merged[t.id] = t
                }
            }
            for (t in generalList) {
                if (merged.size >= MAX_SEARCH_TRACKS) break
                if (t.id.isNotBlank()) {
                    val existing = merged[t.id]
                    if (existing == null) {
                        merged[t.id] = t
                    } else if (existing.durationSeconds <= 0L && t.durationSeconds > 0L) {
                        merged[t.id] = existing.copy(durationSeconds = t.durationSeconds)
                    }
                }
            }
            for (t in songsList.drop(8)) {
                if (merged.size >= MAX_SEARCH_TRACKS) break
                val existing = merged[t.id]
                if (existing == null) {
                    merged[t.id] = t
                } else if (existing.durationSeconds <= 0L && t.durationSeconds > 0L) {
                    merged[t.id] = existing.copy(durationSeconds = t.durationSeconds)
                }
            }
            for (t in videosList) {
                if (merged.size >= MAX_SEARCH_TRACKS) break
                val existing = merged[t.id]
                if (existing == null) {
                    merged[t.id] = t
                } else if (existing.durationSeconds <= 0L && t.durationSeconds > 0L) {
                    merged[t.id] = existing.copy(durationSeconds = t.durationSeconds)
                }
            }
            merged.values.toList()
        }

        val fallbackTracks = if (ytmTracks.size < 8) {
            /* Heavy blocking NewPipe fetch ahead; honor cooperative cancellation*/
            /* before starting it.*/
            coroutineContext.ensureActive()
            fetchNewPipeSearchTracks(query)
        } else {
            emptyList()
        }

        val combinedMap = LinkedHashMap<String, Track>()
        for (t in ytmTracks) {
            if (combinedMap.size >= MAX_SEARCH_TRACKS) break
            if (t.id.isNotBlank()) combinedMap[t.id] = t
        }
        for (t in fallbackTracks) {
            if (combinedMap.size >= MAX_SEARCH_TRACKS) break
            if (t.id.isNotBlank() && !combinedMap.containsKey(t.id)) {
                combinedMap[t.id] = t
            }
        }

        val finalResults = combinedMap.values.toList()
        /* A fetch that started under a previous account must not repopulate
           the cache after invalidation; the caller discards the result. */
        if (finalResults.isNotEmpty() && isGenerationCurrent(generation)) {
            synchronized(searchCache) { searchCache.put(q, Pair(finalResults, now)) }
        }
        finalResults
    }

    private fun fetchNewPipeSearchTracks(query: String): List<Track> {
        return try {
            ensureExtractorReady()
            val searchExtractor = service.getSearchExtractor(
                query,
                listOf("videos"),
                ""
            )
            searchExtractor.fetchPage()
            val page = searchExtractor.initialPage
            page.items.asSequence()
                .filterIsInstance<StreamInfoItem>()
                .take(MAX_SEARCH_TRACKS)
                .mapNotNull { item ->
                    val vid = item.url.substringAfter("v=").substringBefore("&").trim()
                    if (vid.isBlank()) return@mapNotNull null
                    val rawThumb = item.thumbnails.maxByOrNull { it.width * it.height }?.url
                        ?: item.thumbnails.lastOrNull()?.url
                        ?: item.thumbnails.firstOrNull()?.url
                        ?: ""
                    sanitizeTrack(
                        Track(
                            id = vid,
                            url = "https://www.youtube.com/watch?v=$vid",
                            title = cleanTrackTitle(item.name ?: "Unknown Title"),
                            artist = item.uploaderName?.replace(" - Topic", "")?.trim() ?: "Unknown Artist",
                            thumbnailUrl = upgradeThumbnailUrl(rawThumb),
                            durationSeconds = item.duration.coerceAtLeast(0L)
                        )
                    )
                }.toList()
        } catch (e: Exception) {
            Log.e("MusicRepository", "NewPipe search failed: ${e.message}")
            emptyList()
        }
    }

    /* Suspend so the OkHttp Call can be cancelled for real when the
       caller's job is cancelled (efficiency #3); previously a cancelled
       search kept downloading and parsing until execute() returned. */
    private suspend fun searchYouTubeMusicByParams(query: String, params: String?, generation: Long? = accountGenerationOrNull()): List<Track> {
        /* Component cache shared by searchTracks (songs/general/
           videos) and searchByCategoryFilter (one params set), so a
           filter-chip switch within the TTL reuses the component the
           full search already fetched instead of a new /search POST.
           The key binds account generation + gl + normalized query +
           params; hl is fixed "en" in the payload below. */
        val (_, glCode) = resolveHlGl()
        val componentKey = "${generation ?: -1L}|$glCode|" +
            "${query.trim().lowercase()}|${params.orEmpty()}"
        synchronized(searchComponentCache) {
            searchComponentCache.get(componentKey)?.let { (cached, storedAtMs) ->
                if (System.currentTimeMillis() - storedAtMs <
                    SEARCH_COMPONENT_CACHE_TTL
                ) {
                    return cached
                }
            }
        }
        return try {
            val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
            val origin = "https://music.youtube.com"

            val visitorData = ensureVisitorData()
            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        put("hl", "en")
                        put("gl", glCode)
                        if (!visitorData.isNullOrBlank()) {
                            put("visitorData", visitorData)
                        }
                    })
                })
                put("query", query)
                if (!params.isNullOrBlank()) {
                    put("params", params)
                }
            }

            val client = HttpClientProvider.apiClient
            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/search")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)
            if (!visitorData.isNullOrBlank()) {
                reqBuilder.header("X-Goog-Visitor-Id", visitorData)
            }

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/search")) {
                return emptyList()
            }

            val reqBody = payload.toString().toRequestBody("application/json".toMediaType())
            reqBuilder.post(reqBody)

            /* ensureVisitorData() above may have blocked while this job
               was cancelled; do not start the POST in that case. */
            coroutineContext.ensureActive()
            val response = client.executeCancellableWithValidatedRedirects(
                reqBuilder.build(),
                TrustedHosts::isInnerTubeUrl
            )
            val jsonStr = response.use { resp ->
                if (resp.code == 400) invalidateVisitorDataIfCurrent(visitorData)
                resp.body.readStringCapped(MAX_INNERTUBE_BYTES)
            } ?: return emptyList()
            val canUseNativeSongParser = params == null || params == YTM_PARAMS_SONGS || params == YTM_PARAMS_VIDEOS
            val nativeParsed = if (canUseNativeSongParser) {
                com.ayashii.kuro.data.native.KuroNativeCore.parseYtmSearch(jsonStr)
                    ?.let { sanitizeTracks(it, MAX_SEARCH_TRACKS) }
            } else null
            val parsed = nativeParsed
                ?: parseInnerTubeJson(jsonStr)?.let { parseYtmSearchTracks(it) }
                ?: emptyList()
            /* Only non-empty components are cached, and only while the
               initiating account is still current, so a failed/empty
               component stays retryable and a previous account's
               results never repopulate the cache after a switch. */
            if (parsed.isNotEmpty() && isGenerationCurrent(generation)) {
                synchronized(searchComponentCache) {
                    searchComponentCache.put(
                        componentKey,
                        Pair(parsed, System.currentTimeMillis())
                    )
                }
            }
            parsed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MusicRepository", "YTM Search exception: ${e.message}")
            emptyList()
        }
    }

    private fun parseCardShelfTrack(cardShelf: org.json.JSONObject): List<Track> {
        val results = mutableListOf<Track>()
        try {
            val titleRuns = cardShelf.optJSONObject("title")?.optJSONArray("runs")
            val title = titleRuns?.optJSONObject(0)?.optString("text", "").orEmpty()
            var videoId = titleRuns?.optJSONObject(0)
                ?.optJSONObject("navigationEndpoint")
                ?.optJSONObject("watchEndpoint")
                ?.optString("videoId", "")
                .orEmpty()

            if (videoId.isBlank()) {
                videoId = cardShelf.optJSONObject("onTap")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId", "")
                    .orEmpty()
            }
            if (videoId.isBlank()) {
                videoId = cardShelf.optJSONObject("thumbnailOverlay")
                    ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("musicPlayButtonRenderer")
                    ?.optJSONObject("playNavigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId", "")
                    .orEmpty()
            }
            if (videoId.isBlank()) {
                val buttons = cardShelf.optJSONArray("buttons")
                if (buttons != null) {
                    for (b in 0 until minOf(buttons.length(), 32)) {
                        val bVid = buttons.optJSONObject(b)
                            ?.optJSONObject("buttonRenderer")
                            ?.optJSONObject("command")
                            ?.optJSONObject("watchEndpoint")
                            ?.optString("videoId", "")
                            .orEmpty()
                        if (bVid.isNotBlank()) {
                            videoId = bVid
                            break
                        }
                    }
                }
            }
            if (videoId.isBlank()) {
                val menuItems = cardShelf.optJSONObject("menu")
                    ?.optJSONObject("menuRenderer")
                    ?.optJSONArray("items")
                if (menuItems != null) {
                    for (m in 0 until minOf(menuItems.length(), 32)) {
                        val mVid = menuItems.optJSONObject(m)
                            ?.optJSONObject("menuNavigationItemRenderer")
                            ?.optJSONObject("navigationEndpoint")
                            ?.optJSONObject("watchEndpoint")
                            ?.optString("videoId", "")
                            .orEmpty()
                        if (mVid.isNotBlank()) {
                            videoId = mVid
                            break
                        }
                    }
                }
            }

            if (videoId.isNotBlank() && videoId.length <= MAX_TRACK_ID_CHARS && title.isNotBlank()) {
                val subRuns = cardShelf.optJSONObject("subtitle")?.optJSONArray("runs")
                var artist = "Unknown Artist"
                var durationSec = 0L
                if (subRuns != null) {
                    for (k in 0 until minOf(subRuns.length(), MAX_RUNS_EXAMINED)) {
                        val txt = subRuns.optJSONObject(k)?.optString("text", "")?.trim().orEmpty()
                            .take(MAX_TRACK_ARTIST_CHARS)
                        if (txt.isEmpty()) continue
                        val d = parseDurationToSeconds(txt)
                        if (d > 0L && durationSec <= 0L) {
                            durationSec = d
                            continue
                        }
                        if (!isMetadataNoiseToken(txt) && artist == "Unknown Artist") {
                            artist = txt.replace(" - Topic", "").trim()
                        }
                    }
                }

                val thumbs = cardShelf.optJSONObject("thumbnail")
                    ?.optJSONObject("musicThumbnailRenderer")
                    ?.optJSONObject("thumbnail")
                    ?.optJSONArray("thumbnails")
                val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
                    thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "").orEmpty()
                } else ""

                sanitizeTrack(
                    Track(
                        id = videoId,
                        url = "https://www.youtube.com/watch?v=$videoId",
                        title = cleanTrackTitle(title),
                        artist = artist,
                        thumbnailUrl = upgradeThumbnailUrl(thumbUrl),
                        durationSeconds = durationSec
                    )
                )?.let { results.add(it) }
            }

            val subContents = cardShelf.optJSONArray("contents")
            if (subContents != null) {
                for (i in 0 until minOf(subContents.length(), 64)) {
                    if (results.size >= 32) break
                    val itemObj = subContents.optJSONObject(i) ?: continue
                    parseSingleTrackItem(itemObj)?.let { results.add(it) }
                }
            }
        } catch (_: Exception) {}
        return results
    }

    private fun parseYtmSearchTracks(root: org.json.JSONObject): List<Track> {
        val list = mutableListOf<Track>()
        val seenIds = HashSet<String>()
        var examined = 0
        try {
            val tabs = root.optJSONObject("contents")
                ?.optJSONObject("tabbedSearchResultsRenderer")
                ?.optJSONArray("tabs") ?: return emptyList()

            for (tIdx in 0 until minOf(tabs.length(), 8)) {
                val sections = tabs.optJSONObject(tIdx)
                    ?.optJSONObject("tabRenderer")
                    ?.optJSONObject("content")
                    ?.optJSONObject("sectionListRenderer")
                    ?.optJSONArray("contents") ?: continue

                for (s in 0 until minOf(sections.length(), 64)) {
                    if (list.size >= MAX_SEARCH_TRACKS || examined >= MAX_SEARCH_ITEMS_EXAMINED) break
                    val secObj = sections.optJSONObject(s) ?: continue

                    secObj.optJSONObject("musicCardShelfRenderer")?.let { cardShelf ->
                        examined++
                        for (trk in parseCardShelfTrack(cardShelf)) {
                            if (list.size >= MAX_SEARCH_TRACKS) break
                            if (trk.id.isNotBlank() && seenIds.add(trk.id)) {
                                list.add(trk)
                            }
                        }
                    }

                    /* Filtered tabs do not all use musicShelfRenderer:
                       artist/playlist results can arrive wrapped in
                       itemSectionRenderer or a carousel shelf, and
                       skipping those sections silently emptied the
                       Artists tab. Accept every known wrapper. */
                    val shelf = secObj.optJSONObject("musicShelfRenderer")
                        ?: secObj.optJSONObject("itemSectionRenderer")
                        ?: secObj.optJSONObject("musicCarouselShelfRenderer")
                        ?: continue
                    val items = shelf.optJSONArray("contents") ?: continue
                    for (i in 0 until items.length()) {
                        if (list.size >= MAX_SEARCH_TRACKS || examined >= MAX_SEARCH_ITEMS_EXAMINED) break
                        examined++
                        val itemObj = items.optJSONObject(i) ?: continue
                        val parsed = parseSingleTrackItem(itemObj)
                        if (parsed != null && parsed.id.isNotBlank() && seenIds.add(parsed.id)) {
                            list.add(parsed)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "parseYtmSearchTracks error: ${e.message}")
        }
        return list
    }

    suspend fun getSuggestions(query: String): List<String> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        /* Suggestions include the account's search history; bind the whole
           fetch to the initiating session. */
        val generation = accountGenerationOrNull()
        val (hlCode, glCode) = resolveHlGl()
        /* Retyping/backspacing to a recent prefix within the TTL is
           served from cache instead of another suggestions POST. The
           key carries the account generation (history suggestions are
           account-scoped) plus hl/gl; invalidateHomeCache also evicts
           the whole cache on account/language change. */
        val suggestionsKey = "${generation ?: -1L}|$hlCode|$glCode|" +
            query.trim().lowercase()
        synchronized(suggestionsCache) {
            suggestionsCache.get(suggestionsKey)?.let { (cached, storedAtMs) ->
                if (System.currentTimeMillis() - storedAtMs <
                    SUGGESTIONS_CACHE_TTL
                ) {
                    return@withContext cached
                }
            }
        }
        try {
            val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
            val origin = "https://music.youtube.com"
            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        put("hl", hlCode)
                        put("gl", glCode)
                    })
                })
                put("input", query.trim())
            }
            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/music/get_search_suggestions")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)
            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/music/get_search_suggestions")) {
                return@withContext emptyList()
            }
            reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))

            /* Cancellable Call: typing the next character cancels this
               request instead of letting it finish and be discarded. */
            val jsonStr = HttpClientProvider.apiClient
                .executeCancellableWithValidatedRedirects(
                    reqBuilder.build(),
                    TrustedHosts::isInnerTubeUrl
                ).use { resp ->
                    if (resp.isSuccessful) resp.body.readStringCapped(MAX_INNERTUBE_BYTES) else null
                }
            if (!jsonStr.isNullOrBlank()) {
                val root = parseInnerTubeJson(jsonStr)
                val sections = root?.optJSONArray("contents")
                if (sections != null) {
                    val out = ArrayList<String>(10)
                    val seen = HashSet<String>()
                    for (s in 0 until minOf(sections.length(), 8)) {
                        val items = sections.optJSONObject(s)
                            ?.optJSONObject("searchSuggestionsSectionRenderer")
                            ?.optJSONArray("contents") ?: continue
                        for (i in 0 until minOf(items.length(), 32)) {
                            if (out.size >= MAX_SUGGESTIONS) break
                            val itemObj = items.optJSONObject(i) ?: continue
                            val renderer = itemObj.optJSONObject("searchSuggestionRenderer")
                                ?: itemObj.optJSONObject("historySuggestionRenderer")
                                ?: continue
                            var suggestionText = renderer.optJSONObject("navigationEndpoint")
                                ?.optJSONObject("searchEndpoint")
                                ?.optString("query", "")
                                ?.trim()
                                .orEmpty()
                            if (suggestionText.isEmpty()) {
                                val runs = renderer.optJSONObject("suggestion")?.optJSONArray("runs")
                                if (runs != null) {
                                    val sb = StringBuilder()
                                    for (r in 0 until minOf(runs.length(), 16)) {
                                        if (sb.length >= MAX_SUGGESTION_CHARS) break
                                        sb.append(
                                            runs.optJSONObject(r)?.optString("text", "").orEmpty()
                                                .take(MAX_SUGGESTION_CHARS - sb.length)
                                        )
                                    }
                                    suggestionText = sb.toString().trim()
                                }
                            }
                            if (suggestionText.isNotEmpty() &&
                                suggestionText.length <= MAX_SUGGESTION_CHARS &&
                                seen.add(suggestionText.lowercase())
                            ) {
                                out.add(suggestionText)
                            }
                        }
                    }
                    if (out.isNotEmpty() && isGenerationCurrent(generation)) {
                        synchronized(suggestionsCache) {
                            suggestionsCache.put(
                                suggestionsKey,
                                Pair(out, System.currentTimeMillis())
                            )
                        }
                        return@withContext out
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("MusicRepository", "YTM suggestions fallback: ${e.message}")
        }
        emptyList()
    }

    @Volatile
    private var homeChipTokens: Map<String, String> = emptyMap()

    fun getDiscoveredMoodChips(): Map<String, String> = homeChipTokens

    /**
     * [forceRefresh] only bypasses the home cache (and resets the
     * anonymous visitorData); it does not narrow the fetch.
     * [skipExplore] is the separate pull-to-refresh optimisation:
     * skip the FEmusic_explore rails, which also makes the cached
     * entry narrower and shorter-lived. A forced reload after an
     * account/language change therefore still gets explore and
     * stores a full cache entry.
     */
    suspend fun getHomeShelves(
        forceRefresh: Boolean = false,
        filterParams: String? = null,
        skipExplore: Boolean = false
    ): List<HomeSection> = withContext(Dispatchers.IO) {
        val generation = accountGenerationOrNull()
        val cacheKey = homeCacheKey(generation)
        val now = System.currentTimeMillis()
        if (!forceRefresh && filterParams.isNullOrBlank()) {
            synchronized(homeCacheLock) {
                homeCache?.let { entry ->
                    val ttl = if (entry.fromRefresh) HOME_REFRESH_CACHE_TTL else HOME_CACHE_TTL
                    if (entry.key == cacheKey && now - entry.storedAtMs < ttl) {
                        return@withContext entry.sections
                    }
                }
            }
        }
        /* Mood shelves live in the small shelvesCache instead of the
           home cache. The mood caller passes forceRefresh = true only
           to bypass the (unfiltered) home cache, so the shelves TTL
           still applies here: re-tapping a recent mood chip within
           5 min costs no browse round trip. The key binds the home
           cache key (language/region + account generation and
           fingerprint) plus the filter params. */
        val moodShelvesKey = filterParams?.takeIf { it.isNotBlank() }
            ?.let { "mood|$cacheKey|$it" }
        if (moodShelvesKey != null) {
            synchronized(shelvesCache) {
                shelvesCache.get(moodShelvesKey)?.let { (cached, storedAtMs) ->
                    if (now - storedAtMs < SHELVES_CACHE_TTL) {
                        return@withContext cached
                    }
                }
            }
        }
        if (forceRefresh && !com.ayashii.kuro.data.auth.AuthManager.getInstance().isLoggedIn()) {
            cachedVisitorData = null
            lastVisitorDataFailureAtMs = -VISITOR_DATA_FAILURE_BACKOFF_MS
        }
        val ytmShelves = fetchYouTubeMusicShelves(filterParams = filterParams, skipExplore = skipExplore, generation = generation)
        if (ytmShelves.isNotEmpty()) {
            /* Cache refresh results too (efficiency #4): previously a
               pull-to-refresh was thrown away, so the next foreground or
               language reload refetched the whole feed. Only a
               skipExplore fetch is narrower than a full load, so only
               its entry carries the shorter refresh TTL and the
               explore rails return on the next real load; a forced
               reload that fetched explore stores a full entry.
               Mood-filtered shelves are different content and go to
               the shelvesCache below, never the home cache. The
               timestamp is taken at completion, not fetch start. */
            if (moodShelvesKey != null && isGenerationCurrent(generation)) {
                synchronized(shelvesCache) {
                    shelvesCache.put(
                        moodShelvesKey,
                        Pair(ytmShelves, System.currentTimeMillis())
                    )
                }
            }
            if (filterParams.isNullOrBlank() && isGenerationCurrent(generation)) {
                synchronized(homeCacheLock) {
                    homeCache = HomeCacheEntry(
                        sections = ytmShelves,
                        storedAtMs = System.currentTimeMillis(),
                        fromRefresh = skipExplore,
                        /* Key captured at fetch start: if language/
                           account changed mid-fetch, the entry stays
                           bound to the old key and the next load
                           misses instead of serving stale content. */
                        key = cacheKey
                    )
                }
            }
            return@withContext ytmShelves
        }

        val defaultTracks = searchTracks("Top Global Hits 2026")
        if (defaultTracks.isNotEmpty()) {
            listOf(
                HomeSection(
                    title = getLocString(com.ayashii.kuro.R.string.home_quick_picks_title, "Quick Picks"),
                    subtitle = getLocString(com.ayashii.kuro.R.string.home_quick_picks_sub, "Listen to your favorite music"),
                    tracks = defaultTracks.take(16),
                    layoutType = HomeSectionType.COMPACT_COLUMNS
                ),
                HomeSection(
                    title = getLocString(com.ayashii.kuro.R.string.home_trending_shelf_title, "Trending Songs"),
                    subtitle = getLocString(com.ayashii.kuro.R.string.home_trending_shelf_sub, "Most played right now"),
                    tracks = defaultTracks.drop(10)
                )
            )
        } else {
            emptyList()
        }
    }

    suspend fun getTrendingTracks(): List<Track> = withContext(Dispatchers.IO) {
        /* Cap (finding 18): trending feeds the playback queue wholesale. */
        searchTracks("Top Global Hits 2026").take(50)
    }

    suspend fun getPlaylistOrBrowseTracks(browseId: String?, playlistId: String?): List<Track> = withContext(Dispatchers.IO) {
        val details = getPlaylistBrowseDetails(browseId = browseId, playlistId = playlistId, fallbackTitle = "", fallbackSubtitle = "", fallbackThumb = "")
        details.tracks
    }

    suspend fun getPlaylistBrowseDetails(
        browseId: String?,
        playlistId: String?,
        fallbackTitle: String = "",
        fallbackSubtitle: String = "",
        fallbackThumb: String = ""
    ): PlaylistBrowseDetails = withContext(Dispatchers.IO) {
        /* Bind the whole fetch to the account current at entry
           (run-2 #46): every page below carries this generation and
           a stale result is discarded instead of returning the
           previous account's private playlist to the next session.
           A switch that already happened before entry cannot be
           detected here; that still needs the caller to check. */
        val generation = accountGenerationOrNull()
        var resolvedTitle = fallbackTitle.take(MAX_TRACK_TITLE_CHARS)
        var resolvedSubtitle = fallbackSubtitle.take(MAX_TRACK_ARTIST_CHARS)
        var resolvedDesc = ""
        var resolvedThumb = fallbackThumb.takeIf { it.length <= MAX_THUMBNAIL_URL_CHARS }.orEmpty()
        val tracks = mutableListOf<Track>()
        val seenIds = HashSet<String>()

        try {
            val rawBrowse = browseId?.trim()?.takeIf { isValidRemoteId(it) }.orEmpty()
            val rawPlaylist = playlistId?.trim()?.takeIf { isValidRemoteId(it) }.orEmpty()
            val isDirectMixQueue = rawPlaylist.startsWith("RDTMAK") ||
                rawPlaylist.startsWith("RDCLAK") ||
                rawPlaylist.startsWith("RDAMPL") ||
                rawPlaylist.startsWith("RDEM") ||
                rawPlaylist.startsWith("RDQM")

            if (isDirectMixQueue && rawBrowse.isBlank()) {
                val mixTracks = getWatchPlaylistTracks(rawPlaylist, expectedGeneration = generation)
                for (t in mixTracks) {
                    if (tracks.size >= MAX_BROWSE_TRACKS) break
                    if (t.id.isNotBlank() && seenIds.add(t.id)) {
                        tracks.add(t)
                    }
                }
            }

            if (tracks.isEmpty()) {
                val targetBrowse = when {
                    rawBrowse.isNotBlank() -> {
                        if (rawBrowse.startsWith("OLAK")) "VL$rawBrowse" else rawBrowse
                    }
                    rawPlaylist.isNotBlank() -> {
                        if (rawPlaylist.startsWith("VL") || rawPlaylist.startsWith("MPRE") || rawPlaylist.startsWith("UC") || rawPlaylist.startsWith("FEmusic_")) {
                            rawPlaylist
                        } else {
                            "VL$rawPlaylist"
                        }
                    }
                    else -> ""
                }

                if (targetBrowse.isNotBlank() && targetBrowse.length <= MAX_TRACK_ID_CHARS) {
                    val json = postYtmBrowse(targetBrowse, allowAnonymous = true, generation = generation)
                    if (json != null) {
                        val headerNode = json.optJSONObject("header")
                            ?.let { h ->
                                h.optJSONObject("musicDetailHeaderRenderer")
                                    ?: h.optJSONObject("musicEditablePlaylistDetailHeaderRenderer")
                                        ?.optJSONObject("header")
                                        ?.optJSONObject("musicDetailHeaderRenderer")
                                    ?: h.optJSONObject("musicImmersiveHeaderRenderer")
                                    ?: h.optJSONObject("musicVisualHeaderRenderer")
                            }
                            ?: json.optJSONObject("contents")
                                ?.optJSONObject("twoColumnBrowseResultsRenderer")
                                ?.optJSONArray("tabs")
                                ?.optJSONObject(0)
                                ?.optJSONObject("tabRenderer")
                                ?.optJSONObject("content")
                                ?.optJSONObject("sectionListRenderer")
                                ?.optJSONArray("contents")
                                ?.optJSONObject(0)
                                ?.let { firstSec ->
                                    firstSec.optJSONObject("musicResponsiveHeaderRenderer")
                                        ?: firstSec.optJSONObject("musicEditablePlaylistDetailHeaderRenderer")
                                            ?.optJSONObject("header")
                                            ?.optJSONObject("musicResponsiveHeaderRenderer")
                                }

                        if (headerNode != null) {
                            val hTitle = extractRunsText(headerNode.optJSONObject("title"))
                            if (hTitle.isNotBlank()) resolvedTitle = hTitle.take(MAX_TRACK_TITLE_CHARS)
                            val hSub = extractRunsText(headerNode.optJSONObject("subtitle"))
                                .ifBlank { extractRunsText(headerNode.optJSONObject("straplineTextOne")) }
                            if (hSub.isNotBlank()) resolvedSubtitle = hSub
                            val hSecondSub = extractRunsText(headerNode.optJSONObject("secondSubtitle"))
                            if (hSecondSub.isNotBlank()) {
                                resolvedSubtitle = if (resolvedSubtitle.isNotBlank()) "$resolvedSubtitle • $hSecondSub" else hSecondSub
                            }
                            resolvedSubtitle = resolvedSubtitle.take(MAX_TRACK_ARTIST_CHARS)
                            val hDesc = extractRunsText(headerNode.optJSONObject("description"))
                                .ifBlank {
                                    extractRunsText(
                                        headerNode.optJSONObject("description")
                                            ?.optJSONObject("musicDescriptionShelfRenderer")
                                            ?.optJSONObject("description")
                                    )
                                }
                            if (hDesc.isNotBlank()) resolvedDesc = hDesc.take(MAX_RUNS_TEXT_CHARS)

                            val hThumbs = headerNode.optJSONObject("thumbnail")
                                ?.let { tObj ->
                                    tObj.optJSONObject("musicThumbnailRenderer")
                                        ?.optJSONObject("thumbnail")
                                        ?.optJSONArray("thumbnails")
                                        ?: tObj.optJSONObject("croppedSquareThumbnailRenderer")
                                            ?.optJSONObject("thumbnail")
                                            ?.optJSONArray("thumbnails")
                                }
                            if (hThumbs != null && hThumbs.length() > 0) {
                                val u = hThumbs.optJSONObject(hThumbs.length() - 1)?.optString("url", "").orEmpty()
                                if (u.isNotBlank()) resolvedThumb = upgradeThumbnailUrl(u)
                            }
                        }

                        val paginated = parseBrowseTracksFromRoot(
                            json, targetBrowse, maxPages = 6, generation = generation
                        )
                        for (t in paginated) {
                            if (tracks.size >= MAX_BROWSE_TRACKS) break
                            if (t.id.isNotBlank() && seenIds.add(t.id)) {
                                val enriched = if (t.thumbnailUrl.isBlank() && resolvedThumb.isNotBlank()) {
                                    t.copy(thumbnailUrl = resolvedThumb)
                                } else t
                                tracks.add(enriched)
                            }
                        }
                    }
                }
            }

            if (tracks.isEmpty() && rawPlaylist.isNotBlank() &&
                rawPlaylist.length <= MAX_TRACK_ID_CHARS
            ) {
                val nextTracks = getWatchPlaylistTracks(
                    rawPlaylist.removePrefix("VL"), expectedGeneration = generation
                )
                for (t in nextTracks) {
                    if (tracks.size >= MAX_BROWSE_TRACKS) break
                    if (t.id.isNotBlank() && seenIds.add(t.id)) {
                        tracks.add(t)
                    }
                }
            }

            if (tracks.isEmpty() && rawBrowse.startsWith("VL") &&
                rawBrowse.length <= MAX_TRACK_ID_CHARS
            ) {
                val stripped = rawBrowse.removePrefix("VL")
                val nextTracks = getWatchPlaylistTracks(stripped, expectedGeneration = generation)
                for (t in nextTracks) {
                    if (tracks.size >= MAX_BROWSE_TRACKS) break
                    if (t.id.isNotBlank() && seenIds.add(t.id)) {
                        tracks.add(t)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "getPlaylistBrowseDetails error: ${e.message}")
        }

        if (!isGenerationCurrent(generation)) {
            /* Account switched mid-fetch: return nothing fetched
               under the previous account, not even its header. */
            return@withContext PlaylistBrowseDetails(
                title = "Mix",
                subtitle = "",
                tracks = emptyList(),
                browseId = browseId,
                playlistId = playlistId
            )
        }
        if (resolvedThumb.isBlank()) {
            resolvedThumb = tracks.firstOrNull()?.thumbnailUrl.orEmpty()
        }

        PlaylistBrowseDetails(
            title = resolvedTitle.ifBlank { "Mix" },
            subtitle = resolvedSubtitle,
            description = resolvedDesc,
            thumbnailUrl = resolvedThumb,
            tracks = tracks,
            browseId = browseId,
            playlistId = playlistId
        )
    }

    suspend fun getWatchPlaylistTracks(
        playlistId: String,
        videoId: String? = null,
        expectedGeneration: Long? = accountGenerationOrNull()
    ): List<Track> = withContext(Dispatchers.IO) {
        if (playlistId.isBlank() && videoId.isNullOrBlank()) return@withContext emptyList()
        val cleanPid = playlistId.trim()
        if (cleanPid.isNotBlank() && !isValidRemoteId(cleanPid)) return@withContext emptyList()
        val generation = expectedGeneration
        try {
            val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
            val origin = "https://music.youtube.com"
            val visitorData = ensureVisitorData()
            val (hlCode, glCode) = resolveHlGl()

            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        put("hl", hlCode)
                        put("gl", glCode)
                        if (!visitorData.isNullOrBlank()) {
                            put("visitorData", visitorData)
                        }
                    })
                })
                if (!videoId.isNullOrBlank()) {
                    put("videoId", videoId)
                }
                if (cleanPid.isNotBlank()) {
                    put("playlistId", cleanPid)
                }
                put("isAudioOnly", true)
                put("enablePersistentPlaylistPanel", true)
            }

            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/next")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)
            if (!visitorData.isNullOrBlank()) {
                reqBuilder.header("X-Goog-Visitor-Id", visitorData)
            }

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/next")) {
                return@withContext emptyList()
            }
            reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))

            val jsonStr = HttpClientProvider.apiClient
                .executeWithValidatedRedirects(
                    reqBuilder.build(),
                    TrustedHosts::isInnerTubeUrl
                ).use { resp ->
                if (resp.code == 400) invalidateVisitorDataIfCurrent(visitorData)
                if (!resp.isSuccessful) return@withContext emptyList()
                resp.body.readStringCapped(MAX_INNERTUBE_BYTES).orEmpty()
            }
            if (jsonStr.isBlank()) return@withContext emptyList()

            val parsed = parseInnerTubeJson(jsonStr)
                ?.let { parseWatchNextQueueItems(it, excludeVideoId = null) }
                .orEmpty()
            if (parsed.isNotEmpty() && isGenerationCurrent(generation)) {
                return@withContext parsed
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "getWatchPlaylistTracks error: ${e.message}")
        }
        emptyList()
    }

    /* Demote lunak radio (cermin penalti Rust, tidak membuang track):
       urutan asli YTM/NewPipe dipertahankan sebisa mungkin, track
       berpenalti hanya digeser mundur sejauh min(penalti * 4, 10)
       posisi. Sort stabil dengan tie-break index asli. */
    private fun demoteRadioTracks(tracks: List<Track>, basePenalties: List<Int>): List<Track> {
        if (tracks.size <= 1) return tracks
        val seenArtistsByTitle = HashMap<String, HashSet<String>>()
        val ranked = tracks.mapIndexed { index, track ->
            var penalty = basePenalties.getOrElse(index) { 0 }.coerceAtLeast(0)
            val titleKey = com.ayashii.kuro.data.native.KuroNativeCore
                .normalizeSongTitleKey(track.title)
            val artistKey = com.ayashii.kuro.data.native.KuroNativeCore
                .normalizeSongTitleKey(track.artist)
            if (titleKey.isNotEmpty()) {
                val seenArtists = seenArtistsByTitle[titleKey]
                /* Dup judul sama artis beda: kemunculan berikutnya yang
                   didemote, kemunculan pertama menjaga posisi YTM-nya. */
                if (seenArtists != null && seenArtists.any { it != artistKey }) {
                    penalty += 3
                }
                seenArtistsByTitle.getOrPut(titleKey) { HashSet() }.add(artistKey)
            }
            Triple(index, index + minOf(penalty * 4, 10), track)
        }
        return ranked
            .sortedWith(compareBy({ it.second }, { it.first }))
            .map { it.third }
    }

    private fun radioTitleKeywordPenalty(title: String): Int {
        val tokens = title.lowercase()
            .split(RADIO_TITLE_TOKEN_SPLIT_REGEX)
            .filter { it.isNotEmpty() }
        for (i in tokens.indices) {
            val token = tokens[i]
            if (token in RADIO_TITLE_KEYWORDS) return 2
            /* "sped up" dan "sped-up" sama-sama ter-tokenisasi sped+up. */
            if (token == "sped" && tokens.getOrNull(i + 1) == "up") return 2
        }
        return 0
    }

    private fun runBrowseId(run: org.json.JSONObject?): String =
        run?.optJSONObject("navigationEndpoint")
            ?.optJSONObject("browseEndpoint")
            ?.optString("browseId", "")
            .orEmpty()

    /* Album di longByline runs, sama seperti Rust: browseId MPRE...
       atau pageType MUSIC_PAGE_TYPE_ALBUM pada browseEndpoint run. */
    private fun longBylineHasAlbum(runs: org.json.JSONArray?): Boolean {
        if (runs == null) return false
        for (i in 0 until minOf(runs.length(), MAX_RUNS_EXAMINED)) {
            val run = runs.optJSONObject(i) ?: continue
            if (runBrowseId(run).startsWith("MPRE")) return true
            val browseEndpoint = run.optJSONObject("navigationEndpoint")
                ?.optJSONObject("browseEndpoint")
            val pageType = browseEndpoint
                ?.optJSONObject("browseEndpointContextSupportedConfigs")
                ?.optJSONObject("browseEndpointContextMusicConfig")
                ?.optString("pageType", "")
                .orEmpty()
                .ifBlank { browseEndpoint?.optString("pageType", "").orEmpty() }
            if (pageType == "MUSIC_PAGE_TYPE_ALBUM") return true
        }
        return false
    }

    private fun playlistPanelMusicVideoType(renderer: org.json.JSONObject): String {
        val endpoints = listOfNotNull(
            renderer.optJSONObject("navigationEndpoint"),
            renderer.optJSONObject("title")
                ?.optJSONArray("runs")
                ?.optJSONObject(0)
                ?.optJSONObject("navigationEndpoint")
        )
        for (endpoint in endpoints) {
            val watchEndpoint = endpoint.optJSONObject("watchEndpoint") ?: continue
            val direct = watchEndpoint.optString("musicVideoType", "")
            if (direct.isNotBlank()) return direct
            val configured = watchEndpoint
                .optJSONObject("watchEndpointMusicSupportedConfigs")
                ?.optJSONObject("watchEndpointMusicConfig")
                ?.optString("musicVideoType", "")
                .orEmpty()
            if (configured.isNotBlank()) return configured
        }
        return ""
    }

    /* Dedup lunak terhadap seed/recent: varian (judul ternormalisasi
       sama, artis dan id beda) dari 10 track terakhir yang diputar
       digeser mundur maks 10 posisi. Hanya daftar radio yang lewat
       sini; queue playlist user tidak disentuh. Context null atau
       HistoryStore gagal dibaca = daftar dikembalikan apa adanya. */
    private fun demoteRadioAgainstRecent(tracks: List<Track>, generation: Long?): List<Track> {
        if (tracks.size <= 1) return tracks
        if (!isGenerationCurrent(generation)) return tracks
        val context = appContext ?: KuroApp.applicationContextOrNull() ?: return tracks
        val recent = runCatching {
            HistoryStore.getInstance(context).recentlyPlayed.value.take(10)
        }.getOrDefault(emptyList<Track>())
        if (recent.isEmpty()) return tracks
        val recentKeys = recent.map { recentTrack ->
            Triple(
                recentTrack.id,
                com.ayashii.kuro.data.native.KuroNativeCore
                    .normalizeSongTitleKey(recentTrack.title),
                com.ayashii.kuro.data.native.KuroNativeCore
                    .normalizeSongTitleKey(recentTrack.artist)
            )
        }
        val ranked = tracks.mapIndexed { index, track ->
            val titleKey = com.ayashii.kuro.data.native.KuroNativeCore
                .normalizeSongTitleKey(track.title)
            val artistKey = com.ayashii.kuro.data.native.KuroNativeCore
                .normalizeSongTitleKey(track.artist)
            val isRecentVariant = titleKey.isNotEmpty() && artistKey.isNotEmpty() &&
                recentKeys.any { (recentId, recentTitleKey, recentArtistKey) ->
                    recentId != track.id &&
                        recentTitleKey == titleKey &&
                        recentArtistKey.isNotEmpty() &&
                        recentArtistKey != artistKey
                }
            Triple(index, index + if (isRecentVariant) 10 else 0, track)
        }
        return ranked
            .sortedWith(compareBy({ it.second }, { it.first }))
            .map { it.third }
    }

    suspend fun getRadioTracks(videoId: String, tunerSetting: String? = null, forceRefresh: Boolean = false): List<Track> {
        if (!isValidRemoteId(videoId)) return emptyList()
        val generation = accountGenerationOrNull()
        val cacheKey = if (tunerSetting != null) "${videoId}_$tunerSetting" else videoId
        if (!forceRefresh) {
            val now = System.currentTimeMillis()
            synchronized(radioCache) {
                radioCache.get(cacheKey)?.let { (cached, time) ->
                    if (now - time < RADIO_CACHE_TTL) {
                        return cached
                    }
                }
            }
        }
        /* Single-flight (efficiency #15): concurrent callers for the same
           track/tuner under the same account share one /next fetch. A
           forceRefresh caller joins an in-flight fetch instead of
           starting a second one — that fetch is already producing fresh
           data. Cancelling one caller does not cancel the shared fetch. */
        val flightKey = "${generation ?: -1L}|$cacheKey"
        val deferred = synchronized(radioInFlight) {
            radioInFlight[flightKey] ?: repositoryScope.async {
                fetchRadioTracksUncached(videoId, tunerSetting, generation, cacheKey)
            }.also { created ->
                radioInFlight[flightKey] = created
                created.invokeOnCompletion {
                    synchronized(radioInFlight) {
                        if (radioInFlight[flightKey] === created) {
                            radioInFlight.remove(flightKey)
                        }
                    }
                }
            }
        }
        return deferred.await()
    }

    private suspend fun fetchRadioTracksUncached(
        videoId: String,
        tunerSetting: String?,
        generation: Long?,
        cacheKey: String
    ): List<Track> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        try {
            val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
            val origin = "https://music.youtube.com"

            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        val (hlCode, glCode) = resolveHlGl()
                        put("hl", hlCode)
                        put("gl", glCode)
                    })
                })
                put("videoId", videoId)
                put("playlistId", "RDAMVM$videoId")
                put("isAudioOnly", true)
                put("tunerSettingValue", tunerSetting ?: "AUTOMIX_SETTING_NORMAL")
                put("enablePersistentPlaylistPanel", true)
            }

            val client = HttpClientProvider.apiClient
            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/next")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/next")) {
                return@withContext emptyList()
            }

            val reqBody = payload.toString().toRequestBody("application/json".toMediaType())
            reqBuilder.post(reqBody)

            val jsonStr = client
                .executeWithValidatedRedirects(
                    reqBuilder.build(),
                    TrustedHosts::isInnerTubeUrl
                ).use { resp ->
                if (!resp.isSuccessful) return@withContext emptyList()
                resp.body.readStringCapped(MAX_INNERTUBE_BYTES).orEmpty()
            }
            if (jsonStr.isBlank()) return@withContext emptyList()

            val nativeParsed = com.ayashii.kuro.data.native.KuroNativeCore.parseAutomix(jsonStr, videoId)
                ?.let { sanitizeTracks(it, 50) }
            if (nativeParsed != null && nativeParsed.isNotEmpty()) {
                val demotedNative = demoteRadioAgainstRecent(nativeParsed, generation)
                if (isGenerationCurrent(generation)) synchronized(radioCache) { radioCache.put(cacheKey, Pair(demotedNative, now)) }
                return@withContext demotedNative
            }

            val json = parseInnerTubeJson(jsonStr)
            val tabs = json?.optJSONObject("contents")
                ?.optJSONObject("singleColumnMusicWatchNextResultsRenderer")
                ?.optJSONObject("tabbedRenderer")
                ?.optJSONObject("watchNextTabbedResultsRenderer")
                ?.optJSONArray("tabs")

            var queueTab: org.json.JSONObject? = null
            if (tabs != null) {
                for (ti in 0 until minOf(tabs.length(), 8)) {
                    val q = tabs.optJSONObject(ti)?.optJSONObject("tabRenderer")
                        ?.optJSONObject("content")?.optJSONObject("musicQueueRenderer")
                    if (q != null) {
                        queueTab = q
                        break
                    }
                }
                if (queueTab == null) {
                    queueTab = tabs.optJSONObject(0)?.optJSONObject("tabRenderer")
                        ?.optJSONObject("content")?.optJSONObject("musicQueueRenderer")
                }
            }

            val items = queueTab?.optJSONObject("content")
                ?.optJSONObject("playlistPanelRenderer")?.optJSONArray("contents") ?: org.json.JSONArray()

            val radioList = mutableListOf<Track>()
            val radioPenalties = mutableListOf<Int>()
            for (i in 0 until minOf(items.length(), MAX_WATCH_QUEUE_ITEMS_EXAMINED)) {
                if (radioList.size >= 50) break
                val rawItem = items.optJSONObject(i) ?: continue
                val unwrapped = rawItem.optJSONObject("playlistPanelVideoWrapperRenderer")
                    ?.optJSONObject("primaryRenderer") ?: rawItem
                val r = unwrapped.optJSONObject("playlistPanelVideoRenderer") ?: continue
                val vid = r.optString("videoId", "")
                if (vid.isBlank() || vid.length > MAX_TRACK_ID_CHARS || vid == videoId) continue

                val t = r.optJSONObject("title")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "") ?: ""
                val bylineRuns = r.optJSONObject("longBylineText")?.optJSONArray("runs")
                val a = bylineRuns?.optJSONObject(0)?.optString("text", "Unknown Artist") ?: "Unknown Artist"
                val durStr = r.optJSONObject("lengthText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "") ?: ""
                val durSec = parseDurationToSeconds(durStr)

                val thumbs = r.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
                    thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "") ?: ""
                } else ""

                /* Penalti demote lunak, sama seperti Rust: UGC 3, kata
                   kunci judul 2, tanpa album 1, artis tanpa browseId 1.
                   Dup judul sama artis beda (+3) dihitung di
                   demoteRadioTracks karena butuh seluruh daftar. */
                var penalty = radioTitleKeywordPenalty(t)
                if (playlistPanelMusicVideoType(r).contains("UGC", ignoreCase = true)) {
                    penalty += 3
                }
                if (!longBylineHasAlbum(bylineRuns)) penalty += 1
                if (runBrowseId(bylineRuns?.optJSONObject(0)).isBlank()) penalty += 1

                sanitizeTrack(
                    Track(
                        id = vid,
                        url = "https://www.youtube.com/watch?v=$vid",
                        title = cleanTrackTitle(t),
                        artist = a.replace(" - Topic", "").trim().take(MAX_TRACK_ARTIST_CHARS),
                        thumbnailUrl = upgradeThumbnailUrl(thumbUrl),
                        durationSeconds = durSec
                    )
                )?.let { sanitized ->
                    radioList.add(sanitized)
                    radioPenalties.add(penalty)
                }
            }
            if (radioList.isNotEmpty()) {
                val demotedRadio = demoteRadioAgainstRecent(
                    demoteRadioTracks(radioList, radioPenalties),
                    generation
                )
                if (isGenerationCurrent(generation)) synchronized(radioCache) { radioCache.put(cacheKey, Pair(demotedRadio, now)) }
                return@withContext demotedRadio
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "getRadioTracks error: ${e.message}")
        }
        /* Jalur NewPipe tidak punya musicVideoType/album/browseId:
           hanya penalti kata kunci judul + dup judul. */
        val npRaw = fetchNewPipeRelatedTracks(videoId).take(50)
        val npRelated = demoteRadioAgainstRecent(
            demoteRadioTracks(npRaw, npRaw.map { radioTitleKeywordPenalty(it.title) }),
            generation
        )
        if (npRelated.isNotEmpty()) {
            if (isGenerationCurrent(generation)) synchronized(radioCache) { radioCache.put(cacheKey, Pair(npRelated, now)) }
        }
        npRelated
    }

    private fun fetchNewPipeRelatedTracks(videoId: String): List<Track> {
        return try {
            ensureExtractorReady()
            val streamInfo = StreamInfo.getInfo(service, "https://www.youtube.com/watch?v=$videoId")
            streamInfo.relatedItems.asSequence()
                .filterIsInstance<StreamInfoItem>()
                .take(50)
                .mapNotNull { item ->
                    val vid = item.url.substringAfter("v=").substringBefore("&").trim()
                    if (vid.isBlank() || vid == videoId) return@mapNotNull null
                    val rawThumb = item.thumbnails.maxByOrNull { it.width * it.height }?.url
                        ?: item.thumbnails.lastOrNull()?.url
                        ?: item.thumbnails.firstOrNull()?.url
                        ?: ""
                    sanitizeTrack(
                        Track(
                            id = vid,
                            url = "https://www.youtube.com/watch?v=$vid",
                            title = cleanTrackTitle(item.name ?: "Unknown Title"),
                            artist = item.uploaderName?.replace(" - Topic", "")?.trim() ?: "Unknown Artist",
                            thumbnailUrl = upgradeThumbnailUrl(rawThumb),
                            durationSeconds = item.duration.coerceAtLeast(0L)
                        )
                    )
                }.toList()
        } catch (e: Exception) {
            Log.d("MusicRepository", "NewPipe related tracks fallback failed: ${e.message}")
            emptyList()
        }
    }

    private fun parseWatchNextQueueItems(json: org.json.JSONObject, excludeVideoId: String?): List<Track> {
        val tabs = json.optJSONObject("contents")
            ?.optJSONObject("singleColumnMusicWatchNextResultsRenderer")
            ?.optJSONObject("tabbedRenderer")
            ?.optJSONObject("watchNextTabbedResultsRenderer")
            ?.optJSONArray("tabs") ?: return emptyList()

        var queueTab: org.json.JSONObject? = null
        for (ti in 0 until minOf(tabs.length(), 8)) {
            val q = tabs.optJSONObject(ti)?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")?.optJSONObject("musicQueueRenderer")
            if (q != null) {
                queueTab = q
                break
            }
        }
        if (queueTab == null) {
            queueTab = tabs.optJSONObject(0)?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")?.optJSONObject("musicQueueRenderer")
        }

        val items = queueTab?.optJSONObject("content")
            ?.optJSONObject("playlistPanelRenderer")?.optJSONArray("contents") ?: org.json.JSONArray()

        val out = mutableListOf<Track>()
        val seen = HashSet<String>()
        for (i in 0 until minOf(items.length(), MAX_WATCH_QUEUE_ITEMS_EXAMINED)) {
            if (out.size >= MAX_WATCH_QUEUE_TRACKS) break
            val rawItem = items.optJSONObject(i) ?: continue
            val unwrapped = rawItem.optJSONObject("playlistPanelVideoWrapperRenderer")
                ?.optJSONObject("primaryRenderer") ?: rawItem
            val r = unwrapped.optJSONObject("playlistPanelVideoRenderer") ?: continue
            val vid = r.optString("videoId", "")
            if (vid.isBlank() || vid.length > MAX_TRACK_ID_CHARS ||
                (excludeVideoId != null && vid == excludeVideoId)
            ) continue
            if (!seen.add(vid)) continue

            val t = extractRunsText(r.optJSONObject("title"))
            val a = r.optJSONObject("longBylineText")?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "Unknown Artist") ?: "Unknown Artist"
            val durStr = extractRunsText(r.optJSONObject("lengthText"))
            val durSec = parseDurationToSeconds(durStr)

            val thumbs = r.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            val thumbUrl = if (thumbs != null && thumbs.length() > 0) {
                thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "") ?: ""
            } else ""

            sanitizeTrack(
                Track(
                    id = vid,
                    url = "https://www.youtube.com/watch?v=$vid",
                    title = cleanTrackTitle(t.ifBlank { "Unknown Title" }),
                    artist = a.replace(" - Topic", "").trim().take(MAX_TRACK_ARTIST_CHARS),
                    thumbnailUrl = upgradeThumbnailUrl(thumbUrl),
                    durationSeconds = durSec
                )
            )?.let { out.add(it) }
        }
        return out
    }

    private fun extractHomeMoodChips(root: org.json.JSONObject) {
        try {
            val chips = root.optJSONObject("contents")
                ?.optJSONObject("singleColumnBrowseResultsRenderer")
                ?.optJSONArray("tabs")
                ?.optJSONObject(0)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONObject("header")
                ?.optJSONObject("chipCloudRenderer")
                ?.optJSONArray("chips") ?: return
            val map = LinkedHashMap<String, String>()
            for (i in 0 until minOf(chips.length(), MAX_MOOD_CHIPS)) {
                val chip = chips.optJSONObject(i)?.optJSONObject("chipCloudChipRenderer") ?: continue
                val text = extractRunsText(chip.optJSONObject("text")).take(MAX_SUGGESTION_CHARS)
                val params = chip.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("browseEndpoint")
                    ?.optString("params", "")
                    .orEmpty()
                if (text.isNotBlank() && params.isNotBlank() &&
                    params.length <= MAX_CONTINUATION_TOKEN_CHARS
                ) {
                    map[text] = params
                }
            }
            if (map.isNotEmpty()) {
                homeChipTokens = map
            }
        } catch (_: Exception) {}
    }

    suspend fun getExploreShelves(browseId: String): List<HomeSection> = withContext(Dispatchers.IO) {
        /* Same generation binding as playlist browse (#46). */
        val generation = accountGenerationOrNull()
        try {
            if (!isValidRemoteId(browseId)) return@withContext emptyList()
            /* Shares the mood shelvesCache (LRU 3, 5 min): re-tapping a
               recent explore chip is free, only non-empty results are
               stored, and the key binds language/region + account
               (via the home cache key) plus the browseId. */
            val exploreShelvesKey = "explore|${homeCacheKey(generation)}|$browseId"
            synchronized(shelvesCache) {
                shelvesCache.get(exploreShelvesKey)?.let { (cached, storedAtMs) ->
                    if (System.currentTimeMillis() - storedAtMs <
                        SHELVES_CACHE_TTL
                    ) {
                        return@withContext cached
                    }
                }
            }
            val json = postYtmBrowse(browseId, allowAnonymous = true, generation = generation)
                ?: return@withContext emptyList()
            if (!isGenerationCurrent(generation)) return@withContext emptyList()
            val shelves = parseYtmSections(json, "Explore")
            if (shelves.isNotEmpty() && isGenerationCurrent(generation)) {
                synchronized(shelvesCache) {
                    shelvesCache.put(
                        exploreShelvesKey,
                        Pair(shelves, System.currentTimeMillis())
                    )
                }
            }
            shelves
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MusicRepository", "getExploreShelves($browseId) error: ${e.message}")
            emptyList()
        }
    }

    private suspend fun fetchYouTubeMusicShelves(filterParams: String? = null, skipExplore: Boolean = false, generation: Long? = accountGenerationOrNull()): List<HomeSection> = withContext(Dispatchers.IO) {
        val result = mutableListOf<HomeSection>()
        try {
            val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
            val origin = "https://music.youtube.com"
            val client = HttpClientProvider.apiClient
            val (hlCode, glCode) = resolveHlGl()
            val visitorData = ensureVisitorData()
            /* Suspend + cancellable Call: cancelling the home load
               (newer load, account switch, chip switch) now stops the
               in-flight browse request instead of letting it download
               and parse a full DOM nobody will render. Both call
               sites are already inside coroutineScope, so propagation
               changes no result on the non-cancelled path. */
            suspend fun fetchBrowse(browseId: String, continuation: String? = null, params: String? = null): org.json.JSONObject? {
                val payload = org.json.JSONObject().apply {
                    put("context", org.json.JSONObject().apply {
                        put("client", org.json.JSONObject().apply {
                            put("clientName", YTM_CLIENT_NAME)
                            put("clientVersion", YTM_CLIENT_VERSION)
                            put("hl", hlCode)
                            put("gl", glCode)
                            if (!visitorData.isNullOrBlank()) {
                                put("visitorData", visitorData)
                            }
                        })
                    })
                    if (continuation != null) {
                        put("continuation", continuation)
                    } else {
                        put("browseId", browseId)
                        if (!params.isNullOrBlank()) {
                            put("params", params)
                        }
                    }
                }

                val reqBuilder = okhttp3.Request.Builder()
                    .url("$origin/youtubei/v1/browse")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", YTM_USER_AGENT)
                    .header("Origin", origin)
                    .header("Referer", "$origin/")
                    .header("X-Origin", origin)
                    .header("X-YouTube-Client-Name", "67")
                    .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)
                if (!visitorData.isNullOrBlank()) {
                    reqBuilder.header("X-Goog-Visitor-Id", visitorData)
                }

                if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/browse")) {
                    return null
                }
                reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))

                coroutineContext.ensureActive()
                client
                    .executeCancellableWithValidatedRedirects(
                        reqBuilder.build(),
                        TrustedHosts::isInnerTubeUrl
                    ).use { resp ->
                    if (resp.code == 400) invalidateVisitorDataIfCurrent(visitorData)
                    if (resp.isSuccessful) {
                        val body = resp.body.readStringCapped(MAX_INNERTUBE_BYTES) ?: return null
                        return parseInnerTubeJson(body)
                    }
                }
                return null
            }

            coroutineScope {
                val homeDeferred = async { fetchBrowse("FEmusic_home", params = filterParams) }
                /* FEmusic_explore only contributes the mood/genre rails and is not*/
                /* rendered from the refresh path, so a pull-to-refresh (skipExplore)*/
                /* skips it to save a full browse round trip. Initial and forced*/
                /* loads keep it.*/
                val exploreDeferred = if (filterParams.isNullOrBlank() && !skipExplore) {
                    async { fetchBrowse("FEmusic_explore") }
                } else null
                var homeJson = homeDeferred.await()
                var exploreJson = exploreDeferred?.await()

                val defaultHomeTitle = getLocString(com.ayashii.kuro.R.string.home_quick_picks_title, "Quick Picks")
                /* Extract the explore shelves up front and drop the
                   explore DOM before the continuation loop: the parsed
                   shelves are appended after the loop exactly as
                   before (output order unchanged), but the multi-MB
                   JSONObject tree no longer stays reachable through
                   up to 3 continuation round trips. */
                val exploreShelves = if (exploreJson != null) {
                    parseYtmSections(exploreJson, getLocString(com.ayashii.kuro.R.string.home_trending_shelf_title, "Trending Songs"))
                } else {
                    emptyList()
                }
                exploreJson = null
                if (homeJson != null) {
                    if (filterParams.isNullOrBlank() && isGenerationCurrent(generation)) {
                        extractHomeMoodChips(homeJson)
                    }
                    result.addAll(
                        parseYtmSections(homeJson, defaultHomeTitle)
                            .take(MAX_HOME_SECTIONS_TOTAL)
                    )
                    var homeCont = homeJson.optJSONObject("contents")
                        ?.optJSONObject("singleColumnBrowseResultsRenderer")
                        ?.optJSONArray("tabs")
                        ?.optJSONObject(0)
                        ?.optJSONObject("tabRenderer")
                        ?.optJSONObject("content")
                        ?.optJSONObject("sectionListRenderer")
                        ?.optJSONArray("continuations")
                        ?.optJSONObject(0)
                        ?.optJSONObject("nextContinuationData")
                        ?.optString("continuation")
                        ?.takeIf { it.isNotBlank() && it.length <= MAX_CONTINUATION_TOKEN_CHARS }
                    /* Sections, chips and token are extracted; release
                       the home DOM before paging continuations. */
                    homeJson = null
                    val maxContPages = if (skipExplore) {
                        MAX_CONT_PAGES_REFRESH
                    } else if (filterParams.isNullOrBlank()) {
                        MAX_CONT_PAGES_INITIAL
                    } else {
                        3
                    }
                    var contPages = 0
                    /* Stop paging once 12 sections are in hand (UI
                       renders 6): further pages only added shelves
                       personalization could never surface. */
                    while (homeCont != null && contPages < maxContPages &&
                        result.size < MAX_HOME_SECTIONS_BEFORE_CONTINUATION
                    ) {
                        var nextHomeJson: org.json.JSONObject? =
                            fetchBrowse("FEmusic_home", homeCont) ?: break
                        var contSecList = nextHomeJson?.optJSONObject("continuationContents")
                            ?.optJSONObject("sectionListContinuation")
                        var contSections = contSecList?.optJSONArray("contents")
                        if (contSections != null) {
                            result.addAll(
                                parseYtmSectionsArray(contSections, defaultHomeTitle)
                                    .take(MAX_HOME_SECTIONS_TOTAL - result.size)
                            )
                        }
                        homeCont = contSecList?.optJSONArray("continuations")
                            ?.optJSONObject(0)
                            ?.optJSONObject("nextContinuationData")
                            ?.optString("continuation")
                            ?.takeIf { it.isNotBlank() && it.length <= MAX_CONTINUATION_TOKEN_CHARS }
                        /* Release this page's DOM before the next
                           fetch allocates its own. */
                        contSections = null
                        contSecList = null
                        nextHomeJson = null
                        contPages++
                    }
                }
                if (exploreShelves.isNotEmpty() &&
                    result.size < MAX_HOME_SECTIONS_TOTAL
                ) {
                    result.addAll(exploreShelves.take(MAX_HOME_SECTIONS_TOTAL - result.size))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MusicRepository", "fetchYouTubeMusicShelves error: ${e.message}")
        }
        result
    }

    private fun extractRunsText(obj: org.json.JSONObject?): String {
        val runs = obj?.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        /* Bounded runs and total length: a crafted runs array must
           not concatenate megabytes into a title/comment string.
           Callers cap further to their field's limit. */
        for (i in 0 until minOf(runs.length(), MAX_RUNS_EXAMINED)) {
            if (sb.length >= MAX_RUNS_TEXT_CHARS) break
            sb.append(
                runs.optJSONObject(i)?.optString("text", "").orEmpty()
                    .take(MAX_RUNS_TEXT_CHARS - sb.length)
            )
        }
        return sb.toString().trim()
    }

    private fun parseYtmSections(root: org.json.JSONObject, defaultTitle: String): List<HomeSection> {
        val tabs = root.optJSONObject("contents")
            ?.optJSONObject("singleColumnBrowseResultsRenderer")
            ?.optJSONArray("tabs") ?: return emptyList()
        val sections = tabs.optJSONObject(0)
            ?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents") ?: return emptyList()
        return parseYtmSectionsArray(sections, defaultTitle)
    }

    private fun parseYtmSectionsArray(sections: org.json.JSONArray, defaultTitle: String): List<HomeSection> {
        val list = mutableListOf<HomeSection>()
        try {
            for (s in 0 until minOf(sections.length(), MAX_HOME_SECTIONS_EXAMINED)) {
                if (list.size >= MAX_HOME_SECTIONS_PER_RESPONSE) break
                val secNode = sections.optJSONObject(s) ?: continue
                val gridObj = secNode.optJSONObject("gridRenderer")
                val shelfObj = secNode.optJSONObject("musicCarouselShelfRenderer")
                    ?: secNode.optJSONObject("musicShelfRenderer")
                    ?: secNode.optJSONObject("musicPlaylistShelfRenderer")
                    ?: gridObj
                    ?: continue

                val headerRenderer = shelfObj.optJSONObject("header")
                    ?.optJSONObject("musicCarouselShelfBasicHeaderRenderer")
                val hRuns = headerRenderer?.optJSONObject("title")?.optJSONArray("runs")
                    ?: shelfObj.optJSONObject("title")?.optJSONArray("runs")
                var shelfTitle = ""
                if (hRuns != null) {
                    val sb = StringBuilder()
                    for (k in 0 until minOf(hRuns.length(), MAX_RUNS_EXAMINED)) {
                        if (sb.length >= MAX_TRACK_TITLE_CHARS) break
                        sb.append(
                            hRuns.optJSONObject(k)?.optString("text", "").orEmpty()
                                .take(MAX_TRACK_TITLE_CHARS - sb.length)
                        )
                    }
                    shelfTitle = sb.toString().trim()
                }
                if (shelfTitle.isBlank()) shelfTitle = defaultTitle

                val sRuns = headerRenderer?.optJSONObject("strapline")?.optJSONArray("runs")
                var strapline = ""
                if (sRuns != null) {
                    val sb = StringBuilder()
                    for (k in 0 until minOf(sRuns.length(), MAX_RUNS_EXAMINED)) {
                        if (sb.length >= MAX_TRACK_ARTIST_CHARS) break
                        sb.append(
                            sRuns.optJSONObject(k)?.optString("text", "").orEmpty()
                                .take(MAX_TRACK_ARTIST_CHARS - sb.length)
                        )
                    }
                    strapline = sb.toString().trim()
                }

                var headerAvatarUrl: String? = null
                val headerThumbs = headerRenderer?.optJSONObject("thumbnail")
                    ?.optJSONObject("musicThumbnailRenderer")
                    ?.optJSONObject("thumbnail")
                    ?.optJSONArray("thumbnails")
                if (headerThumbs != null && headerThumbs.length() > 0) {
                    val rawAvatar = headerThumbs.optJSONObject(headerThumbs.length() - 1)?.optString("url", "").orEmpty()
                    if (rawAvatar.isNotBlank()) headerAvatarUrl = upgradeThumbnailUrl(rawAvatar)
                }

                val items = shelfObj.optJSONArray("contents") ?: shelfObj.optJSONArray("items") ?: continue
                val tracks = mutableListOf<Track>()
                /* Precomputed dedup keys (efficiency #7, same pattern as
                   KuroNativeCore.rankRadioTracks): normalize each track's
                   title/artist once instead of re-normalizing both sides
                   (4 JNI title cleans) for every O(n^2) comparison. */
                val trackTitleKeys = ArrayList<String>()
                val trackArtistKeys = ArrayList<String>()
                var hasResponsiveRows = false
                /* Cap examined items and kept tracks before the
                   quadratic variant dedup below (#17): at most
                   MAX_HOME_TRACKS_PER_SHELF^2/2 comparisons per
                   shelf, on already length-capped title/artist. */
                for (i in 0 until minOf(items.length(), MAX_HOME_ITEMS_PER_SHELF)) {
                    if (tracks.size >= MAX_HOME_TRACKS_PER_SHELF) break
                    val it = items.optJSONObject(i) ?: continue
                    if (it.has("musicResponsiveListItemRenderer")) hasResponsiveRows = true
                    val track = parseSingleTrackItem(it) ?: continue
                    val titleKey = com.ayashii.kuro.data.native.KuroNativeCore
                        .normalizeSongTitleKey(track.title)
                    val artistKey = com.ayashii.kuro.data.native.KuroNativeCore
                        .normalizeSongTitleKey(track.artist)
                    var duplicate = false
                    for (keptIdx in tracks.indices) {
                        if (com.ayashii.kuro.data.native.KuroNativeCore.isDuplicateOrVariantTrack(
                                track.id, titleKey, artistKey,
                                tracks[keptIdx].id, trackTitleKeys[keptIdx], trackArtistKeys[keptIdx]
                            )
                        ) {
                            duplicate = true
                            break
                        }
                    }
                    if (!duplicate) {
                        tracks.add(track)
                        trackTitleKeys.add(titleKey)
                        trackArtistKeys.add(artistKey)
                    }
                }

                if (tracks.isNotEmpty()) {
                    val lowerTitle = shelfTitle.lowercase()
                    val lowerSub = strapline.lowercase()
                    val layoutType = when {
                        gridObj != null || "speed dial" in lowerTitle -> HomeSectionType.SPEED_DIAL
                        "similar to" in lowerSub || !headerAvatarUrl.isNullOrBlank() -> HomeSectionType.SIMILAR_TO
                        hasResponsiveRows || "quick picks" in lowerTitle || "covers" in lowerTitle || "trending songs" in lowerTitle || "long listens" in lowerTitle -> HomeSectionType.COMPACT_COLUMNS
                        "forgotten" in lowerTitle || "live" in lowerTitle || "performances" in lowerTitle || "videos" in lowerTitle -> HomeSectionType.WIDE_CARDS
                        else -> HomeSectionType.SQUARE_CAROUSEL
                    }
                    list.add(
                        HomeSection(
                            title = shelfTitle,
                            subtitle = strapline,
                            tracks = tracks,
                            layoutType = layoutType,
                            headerAvatarUrl = headerAvatarUrl
                        )
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "parseYtmSections error: ${e.message}")
        }
        return list
    }

    private fun parseSingleTrackItem(it: org.json.JSONObject): Track? {
        try {
            if (it.has("musicResponsiveListItemRenderer")) {
                val r = it.getJSONObject("musicResponsiveListItemRenderer")
                val cols = r.optJSONArray("flexColumns") ?: return null
                if (cols.length() < 1) return null

                val col0Runs = cols.optJSONObject(0)
                    ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                    ?.optJSONObject("text")?.optJSONArray("runs") ?: return null
                if (col0Runs.length() == 0) return null

                val title = col0Runs.optJSONObject(0)?.optString("text", "") ?: ""
                if (title.isBlank()) return null

                val videoId = extractVideoIdFromResponsiveItem(r, cols)
                var browseId = r.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("browseEndpoint")
                    ?.optString("browseId", "")
                    .orEmpty()
                if (browseId.isBlank()) {
                    browseId = col0Runs.optJSONObject(0)
                        ?.optJSONObject("navigationEndpoint")
                        ?.optJSONObject("browseEndpoint")
                        ?.optString("browseId", "")
                        .orEmpty()
                }
                var playlistId = r.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("watchPlaylistEndpoint")
                    ?.optString("playlistId", "")
                    .orEmpty()
                if (playlistId.isBlank()) {
                    playlistId = r.optJSONObject("overlay")
                        ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                        ?.optJSONObject("content")
                        ?.optJSONObject("musicPlayButtonRenderer")
                        ?.optJSONObject("playNavigationEndpoint")
                        ?.optJSONObject("watchPlaylistEndpoint")
                        ?.optString("playlistId", "")
                        .orEmpty()
                }
                if (videoId.isBlank() && browseId.isBlank() && playlistId.isBlank()) return null

                val fixedCols = r.optJSONArray("fixedColumns")
                val (artist, durationSec) = extractArtistAndDuration(cols, fixedCols)
                /* Artist channel id from the byline run, for the
                   Artists-tab fallback; never the item browseId. */
                var artistBrowseId = ""
                for (c in 1 until minOf(cols.length(), 8)) {
                    val runs = cols.optJSONObject(c)
                        ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                        ?.optJSONObject("text")?.optJSONArray("runs") ?: continue
                    for (k in 0 until minOf(runs.length(), MAX_RUNS_EXAMINED)) {
                        val b = runs.optJSONObject(k)
                            ?.optJSONObject("navigationEndpoint")
                            ?.optJSONObject("browseEndpoint")
                            ?.optString("browseId", "").orEmpty()
                        if (b.startsWith("UC") || b.startsWith("MPLAUC")) {
                            artistBrowseId = b
                            break
                        }
                    }
                    if (artistBrowseId.isNotBlank()) break
                }

                var thumbUrl = ""
                val thumbs = r.optJSONObject("thumbnail")
                    ?.optJSONObject("musicThumbnailRenderer")
                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                if (thumbs != null && thumbs.length() > 0) {
                    thumbUrl = thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "") ?: ""
                }

                if (videoId.length > MAX_TRACK_ID_CHARS ||
                    playlistId.length > MAX_TRACK_ID_CHARS ||
                    browseId.length > MAX_TRACK_ID_CHARS
                ) return null
                val effectiveId = videoId.ifBlank { playlistId.ifBlank { browseId } }
                val effectiveUrl = if (videoId.isNotBlank()) {
                    "https://www.youtube.com/watch?v=$videoId"
                } else {
                    "https://music.youtube.com/playlist?list=${playlistId.ifBlank { browseId }}"
                }

                return sanitizeTrack(
                    Track(
                        id = effectiveId,
                        url = effectiveUrl,
                        title = cleanTrackTitle(title),
                        artist = artist,
                        thumbnailUrl = upgradeThumbnailUrl(thumbUrl),
                        durationSeconds = durationSec,
                        browseId = browseId.takeIf { it.isNotBlank() },
                        playlistId = playlistId.takeIf { it.isNotBlank() },
                        artistBrowseId = artistBrowseId.takeIf { it.isNotBlank() }
                    )
                )
            } else if (it.has("musicTwoRowItemRenderer")) {
                val r = it.getJSONObject("musicTwoRowItemRenderer")
                val titleRuns = r.optJSONObject("title")?.optJSONArray("runs") ?: return null
                if (titleRuns.length() == 0) return null

                val title = titleRuns.optJSONObject(0)?.optString("text", "") ?: ""
                var videoId = r.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("watchEndpoint")
                    ?.optString("videoId", "") ?: ""
                if (videoId.isBlank()) {
                    videoId = r.optJSONObject("thumbnailOverlay")
                        ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                        ?.optJSONObject("content")
                        ?.optJSONObject("musicPlayButtonRenderer")
                        ?.optJSONObject("playNavigationEndpoint")
                        ?.optJSONObject("watchEndpoint")
                        ?.optString("videoId", "")
                        .orEmpty()
                }
                if (videoId.isBlank()) {
                    val menuItems = r.optJSONObject("menu")?.optJSONObject("menuRenderer")?.optJSONArray("items")
                    if (menuItems != null) {
                        for (m in 0 until minOf(menuItems.length(), 32)) {
                            val mVid = menuItems.optJSONObject(m)
                                ?.optJSONObject("menuNavigationItemRenderer")
                                ?.optJSONObject("navigationEndpoint")
                                ?.optJSONObject("watchEndpoint")
                                ?.optString("videoId", "")
                                .orEmpty()
                            if (mVid.isNotBlank()) {
                                videoId = mVid
                                break
                            }
                        }
                    }
                }
                val browseId = r.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("browseEndpoint")
                    ?.optString("browseId", "")
                    .orEmpty()
                var playlistId = r.optJSONObject("navigationEndpoint")
                    ?.optJSONObject("watchPlaylistEndpoint")
                    ?.optString("playlistId", "")
                    .orEmpty()
                if (playlistId.isBlank()) {
                    playlistId = r.optJSONObject("thumbnailOverlay")
                        ?.optJSONObject("musicItemThumbnailOverlayRenderer")
                        ?.optJSONObject("content")
                        ?.optJSONObject("musicPlayButtonRenderer")
                        ?.optJSONObject("playNavigationEndpoint")
                        ?.optJSONObject("watchPlaylistEndpoint")
                        ?.optString("playlistId", "")
                        .orEmpty()
                }
                if (videoId.isBlank() && browseId.isBlank() && playlistId.isBlank()) return null

                val subtitleRuns = r.optJSONObject("subtitle")?.optJSONArray("runs")
                var artist = "Unknown Artist"
                if (subtitleRuns != null) {
                    val parts = mutableListOf<String>()
                    for (k in 0 until minOf(subtitleRuns.length(), MAX_RUNS_EXAMINED)) {
                        if (parts.size >= 2) break
                        val txt = subtitleRuns.optJSONObject(k)?.optString("text", "")?.trim().orEmpty()
                            .take(MAX_TRACK_ARTIST_CHARS)
                        if (txt.isNotBlank() && txt != "•" && txt != "·") {
                            parts.add(txt.replace(" - Topic", "").trim())
                        }
                    }
                    if (parts.isNotEmpty()) {
                        artist = parts.take(2).joinToString(" • ").take(MAX_TRACK_ARTIST_CHARS)
                    }
                }

                var thumbUrl = ""
                val thumbs = r.optJSONObject("thumbnailRenderer")
                    ?.optJSONObject("musicThumbnailRenderer")
                    ?.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                if (thumbs != null && thumbs.length() > 0) {
                    thumbUrl = thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "") ?: ""
                }

                if (videoId.length > MAX_TRACK_ID_CHARS ||
                    playlistId.length > MAX_TRACK_ID_CHARS ||
                    browseId.length > MAX_TRACK_ID_CHARS
                ) return null
                val effectiveId = videoId.ifBlank { playlistId.ifBlank { browseId } }
                val effectiveUrl = if (videoId.isNotBlank()) {
                    "https://www.youtube.com/watch?v=$videoId"
                } else {
                    "https://music.youtube.com/playlist?list=${playlistId.ifBlank { browseId }}"
                }

                return sanitizeTrack(
                    Track(
                        id = effectiveId,
                        url = effectiveUrl,
                        title = cleanTrackTitle(title),
                        artist = artist,
                        thumbnailUrl = upgradeThumbnailUrl(thumbUrl),
                        durationSeconds = 0L,
                        browseId = browseId.takeIf { it.isNotBlank() },
                        playlistId = playlistId.takeIf { it.isNotBlank() }
                    )
                )
            }
        } catch (_: Exception) {}
        return null
    }

    private fun resolveActiveSubQuality(
        quality: com.ayashii.kuro.data.settings.AudioQuality
    ): com.ayashii.kuro.data.settings.AudioSubQuality {
        return try {
            val active = com.ayashii.kuro.data.settings.SettingsManager.getInstance().audioSubQuality.value
            if (active.parent == quality) active else com.ayashii.kuro.data.settings.AudioSubQuality.defaultFor(quality)
        } catch (_: Throwable) {
            com.ayashii.kuro.data.settings.AudioSubQuality.defaultFor(quality)
        }
    }

    /* Shared single-flight: caller yang batal tidak membunuh resolve
       untuk caller lain; hasil tetap masuk streamUrlCache. */
    private suspend fun sharedStreamResolve(
        flightKey: String,
        block: suspend () -> String?
    ): String? {
        val deferred = synchronized(streamInFlight) {
            streamInFlight[flightKey] ?: repositoryScope.async { block() }.also { created ->
                streamInFlight[flightKey] = created
                created.invokeOnCompletion {
                    synchronized(streamInFlight) {
                        if (streamInFlight[flightKey] === created) {
                            streamInFlight.remove(flightKey)
                        }
                    }
                }
            }
        }
        return deferred.await()
    }

    suspend fun getAudioStreamUrl(
        url: String,
        quality: com.ayashii.kuro.data.settings.AudioQuality = com.ayashii.kuro.data.settings.AudioQuality.HIGH,
        subQualityOverride: com.ayashii.kuro.data.settings.AudioSubQuality? = null
    ): String? {
        val generation = accountGenerationOrNull()
        val subQuality = subQualityOverride ?: resolveActiveSubQuality(quality)
        val cacheKey = "$url#${quality.name}#${subQuality.name}"
        val now = System.currentTimeMillis()
        synchronized(streamUrlCache) {
            streamUrlCache.get(cacheKey)?.let { (cachedUrl, timestamp) ->
                if (now - timestamp < CACHE_EXPIRY_MS && TrustedHosts.isStreamUrl(cachedUrl)) {
                    return cachedUrl
                }
            }
        }
        return sharedStreamResolve("${generation ?: -1L}|$cacheKey") {
            resolveAudioStreamUrlUncached(url, cacheKey, subQuality, generation)
        }
    }

    private suspend fun resolveAudioStreamUrlUncached(
        url: String,
        cacheKey: String,
        subQuality: com.ayashii.kuro.data.settings.AudioSubQuality,
        generation: Long?
    ): String? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()

        try {
            ensureExtractorReady()
            val streamInfo = StreamInfo.getInfo(service, url)
            val audioStreams = streamInfo.audioStreams
            /* Only https streams on googlevideo/youtube hosts may reach the
               player or downloader; an http or internal-host URL from a
               compromised stream-info response is discarded. */
            val httpAudios = audioStreams.filter { it.content != null && TrustedHosts.isStreamUrl(it.content) }

            val opusStreams = httpAudios.filter {
                it.format == org.schabi.newpipe.extractor.MediaFormat.WEBMA_OPUS ||
                it.format == org.schabi.newpipe.extractor.MediaFormat.WEBMA ||
                it.format?.name.equals("webm", ignoreCase = true) ||
                it.format?.name.equals("opus", ignoreCase = true) ||
                it.content.contains("audio%2Fwebm") ||
                it.content.contains("itag=251") ||
                it.content.contains("itag=250") ||
                it.content.contains("itag=249")
            }

            val m4aStreams = httpAudios.filter {
                it.format == org.schabi.newpipe.extractor.MediaFormat.M4A ||
                it.format?.name.equals("m4a", ignoreCase = true) ||
                it.format?.suffix.equals("m4a", ignoreCase = true) ||
                it.format.toString().contains("M4A", ignoreCase = true) ||
                it.content.contains("audio%2Fmp4") ||
                it.content.contains("itag=140") ||
                it.content.contains("itag=141") ||
                it.content.contains("itag=139")
            }

            val preferredPool = if (subQuality.preferOpus) {
                opusStreams.ifEmpty { httpAudios }
            } else {
                m4aStreams.ifEmpty { httpAudios }
            }

            val chosenAudio = when (subQuality) {
                com.ayashii.kuro.data.settings.AudioSubQuality.HIGH_OPUS_160 -> {
                    opusStreams.maxByOrNull { it.averageBitrate }
                        ?: httpAudios.maxByOrNull { it.averageBitrate }
                }
                com.ayashii.kuro.data.settings.AudioSubQuality.HIGH_M4A_256 -> {
                    m4aStreams.maxByOrNull { it.averageBitrate }
                        ?: httpAudios.maxByOrNull { it.averageBitrate }
                }
                com.ayashii.kuro.data.settings.AudioSubQuality.MED_M4A_128,
                com.ayashii.kuro.data.settings.AudioSubQuality.MED_OPUS_128 -> {
                    preferredPool.minByOrNull { kotlin.math.abs(it.averageBitrate - 128) }
                        ?: httpAudios.minByOrNull { kotlin.math.abs(it.averageBitrate - 128) }
                }
                com.ayashii.kuro.data.settings.AudioSubQuality.LOW_OPUS_70 -> {
                    preferredPool.minByOrNull { kotlin.math.abs(it.averageBitrate - 70) }
                        ?: httpAudios.minByOrNull { it.averageBitrate }
                }
                com.ayashii.kuro.data.settings.AudioSubQuality.LOW_OPUS_50 -> {
                    preferredPool.filter { it.averageBitrate > 0 }.minByOrNull { it.averageBitrate }
                        ?: preferredPool.minByOrNull { it.averageBitrate }
                        ?: httpAudios.filter { it.averageBitrate > 0 }.minByOrNull { it.averageBitrate }
                        ?: httpAudios.minByOrNull { it.averageBitrate }
                }
                com.ayashii.kuro.data.settings.AudioSubQuality.LOW_M4A_48 -> {
                    m4aStreams.filter { it.averageBitrate > 0 }.minByOrNull { it.averageBitrate }
                        ?: m4aStreams.minByOrNull { it.averageBitrate }
                        ?: httpAudios.filter { it.averageBitrate > 0 }.minByOrNull { it.averageBitrate }
                        ?: httpAudios.minByOrNull { it.averageBitrate }
                }
            } ?: httpAudios.maxByOrNull { it.averageBitrate } ?: httpAudios.firstOrNull()

            val resolved = chosenAudio?.content ?: run {
                streamInfo.videoStreams
                    .filter { it.content != null && TrustedHosts.isStreamUrl(it.content) }
                    .firstOrNull()?.content
            }
            if (resolved != null && isGenerationCurrent(generation)) {
                synchronized(streamUrlCache) {
                    streamUrlCache.put(cacheKey, Pair(resolved, now))
                }
            }
            resolved
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to get audio stream for $url: ${e.message}", e)
            null
        }
    }

    fun evictStreamUrl(songUrl: String) {
        synchronized(streamUrlCache) {
            val snapshot = streamUrlCache.snapshot()
            for (key in snapshot.keys) {
                if (key == songUrl || key.startsWith("$songUrl#") || snapshot[key]?.first == songUrl) {
                    streamUrlCache.remove(key)
                }
            }
        }
    }

    suspend fun getAudioStream(
        url: String,
        quality: com.ayashii.kuro.data.settings.AudioQuality = com.ayashii.kuro.data.settings.AudioQuality.HIGH
    ): ResolvedStream? = withContext(Dispatchers.IO) {
        val streamUrl = getAudioStreamUrl(url, quality) ?: return@withContext null
        val mime = if (
            streamUrl.contains("audio%2Fwebm") ||
            streamUrl.contains("audio/webm") ||
            streamUrl.contains("itag=251") ||
            streamUrl.contains("itag=250") ||
            streamUrl.contains("itag=249") ||
            streamUrl.contains("itag=774")
        ) {
            "audio/webm"
        } else if (
            streamUrl.contains("audio%2Fmp4") ||
            streamUrl.contains("audio/mp4") ||
            streamUrl.contains("itag=140") ||
            streamUrl.contains("itag=141") ||
            streamUrl.contains("itag=139")
        ) {
            "audio/mp4"
        } else {
            null
        }
        ResolvedStream(streamUrl, mime)
    }

    suspend fun getFallbackStreamUrl(url: String): String? {
        /* Fallback = opus maksimum, sama dengan kunci HIGH_OPUS_160:
           pakai cache + single-flight yang sama, hasil resolve masuk
           cache supaya error berikutnya tidak resolve dari nol. */
        val generation = accountGenerationOrNull()
        val cacheKey = "$url#HIGH#HIGH_OPUS_160"
        val now = System.currentTimeMillis()
        synchronized(streamUrlCache) {
            streamUrlCache.get(cacheKey)?.let { (cachedUrl, timestamp) ->
                if (now - timestamp < CACHE_EXPIRY_MS && TrustedHosts.isStreamUrl(cachedUrl)) {
                    return cachedUrl
                }
            }
        }
        return sharedStreamResolve("${generation ?: -1L}|$cacheKey") {
            resolveFallbackStreamUrlUncached(url, cacheKey, generation)
        }
    }

    private suspend fun resolveFallbackStreamUrlUncached(
        url: String,
        cacheKey: String,
        generation: Long?
    ): String? = withContext(Dispatchers.IO) {
        try {
            ensureExtractorReady()
            val streamInfo = StreamInfo.getInfo(service, url)
            val audioStreams = streamInfo.audioStreams
            val httpAudios = audioStreams.filter { it.content != null && TrustedHosts.isStreamUrl(it.content) }
            val opusStream = httpAudios.filter {
                it.format == org.schabi.newpipe.extractor.MediaFormat.WEBMA_OPUS ||
                it.format == org.schabi.newpipe.extractor.MediaFormat.WEBMA ||
                it.format?.name.equals("webm", ignoreCase = true) ||
                it.format?.name.equals("opus", ignoreCase = true)
            }.maxByOrNull { it.averageBitrate }
            val resolved = opusStream?.content
                ?: httpAudios.maxByOrNull { it.averageBitrate }?.content
            if (resolved != null && isGenerationCurrent(generation)) {
                synchronized(streamUrlCache) {
                    streamUrlCache.put(
                        cacheKey,
                        Pair(resolved, System.currentTimeMillis())
                    )
                }
            }
            resolved
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Two-way YouTube Music Like/Unlike synchronization via InnerTube API.
     * Mutates the user's official YouTube Music "Liked Music" library when logged in.
     */
    suspend fun reportPlaybackToYouTubeMusic(
        videoId: String,
        expectedGeneration: Long? = accountGenerationOrNull()
    ): Boolean = withContext(Dispatchers.IO) {
        if (videoId.isBlank()) return@withContext false
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        if (!auth.isLoggedIn() || auth.getCookie().isNullOrBlank()) return@withContext false
        if (!isGenerationCurrent(expectedGeneration)) return@withContext false

        try {
            val origin = "https://music.youtube.com"
            val (hlCode, glCode) = resolveHlGl()
            val cpnChars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
            val rng = java.util.Random()
            val cpn = (1..16).map { cpnChars[rng.nextInt(cpnChars.length)] }.joinToString("")

            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        put("hl", hlCode)
                        put("gl", glCode)
                    })
                })
                put("videoId", videoId)
                put("cpn", cpn)
                put("playbackContext", org.json.JSONObject().apply {
                    put("contentPlaybackContext", org.json.JSONObject().apply {
                        put("signatureTimestamp", 20024)
                    })
                })
            }

            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/player")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, expectedGeneration, "$origin/youtubei/v1/player")) {
                return@withContext false
            }
            reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))

            val playerJsonStr = HttpClientProvider.apiClient
                .executeWithValidatedRedirects(
                    reqBuilder.build(),
                    TrustedHosts::isInnerTubeUrl
                ).use { resp ->
                if (!resp.isSuccessful) return@withContext false
                resp.body.readStringCapped(MAX_INNERTUBE_BYTES).orEmpty()
            }
            if (playerJsonStr.isBlank()) return@withContext false

            val playerJson = parseInnerTubeJson(playerJsonStr) ?: return@withContext false
            val trackingUrl = playerJson.optJSONObject("playbackTracking")
                ?.optJSONObject("videostatsPlaybackUrl")
                ?.optString("baseUrl", "")
                .orEmpty()

            val watchtimeUrl = playerJson.optJSONObject("playbackTracking")
                ?.optJSONObject("videostatsWatchtimeUrl")
                ?.optString("baseUrl", "")
                .orEmpty()

            /* The tracking/watchtime pings are separate authenticated
               requests: if the account changed since playback started, they
               must not be sent with the new account's cookie. Their URLs
               come from the player response body, so each one is pinged
               only when it is strict https (port 443, no userinfo) on a
               youtube.com host; applyAuthToRequest re-checks the host
               allowlist before attaching credentials. An untrusted
               tracking URL is skipped (not fetched unauthenticated either:
               it could point inside the user's LAN) without blocking the
               watchtime ping.
               Run-2 finding 47: validating only the initial URL is not
               enough, because OkHttp follows redirects by default and an
               anonymous ping carries no credentials, so the base client's
               credential interceptor would not abort a 3xx to an arbitrary
               or private/loopback host (a signed-in ping was already
               aborted off the auth allowlist, but not off a non-443 or
               userinfo hop on a youtube.com host).
               Run-3 #34: hops are now followed manually on apiClient
               (automatic redirects off, total callTimeout on) and each
               Location is validated against the same strict shape +
               tracking allowlist before the next request is issued, so
               youtube.com -> youtube.com redirects keep working for
               signed-in and anonymous pings alike while a blocked hop
               is never even connected to. The previous network
               interceptor only aborted after DNS/connect/TLS. */
            if (!isGenerationCurrent(expectedGeneration)) return@withContext false

            val pingClient = HttpClientProvider.apiClient

            fun ping(rawUrl: String, extraParams: List<Pair<String, String>>): Boolean {
                val parsed = rawUrl.toHttpUrlOrNull() ?: return false
                if (!parsed.hasStrictHttpsShape() ||
                    !TrustedHosts.isTrackingUrl(rawUrl)
                ) return false
                if (!isGenerationCurrent(expectedGeneration)) return false
                val urlBuilder = parsed.newBuilder()
                for ((name, value) in extraParams) {
                    urlBuilder.addQueryParameter(name, value)
                }
                val finalUrl = urlBuilder.build().toString()
                val pingBuilder = okhttp3.Request.Builder()
                    .url(finalUrl)
                    .header("User-Agent", YTM_USER_AGENT)
                    .header("Origin", origin)
                    .header("Referer", "$origin/")
                    .get()
                if (!auth.applyAuthToRequest(pingBuilder, null, origin, expectedGeneration, finalUrl)) {
                    return false
                }
                /* A blocked redirect hop surfaces as the unfollowed 3xx
                   response; that (or any IO failure) fails only this
                   ping, never the other one. */
                return try {
                    pingClient.executeWithValidatedRedirects(pingBuilder.build()) { hopUrl ->
                        hopUrl.hasStrictHttpsShape() &&
                            TrustedHosts.isTrackingUrl(hopUrl.toString())
                    }.use { resp -> !resp.isRedirect }
                } catch (e: java.io.IOException) {
                    false
                }
            }

            val trackingSent = ping(
                trackingUrl,
                listOf("ver" to "2", "c" to "WEB_REMIX", "cpn" to cpn, "el" to "detailpage")
            )
            ping(
                watchtimeUrl,
                listOf(
                    "ver" to "2", "c" to "WEB_REMIX", "cpn" to cpn, "el" to "detailpage",
                    "st" to "0", "et" to "30", "cmt" to "30", "state" to "playing"
                )
            )
            trackingSent
        } catch (e: Exception) {
            Log.d("MusicRepository", "Playback reporting skipped: ${e.message}")
            false
        }
    }

    suspend fun setTrackLikeStatus(
        videoId: String,
        isLiked: Boolean,
        expectedGeneration: Long? = accountGenerationOrNull()
    ): Boolean = withContext(Dispatchers.IO) {
        if (videoId.isBlank()) return@withContext false
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        val cookie = auth.getCookie()
        if (cookie.isNullOrBlank()) return@withContext false
        if (!isGenerationCurrent(expectedGeneration)) return@withContext false

        try {
            val origin = "https://music.youtube.com"
            val endpoint = if (isLiked) "like/like" else "like/removelike"

            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        val (hlCode, glCode) = resolveHlGl()
                        put("hl", hlCode)
                        put("gl", glCode)
                    })
                })
                put("target", org.json.JSONObject().apply {
                    put("videoId", videoId)
                })
            }

            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/$endpoint")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, expectedGeneration, "$origin/youtubei/v1/$endpoint")) {
                return@withContext false
            }
            val reqBody = payload.toString().toRequestBody("application/json".toMediaType())
            val req = reqBuilder.post(reqBody).build()

            HttpClientProvider.apiClient.executeWithValidatedRedirects(req, TrustedHosts::isInnerTubeUrl).use { resp ->
                resp.isSuccessful
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to sync like status to YTM: ${e.message}")
            false
        }
    }

    /* Dislike ke YTM, pola persis setTrackLikeStatus: hanya saat login
       (cookie ada), generation guard, auth + redirect tervalidasi yang
       sama, dan kegagalan diam-diam (return false, tanpa UI error). */
    suspend fun setTrackDislikeStatus(
        videoId: String,
        expectedGeneration: Long? = accountGenerationOrNull()
    ): Boolean = withContext(Dispatchers.IO) {
        if (videoId.isBlank()) return@withContext false
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        val cookie = auth.getCookie()
        if (cookie.isNullOrBlank()) return@withContext false
        if (!isGenerationCurrent(expectedGeneration)) return@withContext false

        try {
            val origin = "https://music.youtube.com"
            val endpoint = "like/dislike"

            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        val (hlCode, glCode) = resolveHlGl()
                        put("hl", hlCode)
                        put("gl", glCode)
                    })
                })
                put("target", org.json.JSONObject().apply {
                    put("videoId", videoId)
                })
            }

            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/$endpoint")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, expectedGeneration, "$origin/youtubei/v1/$endpoint")) {
                return@withContext false
            }
            val reqBody = payload.toString().toRequestBody("application/json".toMediaType())
            val req = reqBuilder.post(reqBody).build()

            HttpClientProvider.apiClient.executeWithValidatedRedirects(req, TrustedHosts::isInnerTubeUrl).use { resp ->
                resp.isSuccessful
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to sync dislike status to YTM: ${e.message}")
            false
        }
    }

    private fun postYtmBrowse(
        browseId: String,
        continuation: String? = null,
        allowAnonymous: Boolean = false,
        generation: Long? = accountGenerationOrNull()
    ): org.json.JSONObject? {
        if (!isValidRemoteId(browseId)) return null
        if (continuation != null && continuation.length > MAX_CONTINUATION_TOKEN_CHARS) return null
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        val cookie = auth.getCookie()
        if (!allowAnonymous && cookie.isNullOrBlank()) return null

        val origin = "https://music.youtube.com"
        val (hlCode, glCode) = resolveHlGl()
        val visitorData = ensureVisitorData()
        val payload = org.json.JSONObject().apply {
            put("context", org.json.JSONObject().apply {
                put("client", org.json.JSONObject().apply {
                    put("clientName", YTM_CLIENT_NAME)
                    put("clientVersion", YTM_CLIENT_VERSION)
                    put("hl", hlCode)
                    put("gl", glCode)
                    if (!visitorData.isNullOrBlank()) {
                        put("visitorData", visitorData)
                    }
                })
            })
            if (continuation != null) {
                put("continuation", continuation)
            } else {
                put("browseId", browseId)
            }
        }

        val client = HttpClientProvider.apiClient
        val reqBuilder = okhttp3.Request.Builder()
            .url("$origin/youtubei/v1/browse")
            .header("Content-Type", "application/json")
            .header("User-Agent", YTM_USER_AGENT)
            .header("Origin", origin)
            .header("Referer", "$origin/")
            .header("X-Origin", origin)
            .header("X-YouTube-Client-Name", "67")
            .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)
        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }

        /* Every page of a paginated fetch passes the generation captured at
           the start, so pagination can never drift onto a new account. */
        if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/browse")) {
            return null
        }
        val reqBody = payload.toString().toRequestBody("application/json".toMediaType())
        reqBuilder.post(reqBody)

        client
            .executeWithValidatedRedirects(
                reqBuilder.build(),
                TrustedHosts::isInnerTubeUrl
            ).use { resp ->
            if (resp.code == 400) invalidateVisitorDataIfCurrent(visitorData)
            if (!resp.isSuccessful) return null
            val body = resp.body.readStringCapped(MAX_INNERTUBE_BYTES) ?: return null
            return parseInnerTubeJson(body)
        }
    }

    private fun parseBrowseTracksFromRoot(
        firstJson: org.json.JSONObject,
        browseId: String,
        markFavorite: Boolean = false,
        maxPages: Int = 25,
        generation: Long? = accountGenerationOrNull()
    ): List<Track> {
        val trackList = mutableListOf<Track>()
        val seenIds = HashSet<String>()

        val contentsObj = firstJson.optJSONObject("contents")
        val contents = contentsObj
            ?.optJSONObject("singleColumnBrowseResultsRenderer")
            ?.optJSONArray("tabs")
            ?.optJSONObject(0)
            ?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents")
            ?: contentsObj
                ?.optJSONObject("twoColumnBrowseResultsRenderer")
                ?.optJSONObject("secondaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents")

        var shelf: org.json.JSONObject? = null
        if (contents != null) {
            for (i in 0 until minOf(contents.length(), 64)) {
                val obj = contents.optJSONObject(i) ?: continue
                shelf = obj.optJSONObject("musicShelfRenderer")
                    ?: obj.optJSONObject("musicPlaylistShelfRenderer")
                    ?: obj.optJSONObject("musicCarouselShelfRenderer")
                if (shelf != null) break
            }
        }

        val initialItems = shelf?.optJSONArray("contents")
        if (initialItems != null) {
            for (i in 0 until minOf(initialItems.length(), MAX_BROWSE_ITEMS_PER_PAGE)) {
                if (trackList.size >= MAX_BROWSE_TRACKS) break
                val itemObj = initialItems.optJSONObject(i) ?: continue
                val parsed = parseSingleTrackItem(itemObj)
                if (parsed != null && parsed.id.isNotBlank() && seenIds.add(parsed.id)) {
                    trackList.add(if (markFavorite) parsed.copy(isFavorite = true) else parsed)
                }
            }
        }

        var continuation = extractContinuationToken(shelf)
        var pageCount = 1
        while (continuation != null && pageCount < maxPages &&
            trackList.size < MAX_BROWSE_TRACKS
        ) {
            val nextJson = postYtmBrowse(browseId, continuation, allowAnonymous = true, generation = generation) ?: break
            val contShelf = nextJson.optJSONObject("continuationContents")
                ?.optJSONObject("musicPlaylistShelfContinuation")
                ?: nextJson.optJSONObject("continuationContents")
                    ?.optJSONObject("musicShelfContinuation")
            val contItems = contShelf?.optJSONArray("contents")
                ?: nextJson.optJSONArray("onResponseReceivedActions")
                    ?.optJSONObject(0)
                    ?.optJSONObject("appendContinuationItemsAction")
                    ?.optJSONArray("continuationItems")

            if (contItems != null) {
                for (i in 0 until minOf(contItems.length(), MAX_BROWSE_ITEMS_PER_PAGE)) {
                    if (trackList.size >= MAX_BROWSE_TRACKS) break
                    val itemObj = contItems.optJSONObject(i) ?: continue
                    val parsed = parseSingleTrackItem(itemObj)
                    if (parsed != null && parsed.id.isNotBlank() && seenIds.add(parsed.id)) {
                        trackList.add(if (markFavorite) parsed.copy(isFavorite = true) else parsed)
                    }
                }
            }

            var nextToken = extractContinuationToken(contShelf)
            if (nextToken == null && contItems != null) {
                for (i in contItems.length() - 1 downTo maxOf(0, contItems.length() - 8)) {
                    nextToken = contItems.optJSONObject(i)
                        ?.optJSONObject("continuationItemRenderer")
                        ?.optJSONObject("continuationEndpoint")
                        ?.optJSONObject("continuationCommand")
                        ?.optString("token")
                        ?.takeIf { it.isNotBlank() && it.length <= MAX_CONTINUATION_TOKEN_CHARS }
                    if (nextToken != null) break
                }
            }
            if (nextToken == continuation) break
            continuation = nextToken
            pageCount++
        }

        return trackList
    }

    private fun extractContinuationToken(shelf: org.json.JSONObject?): String? {
        if (shelf == null) return null
        val directToken = shelf.optJSONArray("continuations")
            ?.optJSONObject(0)
            ?.optJSONObject("nextContinuationData")
            ?.optString("continuation")
            ?.takeIf { it.isNotBlank() && it.length <= MAX_CONTINUATION_TOKEN_CHARS }
        if (directToken != null) return directToken

        val items = shelf.optJSONArray("contents") ?: return null
        /* Continuation item sits at the tail; scanning a crafted
           million-item shelf backwards for it is wasted work. */
        for (i in items.length() - 1 downTo maxOf(0, items.length() - 8)) {
            val cont = items.optJSONObject(i)
                ?.optJSONObject("continuationItemRenderer")
                ?.optJSONObject("continuationEndpoint")
                ?.optJSONObject("continuationCommand")
                ?.optString("token")
                ?.takeIf { it.isNotBlank() && it.length <= MAX_CONTINUATION_TOKEN_CHARS }
            if (cont != null) return cont
        }
        return null
    }

    /* True when [node] advertises more pages, whether or not the token
       shape is one extractContinuationToken can read. A caller that does
       not follow the continuation (playlist enumeration) or cannot
       extract a token from it must treat the result as incomplete,
       never as complete or verified-empty. [items] is the node's item
       array when the continuation may ride as a tail
       continuationItemRenderer instead of a continuations array. */
    private fun hasContinuationSignal(
        node: org.json.JSONObject?,
        items: org.json.JSONArray? = null
    ): Boolean {
        if (node == null && items == null) return false
        val continuations = node?.optJSONArray("continuations")
        if (continuations != null && continuations.length() > 0) return true
        if (node?.has("continuationContents") == true) return true
        val tail = items ?: node?.optJSONArray("contents")
            ?: node?.optJSONArray("items")
        if (tail != null) {
            for (i in tail.length() - 1 downTo maxOf(0, tail.length() - 8)) {
                if (tail.optJSONObject(i)?.has("continuationItemRenderer") == true) {
                    return true
                }
            }
        }
        return false
    }

    /* Returns null when the fetch or parse fails, so callers never mistake a
       failed request for a verified-empty list. An empty list means the
       server returned a recognizable shelf whose contents array is
       explicitly empty and which offers no continuation. A shelf with
       no contents array, a shelf whose items all fail to parse, or a
       continuation that cannot be read is ambiguous (layout change,
       error payload, unreadable token) and returns null instead.
       Callers that persist the result must skip null instead of
       overwriting local data with it. */
    private fun fetchBrowseTrackListPaginated(
        browseId: String,
        markFavorite: Boolean = false,
        maxPages: Int = 25,
        generation: Long? = accountGenerationOrNull(),
        maxTracks: Int = Int.MAX_VALUE,
        requestBudget: SyncRequestBudget? = null
    ): List<Track>? {
        val trackList = mutableListOf<Track>()
        val seenIds = HashSet<String>()

        /* Run-3 #17: every page of a sync fetch claims from the
           shared run budget; exhaustion is an incomplete fetch
           (null), never a partial list mistaken for server truth. */
        if (requestBudget != null && !requestBudget.tryAcquire()) return null
        val firstJson = postYtmBrowse(browseId, generation = generation) ?: return null
        val contentsObj = firstJson.optJSONObject("contents")
        val contents = contentsObj
            ?.optJSONObject("singleColumnBrowseResultsRenderer")
            ?.optJSONArray("tabs")
            ?.optJSONObject(0)
            ?.optJSONObject("tabRenderer")
            ?.optJSONObject("content")
            ?.optJSONObject("sectionListRenderer")
            ?.optJSONArray("contents")
            ?: contentsObj
                ?.optJSONObject("twoColumnBrowseResultsRenderer")
                ?.optJSONObject("secondaryContents")
                ?.optJSONObject("sectionListRenderer")
                ?.optJSONArray("contents")

        var shelf: org.json.JSONObject? = null
        if (contents != null) {
            for (i in 0 until minOf(contents.length(), 64)) {
                val obj = contents.optJSONObject(i) ?: continue
                shelf = obj.optJSONObject("musicShelfRenderer")
                    ?: obj.optJSONObject("musicPlaylistShelfRenderer")
                if (shelf != null) break
            }
        }
        /* No recognizable shelf means an error payload or a layout change,
           not proof that the list is empty. */
        if (shelf == null) return null

        /* A shelf without a contents array is ambiguous: it may be an
           empty list, an error/placeholder payload, or a layout change.
           Only an explicitly empty contents array (checked below)
           verifies emptiness, so a missing array is incomplete. */
        val initialItems = shelf?.optJSONArray("contents") ?: return null
        /* Over-cap page: report incomplete (null) instead of
           parsing unbounded items or returning a partial list
           that sync would mistake for server truth. */
        if (initialItems.length() > MAX_SYNC_ITEMS_PER_PAGE) return null
        var initialTrackLike = 0
        var initialParsed = 0
        for (i in 0 until initialItems.length()) {
            val itemObj = initialItems.optJSONObject(i)
            if (itemObj?.has("continuationItemRenderer") == true) continue
            initialTrackLike++
            if (itemObj == null) continue
            val parsed = parseSingleTrackItem(itemObj)
            if (parsed != null && parsed.id.isNotBlank()) {
                initialParsed++
                if (seenIds.add(parsed.id)) {
                    trackList.add(if (markFavorite) parsed.copy(isFavorite = true) else parsed)
                    if (trackList.size > maxTracks) return null
                }
            }
        }
        /* Items were present but none parsed: a layout change or an
           all-unavailable page, not a verified-empty list. Returning
           the empty/partial result would erase the local copy. */
        if (initialTrackLike > 0 && initialParsed == 0) return null

        var continuation = extractContinuationToken(shelf)
        /* A continuation is advertised but its token cannot be read:
           more tracks exist that this fetch cannot reach, so the
           result is incomplete rather than a complete first page. */
        if (continuation == null && hasContinuationSignal(shelf, initialItems)) {
            return null
        }
        /* Run-3 #17: a sync page that yields no new tracks but
           still offers a continuation is the rotating-token /
           duplicate-page pattern that burned the page cap without
           advancing any total. Stop as incomplete (null) instead
           of paging on; the caller keeps the existing local copy.
           Only under a sync budget -- the liked-tracks fetch keeps
           its previous behaviour. */
        if (requestBudget != null && trackList.isEmpty() &&
            continuation != null
        ) {
            return null
        }
        var pageCount = 1
        while (continuation != null && pageCount < maxPages) {
            /* A failed continuation page means the list is incomplete;
               returning the partial tracks would truncate the local copy. */
            if (requestBudget != null && !requestBudget.tryAcquire()) return null
            val sizeBeforePage = trackList.size
            val nextJson = postYtmBrowse(browseId, continuation, generation = generation) ?: return null
            val contShelf = nextJson.optJSONObject("continuationContents")
                ?.optJSONObject("musicPlaylistShelfContinuation")
                ?: nextJson.optJSONObject("continuationContents")
                    ?.optJSONObject("musicShelfContinuation")
            val contItems = contShelf?.optJSONArray("contents")
                ?: nextJson.optJSONArray("onResponseReceivedActions")
                    ?.optJSONObject(0)
                    ?.optJSONObject("appendContinuationItemsAction")
                    ?.optJSONArray("continuationItems")
                ?: return null

            if (contItems.length() > MAX_SYNC_ITEMS_PER_PAGE) return null
            var pageTrackLike = 0
            var pageParsed = 0
            for (i in 0 until contItems.length()) {
                val itemObj = contItems.optJSONObject(i)
                if (itemObj?.has("continuationItemRenderer") == true) continue
                pageTrackLike++
                if (itemObj == null) continue
                val parsed = parseSingleTrackItem(itemObj)
                if (parsed != null && parsed.id.isNotBlank()) {
                    pageParsed++
                    if (seenIds.add(parsed.id)) {
                        trackList.add(if (markFavorite) parsed.copy(isFavorite = true) else parsed)
                        if (trackList.size > maxTracks) return null
                    }
                }
            }
            /* Same rule as the first page, including a final page:
               items present but none parsed is incomplete, not a
               complete (possibly empty) tail of the list. A page of
               pure duplicates still parses, so it is unaffected. */
            if (pageTrackLike > 0 && pageParsed == 0) return null

            var nextToken = extractContinuationToken(contShelf)
            if (nextToken == null) {
                for (i in contItems.length() - 1 downTo maxOf(0, contItems.length() - 8)) {
                    nextToken = contItems.optJSONObject(i)
                        ?.optJSONObject("continuationItemRenderer")
                        ?.optJSONObject("continuationEndpoint")
                        ?.optJSONObject("continuationCommand")
                        ?.optString("token")
                        ?.takeIf { it.isNotBlank() && it.length <= MAX_CONTINUATION_TOKEN_CHARS }
                    if (nextToken != null) break
                }
            }
            /* More pages are advertised but no token could be read:
               incomplete, not a complete final page. */
            if (nextToken == null && hasContinuationSignal(contShelf, contItems)) {
                return null
            }
            if (trackList.size > maxTracks) return null
            /* Run-3 #17: see the initial-page check above -- a
               continuation page with no new tracks and more pages
               outstanding stops the playlist as incomplete rather
               than spending further sync requests on it. A final
               page (no next token) still completes normally. */
            if (requestBudget != null &&
                trackList.size == sizeBeforePage && nextToken != null
            ) {
                return null
            }
            if (nextToken == continuation) break
            continuation = nextToken
            pageCount++
        }

        /* Page cap reached with a continuation outstanding: the list is
           incomplete. Returning the partial tracks would silently truncate
           the local copy on sync, so report failure instead and let the
           caller keep its existing copy. */
        if (continuation != null) return null
        if (trackList.size > maxTracks) return null
        /* Verified-empty only from an explicitly empty first shelf
           that offered no continuation. An empty result after paging
           (a continuation promised more, then delivered nothing) is
           ambiguous and must not erase the local copy. */
        if (trackList.isEmpty() &&
            !(initialItems.length() == 0 && pageCount == 1)
        ) {
            return null
        }
        return trackList
    }

    /* Null means the fetch failed or was incomplete (caller must keep local
       favorites untouched); an empty list means the account's liked list is
       verified empty. The distinction matters on account switch: a new
       account with no liked songs must replace inherited favorites, while a
       failed fetch must not wipe them. */
    suspend fun getLikedTracks(): List<Track>? = withContext(Dispatchers.IO) {
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        val cookie = auth.getCookie()
        if (cookie.isNullOrBlank()) return@withContext null
        val generation = accountGenerationOrNull()

        try {
            val tracks = fetchBrowseTrackListPaginated(
                "FEmusic_liked_videos",
                markFavorite = true,
                maxPages = 50,
                generation = generation,
                maxTracks = MAX_LIKED_TRACKS
            )
            if (tracks != null) {
                return@withContext if (isGenerationCurrent(generation)) tracks else null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MusicRepository", "Liked songs InnerTube fetch error: ${e.message}", e)
        }

        if (!isGenerationCurrent(generation)) return@withContext null
        try {
            ensureExtractorReady()
            val playlistExtractor = service.getPlaylistExtractor("https://www.youtube.com/playlist?list=LL")
            playlistExtractor.fetchPage()
            val allTracks = mutableListOf<Track>()
            val seenIds = HashSet<String>()
            var page = playlistExtractor.initialPage
            var fallbackPages = 0
            while (true) {
                for (item in page.items.asSequence().filterIsInstance<StreamInfoItem>()) {
                    val vidId = item.url.substringAfter("v=").substringBefore("&")
                    if (vidId.isNotBlank() && vidId.length <= MAX_TRACK_ID_CHARS &&
                        seenIds.add(vidId)
                    ) {
                        val rawThumb = item.thumbnails.maxByOrNull { it.width * it.height }?.url
                            ?: item.thumbnails.lastOrNull()?.url
                            ?: item.thumbnails.firstOrNull()?.url
                            ?: ""
                        sanitizeTrack(
                            Track(
                                id = vidId,
                                url = item.url,
                                title = cleanTrackTitle(item.name ?: "Unknown Title"),
                                artist = item.uploaderName?.replace(" - Topic", "") ?: "Unknown Artist",
                                thumbnailUrl = upgradeThumbnailUrl(rawThumb),
                                durationSeconds = item.duration,
                                isFavorite = true
                            )
                        )?.let { allTracks.add(it) }
                        if (allTracks.size > MAX_LIKED_TRACKS) return@withContext null
                    }
                }
                if (allTracks.size > MAX_LIKED_TRACKS) return@withContext null
                if (!page.hasNextPage() || fallbackPages >= 20) break
                page = playlistExtractor.getPage(page.nextPage)
                fallbackPages++
            }
            /* A capped fallback page with more pages outstanding is a partial
               list; treating it as server truth would drop favorites. */
            if (page.hasNextPage()) return@withContext null
            if (allTracks.isEmpty()) {
                null
            } else if (isGenerationCurrent(generation)) {
                allTracks
            } else {
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to fetch liked tracks via NewPipe: ${e.message}")
            null
        }
    }

    suspend fun getUserPlaylists(): UserPlaylistsSync = withContext(Dispatchers.IO) {
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        if (auth.getCookie().isNullOrBlank()) {
            return@withContext UserPlaylistsSync(emptyList(), complete = false)
        }
        val generation = accountGenerationOrNull()
        val accountFingerprint = runCatching { auth.currentAccountFingerprint() }
            .getOrNull()
        /* Run-3 #17: one shared request budget for the whole run,
           enumeration included. */
        val requestBudget = SyncRequestBudget(MAX_SYNC_REQUESTS_TOTAL)

        try {
            if (!requestBudget.tryAcquire()) {
                return@withContext UserPlaylistsSync(emptyList(), complete = false)
            }
            val json = postYtmBrowse("FEmusic_liked_playlists", generation = generation)
                ?: return@withContext UserPlaylistsSync(emptyList(), complete = false)
            val sectionList = json.optJSONObject("contents")
                ?.optJSONObject("singleColumnBrowseResultsRenderer")
                ?.optJSONArray("tabs")
                ?.optJSONObject(0)
                ?.optJSONObject("tabRenderer")
                ?.optJSONObject("content")
                ?.optJSONObject("sectionListRenderer")
            val sections = sectionList?.optJSONArray("contents")
                ?: return@withContext UserPlaylistsSync(emptyList(), complete = false)

            val candidates = mutableListOf<Pair<String, String>>()
            val seenBrowseIds = HashSet<String>()
            /* Stop collecting one past the sync cap: enough to mark
               the run partial below, without retaining or scanning
               an unbounded candidate list first. */
            var examinedCandidates = 0
            /* Fail-closed enumeration: this fetch never follows a
               playlist-enumeration continuation, so any continuation
               signal (readable or not) means more playlists may exist
               beyond this response. The same holds for a playlist
               section whose item array is missing and for a playlist
               item whose browseId cannot be read. Any of those makes
               the run incomplete: candidates found still upsert, but
               deletions are never reconciled from a doubtful list. */
            var enumerationAmbiguous =
                hasContinuationSignal(json) ||
                    hasContinuationSignal(sectionList, sections)

            candidateLoop@ for (s in 0 until minOf(sections.length(), 64)) {
                val sec = sections.optJSONObject(s) ?: continue
                if (hasContinuationSignal(sec)) enumerationAmbiguous = true
                val grid = sec.optJSONObject("gridRenderer")
                val gridItems = grid?.optJSONArray("items")
                if (grid != null && gridItems == null) enumerationAmbiguous = true
                if (hasContinuationSignal(grid, gridItems)) {
                    enumerationAmbiguous = true
                }
                if (gridItems != null) {
                    for (i in 0 until gridItems.length()) {
                        if (candidates.size > MAX_SYNCED_PLAYLISTS ||
                            ++examinedCandidates > MAX_SYNC_ITEMS_PER_PAGE
                        ) break@candidateLoop
                        val twoRow = gridItems.optJSONObject(i)?.optJSONObject("musicTwoRowItemRenderer") ?: continue
                        val rawBrowseId = twoRow.optJSONObject("navigationEndpoint")
                            ?.optJSONObject("browseEndpoint")
                            ?.optString("browseId")
                        if (rawBrowseId.isNullOrBlank()) {
                            enumerationAmbiguous = true
                            continue
                        }
                        val browseId = rawBrowseId.takeIf {
                            (it.startsWith("VL") || it.startsWith("PL")) &&
                                isValidRemoteId(it)
                        }
                        if (browseId == null) {
                            /* A playlist-shaped id that fails validation
                               is unreadable, not proof of absence. A
                               recognizably non-playlist id (album,
                               artist, ...) is simply not a candidate. */
                            if (rawBrowseId.startsWith("VL") ||
                                rawBrowseId.startsWith("PL")
                            ) {
                                enumerationAmbiguous = true
                            }
                            continue
                        }
                        if (browseId == "VLLM" || browseId == "LM") continue
                        val title = extractRunsText(twoRow.optJSONObject("title"))
                            .take(MAX_TRACK_TITLE_CHARS).ifBlank { "Playlist" }
                        if (seenBrowseIds.add(browseId)) {
                            candidates.add(browseId to title)
                        }
                    }
                }
                val shelf = sec.optJSONObject("musicShelfRenderer")
                val shelfItems = shelf?.optJSONArray("contents")
                if (shelf != null && shelfItems == null) {
                    enumerationAmbiguous = true
                }
                if (hasContinuationSignal(shelf, shelfItems)) {
                    enumerationAmbiguous = true
                }
                if (shelfItems != null) {
                    for (i in 0 until shelfItems.length()) {
                        if (candidates.size > MAX_SYNCED_PLAYLISTS ||
                            ++examinedCandidates > MAX_SYNC_ITEMS_PER_PAGE
                        ) break@candidateLoop
                        val row = shelfItems.optJSONObject(i)?.optJSONObject("musicResponsiveListItemRenderer") ?: continue
                        val rawBrowseId = row.optJSONObject("navigationEndpoint")
                            ?.optJSONObject("browseEndpoint")
                            ?.optString("browseId")
                        if (rawBrowseId.isNullOrBlank()) {
                            enumerationAmbiguous = true
                            continue
                        }
                        val browseId = rawBrowseId.takeIf {
                            (it.startsWith("VL") || it.startsWith("PL")) &&
                                isValidRemoteId(it)
                        }
                        if (browseId == null) {
                            if (rawBrowseId.startsWith("VL") ||
                                rawBrowseId.startsWith("PL")
                            ) {
                                enumerationAmbiguous = true
                            }
                            continue
                        }
                        if (browseId == "VLLM" || browseId == "LM") continue
                        val title = extractRunsText(
                            row.optJSONArray("flexColumns")
                                ?.optJSONObject(0)
                                ?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")
                                ?.optJSONObject("text")
                        ).take(MAX_TRACK_TITLE_CHARS).ifBlank { "Playlist" }
                        if (seenBrowseIds.add(browseId)) {
                            candidates.add(browseId to title)
                        }
                    }
                }
            }

            /* Bound the fan-out: at most MAX_SYNCED_PLAYLISTS playlists and
               MAX_SYNCED_TRACKS_TOTAL tracks per run, however many entries
               the browse response contains. Hitting a cap makes the result
               partial, so deletions are not reconciled from it. */
            val cappedCandidates = candidates.take(MAX_SYNCED_PLAYLISTS)
            /* An empty candidate list only counts as verified-empty when the
               response still has a recognizable playlist section with an
               explicit (possibly empty) item array; a section shell with
               no items/contents array is ambiguous (see above) and a
               layout change must not be mistaken for "all playlists
               deleted". */
            val hasRecognizableSection = (0 until minOf(sections.length(), 64)).any { idx ->
                val sec = sections.optJSONObject(idx)
                sec != null && (
                    sec.optJSONObject("gridRenderer")?.optJSONArray("items") != null ||
                        sec.optJSONObject("musicShelfRenderer")
                            ?.optJSONArray("contents") != null
                    )
            }
            var complete = !enumerationAmbiguous &&
                candidates.size <= MAX_SYNCED_PLAYLISTS &&
                sections.length() <= 64 &&
                examinedCandidates <= MAX_SYNC_ITEMS_PER_PAGE &&
                (candidates.isNotEmpty() || hasRecognizableSection)
            val playlistResults = mutableListOf<Triple<String, String, List<Track>>>()
            var totalTracks = 0
            /* Parallel fetch, bounded to 4 concurrent playlist requests per batch.*/
            for (chunk in cappedCandidates.chunked(4)) {
                if (!isGenerationCurrent(generation)) {
                    return@withContext UserPlaylistsSync(emptyList(), complete = false)
                }
                if (totalTracks >= MAX_SYNCED_TRACKS_TOTAL) {
                    complete = false
                    break
                }
                /* Run-3 #17: budget spent -- remaining playlists are
                   not fetched, the run is incomplete (no deletion
                   reconciliation), and their local copies stay. */
                if (requestBudget.exhausted) {
                    complete = false
                    break
                }
                val deferred = chunk.map { (browseId, title) ->
                    async {
                        val normalizedId = if (browseId.startsWith("VL")) browseId else "VL$browseId"
                        /* A failed fetch is omitted from the result entirely
                           so the caller keeps the existing local copy instead
                           of overwriting it with an empty playlist. Playlists
                           that fetched fine (including verified-empty ones)
                           still sync. */
                        try {
                            fetchBrowseTrackListPaginated(
                                normalizedId,
                                markFavorite = false,
                                maxPages = 50,
                                generation = generation,
                                maxTracks = MAX_SYNCED_TRACKS_PER_PLAYLIST,
                                requestBudget = requestBudget
                            )?.let { tracks -> Triple(browseId, title, tracks) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("MusicRepository", "Failed to fetch playlist $browseId: ${e.message}", e)
                            null
                        }
                    }
                }
                val fetched = deferred.awaitAll()
                if (fetched.any { it == null }) complete = false
                for (result in fetched.filterNotNull()) {
                    if (totalTracks + result.third.size > MAX_SYNCED_TRACKS_TOTAL) {
                        complete = false
                        continue
                    }
                    totalTracks += result.third.size
                    playlistResults.add(result)
                }
            }
            if (!isGenerationCurrent(generation)) {
                return@withContext UserPlaylistsSync(emptyList(), complete = false)
            }
            UserPlaylistsSync(
                playlistResults,
                complete,
                accountFingerprint = accountFingerprint,
                accountGeneration = generation
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to fetch user playlists: ${e.message}", e)
            UserPlaylistsSync(emptyList(), complete = false)
        }
    }

    suspend fun searchByCategoryFilter(query: String, filterType: String): List<Track> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        when (filterType) {
            "Songs" -> searchYouTubeMusicByParams(query, YTM_PARAMS_SONGS)
            "Videos" -> searchYouTubeMusicByParams(query, YTM_PARAMS_VIDEOS)
            "Albums" -> searchYouTubeMusicByParams(query, YTM_PARAMS_ALBUMS)
            "Artists" -> {
                val artists = searchYouTubeMusicByParams(query, YTM_PARAMS_ARTISTS)
                if (artists.isNotEmpty()) {
                    artists
                } else {
                    /* Small artists often have no YTM artist profile,
                       so the filtered search is legitimately empty
                       while their songs plainly exist (user feedback:
                       the playing artist searched under Artists showed
                       "not found"). Fall back honestly: artist entries
                       from the general search, then entries synthesized
                       from matching songs that carry an artist channel
                       id. No match anywhere stays empty. */
                    val general = searchYouTubeMusicByParams(query, null)
                        .filter { it.isArtistProfile }
                    if (general.isNotEmpty()) {
                        general
                    } else {
                        val q = query.trim().lowercase(java.util.Locale.ROOT)
                        searchYouTubeMusicByParams(query, YTM_PARAMS_SONGS)
                            .filter { track ->
                                !track.artistBrowseId.isNullOrBlank() &&
                                    track.artist.lowercase(java.util.Locale.ROOT)
                                        .contains(q)
                            }
                            .distinctBy { it.artistBrowseId }
                            .map { track ->
                                track.copy(
                                    id = track.artistBrowseId!!,
                                    url = "https://music.youtube.com/channel/" +
                                        track.artistBrowseId,
                                    title = track.artist,
                                    durationSeconds = 0L,
                                    browseId = track.artistBrowseId,
                                    playlistId = null
                                )
                            }
                    }
                }
            }
            "Playlists" -> searchYouTubeMusicByParams(query, YTM_PARAMS_PLAYLISTS)
            else -> searchTracks(query)
        }
    }

    private val CREATE_COMMENT_PARAMS_REGEX =
        Regex("\"createCommentParams\"\\s*:\\s*\"([^\"]{1,$MAX_CONTINUATION_TOKEN_CHARS})\"")

    private fun extractCreateCommentParamsDeep(jsonStr: String): String? {
        if (jsonStr.isBlank()) return null
        val m = CREATE_COMMENT_PARAMS_REGEX.find(jsonStr)?.groupValues?.getOrNull(1)
        return m?.takeIf { it.isNotBlank() }
    }

    /* Single bounded tree walk for comment continuation tokens
       (run-2 #18). The old version re-serialized every
       comment-identified subtree with toString() and regex-scanned
       it, including nested ones, and collected tokens unbounded
       although the caller tries at most 3. This walk collects
       "token"/"continuation" string values only inside a
       comment-identified subtree, in document order, and stops at
       the token cap, a node budget, or a depth bound. Depth 64
       (not the old 16) because the old regex scan of an ancestor
       subtree could see tokens nested deeper than the walk cap. */
    private fun extractCommentTokensRecursive(node: Any?, outTokens: MutableList<String>) {
        val seen = HashSet(outTokens)
        var visited = 0

        fun walk(current: Any?, inCommentSection: Boolean, depth: Int) {
            if (outTokens.size >= MAX_COMMENT_TOKENS || depth > 64) return
            if (++visited > MAX_COMMENT_TOKEN_NODES) return
            when (current) {
                is org.json.JSONObject -> {
                    fun isCommentId(value: String): Boolean =
                        value.length <= MAX_COMMENT_ID_CHARS &&
                            value.contains("comment", ignoreCase = true)
                    val inSection = inCommentSection ||
                        isCommentId(current.optString("panelIdentifier", "")) ||
                        isCommentId(current.optString("sectionIdentifier", "")) ||
                        isCommentId(current.optString("targetId", ""))
                    val keys = current.keys()
                    while (keys.hasNext()) {
                        if (outTokens.size >= MAX_COMMENT_TOKENS ||
                            visited > MAX_COMMENT_TOKEN_NODES
                        ) return
                        val key = keys.next()
                        val value = current.opt(key)
                        if (inSection && (key == "token" || key == "continuation") &&
                            value is String
                        ) {
                            if (value.length in 16..MAX_CONTINUATION_TOKEN_CHARS &&
                                seen.add(value)
                            ) {
                                outTokens.add(value)
                            }
                        } else {
                            walk(value, inSection, depth + 1)
                        }
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until current.length()) {
                        if (outTokens.size >= MAX_COMMENT_TOKENS ||
                            visited > MAX_COMMENT_TOKEN_NODES
                        ) return
                        walk(current.opt(i), inCommentSection, depth + 1)
                    }
                }
            }
        }
        walk(node, inCommentSection = false, depth = 0)
    }

    /* Bounded key search, replacing subtree toString().contains()
       checks that re-serialized unbounded JSON (#18). */
    private fun jsonContainsKey(root: org.json.JSONObject, key: String): Boolean {
        val stack = java.util.ArrayDeque<Pair<Any, Int>>()
        stack.addLast(root to 0)
        var visited = 0
        while (stack.isNotEmpty()) {
            if (++visited > 512) return false
            val (node, depth) = stack.removeLast()
            if (depth > 8) continue
            when (node) {
                is org.json.JSONObject -> {
                    if (node.has(key)) return true
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        /* Bound the stack itself, not just visits: one
                           flat object must not push every key at once. */
                        if (stack.size >= 512) return false
                        node.opt(keys.next())?.let { stack.addLast(it to depth + 1) }
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until minOf(node.length(), 64)) {
                        node.opt(i)?.let { stack.addLast(it to depth + 1) }
                    }
                }
            }
        }
        return false
    }

    /* Caps every published comment field (#20); over-long avatar
       URLs are dropped rather than truncated into broken URLs. */
    private fun boundedYtmComment(
        id: String,
        authorName: String,
        authorAvatarUrl: String,
        publishedTimeText: String,
        text: String,
        likeCountText: String,
        isHearted: Boolean
    ): YtmComment? {
        if (id.isBlank() || id.length > MAX_COMMENT_ID_CHARS || text.isBlank()) return null
        return YtmComment(
            id = id,
            authorName = authorName.take(MAX_COMMENT_AUTHOR_CHARS)
                .ifBlank { "User" },
            authorAvatarUrl = authorAvatarUrl
                .takeIf { it.length <= MAX_THUMBNAIL_URL_CHARS }.orEmpty(),
            publishedTimeText = publishedTimeText.take(MAX_COMMENT_META_CHARS),
            text = text.take(MAX_COMMENT_TEXT_CHARS),
            likeCountText = likeCountText.take(MAX_COMMENT_META_CHARS),
            isHearted = isHearted
        )
    }

    private fun parseCommentsFromResponseJson(
        commentsJson: org.json.JSONObject,
        rawJsonStr: String,
        commentsList: MutableList<YtmComment>,
        seenIds: MutableSet<String>
    ): Pair<String, String?> {
        var commentCountText = ""
        var createCommentParams = extractCreateCommentParamsDeep(rawJsonStr)

        val entityMap = HashMap<String, org.json.JSONObject>()
        val mutations = commentsJson.optJSONObject("frameworkUpdates")
            ?.optJSONObject("entityBatchUpdate")
            ?.optJSONArray("mutations")
        if (mutations != null) {
            for (m in 0 until minOf(mutations.length(), 512)) {
                if (entityMap.size >= MAX_COMMENTS) break
                val payloadObj = mutations.optJSONObject(m)
                    ?.optJSONObject("payload")
                    ?.optJSONObject("commentEntityPayload") ?: continue
                val cid = payloadObj.optJSONObject("properties")?.optString("commentId", "").orEmpty()
                if (cid.isNotBlank() && cid.length <= MAX_COMMENT_ID_CHARS) {
                    entityMap[cid] = payloadObj
                }
            }
        }

        fun inspectItemsArray(items: org.json.JSONArray?) {
            if (items == null) return
            for (h in 0 until minOf(items.length(), 256)) {
                if (commentsList.size >= MAX_COMMENTS) return
                val item = items.optJSONObject(h) ?: continue
                val headerR = item.optJSONObject("commentsHeaderRenderer")
                if (headerR != null) {
                    val cText = extractRunsText(headerR.optJSONObject("countText"))
                        .ifBlank { extractRunsText(headerR.optJSONObject("commentsCount")) }
                    if (cText.isNotBlank()) {
                        commentCountText = cText.take(MAX_COMMENT_META_CHARS)
                    }
                    /* createCommentParams was already regex-extracted
                       from the raw body above; re-serializing the
                       header subtree to search it again is exactly
                       the unbounded work #18 removes. */
                }

                val thread = item.optJSONObject("commentThreadRenderer") ?: continue
                val legacyComment = thread.optJSONObject("comment")?.optJSONObject("commentRenderer")
                if (legacyComment != null) {
                    val cid = legacyComment.optString("commentId", "c_$h")
                    val author = extractRunsText(legacyComment.optJSONObject("authorText")).ifBlank { "User" }
                    val textContent = extractRunsText(legacyComment.optJSONObject("contentText"))
                    val pubTime = extractRunsText(legacyComment.optJSONObject("publishedTimeText"))
                    val likes = extractRunsText(legacyComment.optJSONObject("voteCount"))
                    val thumbs = legacyComment.optJSONObject("authorThumbnail")?.optJSONArray("thumbnails")
                    val avatar = if (thumbs != null && thumbs.length() > 0) {
                        thumbs.optJSONObject(thumbs.length() - 1)?.optString("url", "").orEmpty()
                    } else ""
                    if (textContent.isNotBlank() && cid.length <= MAX_COMMENT_ID_CHARS &&
                        seenIds.add(cid)
                    ) {
                        boundedYtmComment(
                            id = cid,
                            authorName = author,
                            authorAvatarUrl = avatar,
                            publishedTimeText = pubTime,
                            text = textContent,
                            likeCountText = likes,
                            isHearted = legacyComment.optJSONObject("actionButtons")
                                ?.let { jsonContainsKey(it, "creatorHeart") } ?: false
                        )?.let { commentsList.add(it) }
                    }
                } else {
                    val outerVm = thread.optJSONObject("commentViewModel")
                    val vm = outerVm?.optJSONObject("commentViewModel") ?: outerVm
                    val cid = vm?.optString("commentId", "").orEmpty()
                    val entity = entityMap[cid]
                    if (entity != null) {
                        val props = entity.optJSONObject("properties")
                        val authorObj = entity.optJSONObject("author")
                        val toolbar = entity.optJSONObject("toolbar")
                        val textContent = props?.optJSONObject("content")?.optString("content", "").orEmpty()
                        val pubTime = props?.optString("publishedTime", "").orEmpty()
                        val authorName = authorObj?.optString("displayName", "User").orEmpty()
                        val avatar = authorObj?.optString("avatarThumbnailUrl", "").orEmpty()
                        val likes = toolbar?.optString("likeCountNotliked", "")
                            ?.ifBlank { toolbar.optString("likeCountLiked", "") }.orEmpty()
                        val hearted = !toolbar?.optString("heartActiveTooltip", "").isNullOrBlank()
                        if (textContent.isNotBlank() && cid.length <= MAX_COMMENT_ID_CHARS &&
                            seenIds.add(cid)
                        ) {
                            boundedYtmComment(
                                id = cid,
                                authorName = authorName,
                                authorAvatarUrl = avatar,
                                publishedTimeText = pubTime,
                                text = textContent,
                                likeCountText = likes,
                                isHearted = hearted
                            )?.let { commentsList.add(it) }
                        }
                    }
                }
            }
        }

        val actions = commentsJson.optJSONArray("onResponseReceivedEndpoints")
            ?: commentsJson.optJSONArray("onResponseReceivedActions")
        if (actions != null) {
            for (a in 0 until minOf(actions.length(), 16)) {
                if (commentsList.size >= MAX_COMMENTS) break
                val act = actions.optJSONObject(a) ?: continue
                inspectItemsArray(act.optJSONObject("reloadContinuationItemsCommand")?.optJSONArray("continuationItems"))
                inspectItemsArray(act.optJSONObject("appendContinuationItemsAction")?.optJSONArray("continuationItems"))
            }
        }

        val contItems = commentsJson.optJSONObject("continuationContents")
            ?.optJSONObject("itemSectionContinuation")
            ?.optJSONArray("contents")
        inspectItemsArray(contItems)

        if (commentsList.isEmpty() && entityMap.isNotEmpty()) {
            for ((cid, entity) in entityMap) {
                if (commentsList.size >= MAX_COMMENTS) break
                val props = entity.optJSONObject("properties")
                val authorObj = entity.optJSONObject("author")
                val toolbar = entity.optJSONObject("toolbar")
                val textContent = props?.optJSONObject("content")?.optString("content", "").orEmpty()
                val pubTime = props?.optString("publishedTime", "").orEmpty()
                val authorName = authorObj?.optString("displayName", "User").orEmpty()
                val avatar = authorObj?.optString("avatarThumbnailUrl", "").orEmpty()
                val likes = toolbar?.optString("likeCountNotliked", "")
                    ?.ifBlank { toolbar.optString("likeCountLiked", "") }.orEmpty()
                val hearted = !toolbar?.optString("heartActiveTooltip", "").isNullOrBlank()
                if (textContent.isNotBlank() && cid.length <= MAX_COMMENT_ID_CHARS &&
                    seenIds.add(cid)
                ) {
                    boundedYtmComment(
                        id = cid,
                        authorName = authorName,
                        authorAvatarUrl = avatar,
                        publishedTimeText = pubTime,
                        text = textContent,
                        likeCountText = likes,
                        isHearted = hearted
                    )?.let { commentsList.add(it) }
                }
            }
        }

        return Pair(commentCountText, createCommentParams)
    }

    suspend fun getTrackComments(videoId: String): CommentsResult = withContext(Dispatchers.IO) {
        if (!isValidRemoteId(videoId)) return@withContext CommentsResult()
        val generation = accountGenerationOrNull()
        val commentsList = mutableListOf<YtmComment>()
        val seenIds = HashSet<String>()
        var commentCountText = ""
        var createCommentParams: String? = null

        try {
            val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
            val origin = "https://www.youtube.com"
            val (hlCode, glCode) = resolveHlGl()
            val clientVersion = "2.20250214.01.00"
            val visitorData = ensureVisitorData()

            fun postWebNext(continuation: String? = null): Pair<org.json.JSONObject, String>? {
                val payload = org.json.JSONObject().apply {
                    put("context", org.json.JSONObject().apply {
                        put("client", org.json.JSONObject().apply {
                            put("clientName", "WEB")
                            put("clientVersion", clientVersion)
                            put("hl", hlCode)
                            put("gl", glCode)
                            if (!visitorData.isNullOrBlank()) {
                                put("visitorData", visitorData)
                            }
                        })
                    })
                    if (continuation != null) {
                        put("continuation", continuation)
                    } else {
                        put("videoId", videoId)
                    }
                }
                val reqBuilder = okhttp3.Request.Builder()
                    .url("$origin/youtubei/v1/next")
                    .header("Content-Type", "application/json")
                    .header("User-Agent", YTM_USER_AGENT)
                    .header("Origin", origin)
                    .header("Referer", "$origin/watch?v=$videoId")
                    .header("X-Origin", origin)
                    .header("X-YouTube-Client-Name", "1")
                    .header("X-YouTube-Client-Version", clientVersion)
                if (!visitorData.isNullOrBlank()) {
                    reqBuilder.header("X-Goog-Visitor-Id", visitorData)
                }

                if (!auth.applyAuthToRequest(reqBuilder, payload, origin, generation, "$origin/youtubei/v1/next")) {
                    return null
                }
                reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))
                HttpClientProvider.apiClient
                    .executeWithValidatedRedirects(
                        reqBuilder.build(),
                        TrustedHosts::isInnerTubeUrl
                    ).use { resp ->
                    if (resp.code == 400) invalidateVisitorDataIfCurrent(visitorData)
                    if (!resp.isSuccessful) return null
                    val body = resp.body.readStringCapped(MAX_INNERTUBE_BYTES) ?: return null
                    val parsed = parseInnerTubeJson(body) ?: return null
                    return Pair(parsed, body)
                }
            }

            val initialPair = postWebNext(null)
            if (initialPair != null) {
                val (initialJson, initialRaw) = initialPair
                createCommentParams = extractCreateCommentParamsDeep(initialRaw)

                val panels = initialJson.optJSONArray("engagementPanels")
                if (panels != null) {
                    for (p in 0 until minOf(panels.length(), 32)) {
                        val panel = panels.optJSONObject(p)?.optJSONObject("engagementPanelSectionListRenderer") ?: continue
                        val id = panel.optString("panelIdentifier", "")
                        if (id.length <= MAX_COMMENT_ID_CHARS &&
                            id.contains("comment", ignoreCase = true)
                        ) {
                            val headerRenderer = panel.optJSONObject("header")
                                ?.optJSONObject("engagementPanelTitleHeaderRenderer")
                            val titleTxt = extractRunsText(headerRenderer?.optJSONObject("title"))
                            val countTxt = extractRunsText(headerRenderer?.optJSONObject("contextualInfo"))
                            if (countTxt.isNotBlank()) {
                                commentCountText = countTxt.take(MAX_COMMENT_META_CHARS)
                            } else if (titleTxt.isNotBlank()) {
                                commentCountText = titleTxt.take(MAX_COMMENT_META_CHARS)
                            }
                        }
                    }
                }

                val candidateTokens = mutableListOf<String>()
                extractCommentTokensRecursive(initialJson, candidateTokens)

                for (token in candidateTokens.take(3)) {
                    val stepPair = postWebNext(token) ?: continue
                    val (stepJson, stepRaw) = stepPair
                    val (cCount, cParams) = parseCommentsFromResponseJson(stepJson, stepRaw, commentsList, seenIds)
                    if (cCount.isNotBlank() && commentCountText.isBlank()) {
                        commentCountText = cCount
                    }
                    if (!cParams.isNullOrBlank() && createCommentParams.isNullOrBlank()) {
                        createCommentParams = cParams
                    }
                    if (commentsList.isNotEmpty() && !createCommentParams.isNullOrBlank()) {
                        break
                    }
                    if (commentsList.isEmpty()) {
                        val nestedTokens = mutableListOf<String>()
                        val reloadItems = stepJson.optJSONArray("onResponseReceivedEndpoints")
                            ?.optJSONObject(0)
                            ?.optJSONObject("reloadContinuationItemsCommand")
                            ?.optJSONArray("continuationItems")
                        if (reloadItems != null) {
                            for (r in 0 until minOf(reloadItems.length(), 64)) {
                                if (nestedTokens.size >= 2) break
                                val subTok = reloadItems.optJSONObject(r)
                                    ?.optJSONObject("continuationItemRenderer")
                                    ?.optJSONObject("continuationEndpoint")
                                    ?.optJSONObject("continuationCommand")
                                    ?.optString("token", "")
                                    .orEmpty()
                                if (subTok.isNotBlank() &&
                                    subTok.length <= MAX_CONTINUATION_TOKEN_CHARS
                                ) nestedTokens.add(subTok)
                            }
                        }
                        for (subTok in nestedTokens.take(2)) {
                            val subPair = postWebNext(subTok) ?: continue
                            val (subJson, subRaw) = subPair
                            val (subCount, subParams) = parseCommentsFromResponseJson(subJson, subRaw, commentsList, seenIds)
                            if (subCount.isNotBlank() && commentCountText.isBlank()) commentCountText = subCount
                            if (!subParams.isNullOrBlank() && createCommentParams.isNullOrBlank()) createCommentParams = subParams
                            if (commentsList.isNotEmpty()) break
                        }
                    }
                    if (commentsList.isNotEmpty()) break
                }
            }
        } catch (e: Exception) {
            Log.d("MusicRepository", "InnerTube comments fetch fallback: ${e.message}")
        }

        if (commentsList.isEmpty()) {
            try {
                ensureExtractorReady()
                val commentsInfo = org.schabi.newpipe.extractor.comments.CommentsInfo.getInfo(
                    service,
                    "https://www.youtube.com/watch?v=$videoId"
                )
                if (commentCountText.isBlank() && commentsInfo.commentsCount > 0) {
                    commentCountText = "${commentsInfo.commentsCount}"
                }
                var examinedComments = 0
                for (item in commentsInfo.relatedItems) {
                    if (commentsList.size >= MAX_COMMENTS || ++examinedComments > 512) break
                    val text = item.commentText?.content?.trim().orEmpty()
                    if (text.isBlank()) continue
                    val avatar = item.uploaderAvatars.lastOrNull()?.url.orEmpty()
                    val likes = if (item.likeCount > 0) item.likeCount.toString() else item.textualLikeCount.orEmpty()
                    val cid = (item.commentId ?: "${item.uploaderName}_${commentsList.size}")
                        .take(MAX_COMMENT_ID_CHARS)
                    if (seenIds.add(cid)) {
                        boundedYtmComment(
                            id = cid,
                            authorName = item.uploaderName ?: "YouTube User",
                            authorAvatarUrl = avatar,
                            publishedTimeText = item.textualUploadDate ?: "",
                            text = text,
                            likeCountText = likes,
                            isHearted = item.isHeartedByUploader
                        )?.let { commentsList.add(it) }
                    }
                }
            } catch (e: Exception) {
                Log.d("MusicRepository", "NewPipe comments fallback failed: ${e.message}")
            }
        }

        CommentsResult(
            comments = commentsList.take(MAX_COMMENTS),
            commentCountText = commentCountText.take(MAX_COMMENT_META_CHARS),
            createCommentParams = createCommentParams
                ?.takeIf { it.length <= MAX_CONTINUATION_TOKEN_CHARS }
        )
    }

    private fun encodeProtobufVarint(value: Int, out: java.io.ByteArrayOutputStream) {
        var v = value
        while ((v and 0x7F.inv()) != 0) {
            out.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        out.write(v and 0x7F)
    }

    private fun synthesizeCreateCommentParams(videoId: String): String {
        val vidBytes = videoId.trim().toByteArray(Charsets.UTF_8)
        val inner = java.io.ByteArrayOutputStream()
        inner.write(0x10)
        inner.write(0x00)
        val innerBytes = inner.toByteArray()

        val outer = java.io.ByteArrayOutputStream()
        outer.write(0x12)
        encodeProtobufVarint(vidBytes.size, outer)
        outer.write(vidBytes)
        outer.write(0x2A)
        encodeProtobufVarint(innerBytes.size, outer)
        outer.write(innerBytes)
        outer.write(0x38)
        outer.write(0x01)

        return android.util.Base64.encodeToString(
            outer.toByteArray(),
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        )
    }

    suspend fun saveRemotePlaylistToLibrary(
        playlistId: String,
        isSaved: Boolean,
        expectedGeneration: Long? = accountGenerationOrNull()
    ): Boolean = withContext(Dispatchers.IO) {
        val cleanId = playlistId.removePrefix("VL").trim()
        if (cleanId.isBlank()) return@withContext false
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        if (!auth.isLoggedIn() || auth.getCookie().isNullOrBlank()) return@withContext false
        if (!isGenerationCurrent(expectedGeneration)) return@withContext false

        try {
            val origin = "https://music.youtube.com"
            val endpoint = if (isSaved) "like/like" else "like/removelike"
            val (hlCode, glCode) = resolveHlGl()
            val payload = org.json.JSONObject().apply {
                put("context", org.json.JSONObject().apply {
                    put("client", org.json.JSONObject().apply {
                        put("clientName", YTM_CLIENT_NAME)
                        put("clientVersion", YTM_CLIENT_VERSION)
                        put("hl", hlCode)
                        put("gl", glCode)
                    })
                })
                put("target", org.json.JSONObject().apply {
                    put("playlistId", cleanId)
                })
            }

            val reqBuilder = okhttp3.Request.Builder()
                .url("$origin/youtubei/v1/$endpoint")
                .header("Content-Type", "application/json")
                .header("User-Agent", YTM_USER_AGENT)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("X-Origin", origin)
                .header("X-YouTube-Client-Name", "67")
                .header("X-YouTube-Client-Version", YTM_CLIENT_VERSION)

            if (!auth.applyAuthToRequest(reqBuilder, payload, origin, expectedGeneration, "$origin/youtubei/v1/$endpoint")) {
                return@withContext false
            }
            reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))
            HttpClientProvider.apiClient
                .executeWithValidatedRedirects(
                    reqBuilder.build(),
                    TrustedHosts::isInnerTubeUrl
                ).use { resp ->
                resp.isSuccessful
            }
        } catch (e: Exception) {
            Log.e("MusicRepository", "saveRemotePlaylistToLibrary error: ${e.message}")
            false
        }
    }

    suspend fun postTrackComment(
        videoId: String,
        createCommentParams: String?,
        commentText: String,
        expectedGeneration: Long? = accountGenerationOrNull()
    ): Boolean = withContext(Dispatchers.IO) {
        /* Cap before trim/hash/payload so every downstream use sees the
           bounded draft; take() can split a surrogate pair at the
           boundary, so drop a trailing high surrogate. */
        val cappedCommentText = commentText.take(MAX_COMMENT_DRAFT_CHARS).let { capped ->
            if (capped.lastOrNull()?.isHighSurrogate() == true) {
                capped.dropLast(1)
            } else {
                capped
            }
        }.trim()
        if (!isValidRemoteId(videoId) || cappedCommentText.isBlank()) return@withContext false
        val auth = com.ayashii.kuro.data.auth.AuthManager.getInstance()
        if (!auth.isLoggedIn() || auth.getCookie().isNullOrBlank()) return@withContext false
        if (!isGenerationCurrent(expectedGeneration)) return@withContext false

        val postKey = "$expectedGeneration|$videoId|${cappedCommentText.hashCode()}"
        synchronized(inFlightCommentPosts) {
            if (!inFlightCommentPosts.add(postKey)) return@withContext false
        }
        try {
            val fetchedParams = if (!createCommentParams.isNullOrBlank()) {
                createCommentParams
            } else {
                getTrackComments(videoId).createCommentParams
            }
            val candidateParams = listOfNotNull(
                fetchedParams?.takeIf { it.isNotBlank() },
                synthesizeCreateCommentParams(videoId)
            ).distinct()

            val (hlCode, glCode) = resolveHlGl()
            val visitorData = ensureVisitorData()
            val targets = listOf(
                Triple("https://www.youtube.com", "WEB", "2.20250214.01.00" to "1"),
                Triple("https://music.youtube.com", YTM_CLIENT_NAME, YTM_CLIENT_VERSION to "67")
            )

            for (paramsToUse in candidateParams) {
                for ((targetIdx, target) in targets.withIndex()) {
                    /* Re-check before every attempt: a comment initiated
                       under one account must never post as another. */
                    if (!isGenerationCurrent(expectedGeneration)) return@withContext false
                    val (origin, clientName, verAndId) = target
                    if (targetIdx > 0) delay(300L) /* brief backoff between retry attempts*/
                    val (clientVer, clientIdNum) = verAndId
                    val payload = org.json.JSONObject().apply {
                        put("context", org.json.JSONObject().apply {
                            put("client", org.json.JSONObject().apply {
                                put("clientName", clientName)
                                put("clientVersion", clientVer)
                                put("hl", hlCode)
                                put("gl", glCode)
                                if (!visitorData.isNullOrBlank()) {
                                    put("visitorData", visitorData)
                                }
                            })
                        })
                        put("createCommentParams", paramsToUse)
                        put("commentText", cappedCommentText)
                    }

                    val reqBuilder = okhttp3.Request.Builder()
                        .url("$origin/youtubei/v1/comment/create_comment")
                        .header("Content-Type", "application/json")
                        .header("User-Agent", YTM_USER_AGENT)
                        .header("Origin", origin)
                        .header("Referer", "$origin/watch?v=$videoId")
                        .header("X-Origin", origin)
                        .header("X-YouTube-Client-Name", clientIdNum)
                        .header("X-YouTube-Client-Version", clientVer)
                    if (!visitorData.isNullOrBlank()) {
                        reqBuilder.header("X-Goog-Visitor-Id", visitorData)
                    }

                    if (!auth.applyAuthToRequest(reqBuilder, payload, origin, expectedGeneration, "$origin/youtubei/v1/comment/create_comment")) {
                        return@withContext false
                    }
                    reqBuilder.post(payload.toString().toRequestBody("application/json".toMediaType()))

                    /* create_comment has no idempotency key, so the retry
                       loop may only continue after a definite failure
                       (explicit error payload or HTTP 4xx). A 2xx whose
                       shape we do not recognize, or a 5xx, is ambiguous:
                       the comment may already exist, and retrying with
                       the next params/origin would post a duplicate
                       under the user's account. Stop instead. */
                    val outcome = HttpClientProvider.apiClient
                        .executeWithValidatedRedirects(
                            reqBuilder.build(),
                            TrustedHosts::isInnerTubeUrl
                        ).use { resp ->
                        if (resp.code == 400) invalidateVisitorDataIfCurrent(visitorData)
                        val bodyStr = resp.body.readStringCapped(MAX_INNERTUBE_BYTES).orEmpty()
                        /* Parse once, through the same depth/token
                           guard as every other InnerTube body; an
                           unparseable body keeps the old ambiguous
                           handling below. */
                        val responseJson = if (bodyStr.isNotBlank()) {
                            parseInnerTubeJson(bodyStr)
                        } else null
                        val hasError = responseJson?.has("error") == true
                        when {
                            resp.isSuccessful && !hasError -> {
                                val recognized = responseJson != null && (
                                    responseJson.has("actions") ||
                                        responseJson.has("actionResults") ||
                                        responseJson.has("frameworkUpdates")
                                    )
                                if (recognized) "posted" else "ambiguous-ok"
                            }
                            hasError || resp.code in 400..499 -> "failed"
                            else -> "ambiguous-fail"
                        }
                    }
                    when (outcome) {
                        "posted" -> return@withContext true
                        /* Ambiguous 2xx almost certainly posted; report
                           success rather than inviting a manual repost.
                           Ambiguous 5xx reports failure but still stops. */
                        "ambiguous-ok" -> return@withContext true
                        "ambiguous-fail" -> return@withContext false
                        else -> Unit /* definite failure: try next candidate */
                    }
                }
            }
            false
        } catch (e: Exception) {
            /* A network failure mid-post is ambiguous too; it propagates
               out of the retry loop instead of trying the next candidate. */
            Log.e("MusicRepository", "postTrackComment failed: ${e.message}")
            false
        } finally {
            synchronized(inFlightCommentPosts) {
                inFlightCommentPosts.remove(postKey)
            }
        }
    }
}