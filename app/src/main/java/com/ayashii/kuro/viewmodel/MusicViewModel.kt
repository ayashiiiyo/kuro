package com.ayashii.kuro.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.ayashii.kuro.data.model.CommentsResult
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.PlaylistBrowseDetails
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.model.YtmComment
import com.ayashii.kuro.data.FavoritesStoreLock
import com.ayashii.kuro.data.cache.HistoryStore
import com.ayashii.kuro.data.quarantineCorruptValue
import com.ayashii.kuro.data.safeGetString
import com.ayashii.kuro.data.cache.UiSnapshot
import com.ayashii.kuro.data.cache.UiStateCache
import com.ayashii.kuro.data.offline.OfflineMusicManager
import com.ayashii.kuro.data.player.PlayerQueueManager
import com.ayashii.kuro.data.settings.AudioSubQuality
import com.ayashii.kuro.data.remote.MusicRepository
import com.ayashii.kuro.service.PlaybackService
import com.ayashii.kuro.widget.WIDGET_FAVORITES_CHANGED
import com.ayashii.kuro.widget.WIDGET_SOURCE_URL_KEY
import com.ayashii.kuro.widget.WidgetStateStoreLock
import com.ayashii.kuro.widget.clearKuroWidgetState
import com.ayashii.kuro.widget.updateKuroWidgets
import com.ayashii.kuro.widget.parsePersistedTrackArray
import com.ayashii.kuro.widget.sanitizedPersistedTrackUrl
import com.ayashii.kuro.widget.scrubGoogleVideoUrlsForBackup
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MusicViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        /* 3 pages x 3 rows x 3 columns of tiles. */
        const val SPEED_DIAL_SLOTS = 27
        /* Upper bound on how long the skip spinner may stay visible. */
        const val LOADING_TRACK_TIMEOUT_MS = 15_000L
        /* Burst window for coalescing favorites snapshots (see
           saveStoredFavorites). */
        const val FAVORITES_COALESCE_WINDOW_MS = 500L
        /* Full search may not start until typing has been quiet this
           long; see searchWithFilter's settle gate. */
        const val SEARCH_TYPING_SETTLE_MS = 1_000L
        /* Liked/playlist sync throttle: minimum gap between starts, and
           the longer gap after a successful sync. */
        const val SYNC_MIN_START_INTERVAL_MS = 10_000L
        const val SYNC_SUCCESS_THROTTLE_MS = 45_000L
        /* Genre/mood chip results stay fresh 5 min, matching the
           repository shelves TTL; pull-to-refresh invalidates them. */
        const val GENRE_CACHE_TTL_MS = 5 * 60 * 1000L
        const val GENRE_CACHE_MAX_ENTRIES = 8
    }

    /* Pass the application so the repository can run
       KuroApp.ensureNewPipeInitialized() before its first extractor use
       (its `service` is lazy now and must not race the background init). */
    private val repository = MusicRepository.getInstance(application)
    private val queueManager = PlayerQueueManager.getInstance()
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    private val _currentTrack = MutableStateFlow<Track?>(null)
    val currentTrack = _currentTrack.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying = _isPlaying.asStateFlow()

    private val _isLoadingTrack = MutableStateFlow(false)
    val isLoadingTrack = _isLoadingTrack.asStateFlow()

    private val _playbackPosition = MutableStateFlow(0L)
    val playbackPosition = _playbackPosition.asStateFlow()

    private val _bufferedPosition = MutableStateFlow(0L)
    val bufferedPosition = _bufferedPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration = _duration.asStateFlow()

    private val _isPlayerExpanded = MutableStateFlow(false)
    val isPlayerExpanded = _isPlayerExpanded.asStateFlow()

    private val _homeSections = MutableStateFlow<List<HomeSection>>(emptyList())
    val homeSections = _homeSections.asStateFlow()

    private val _trendingTracks = MutableStateFlow<List<Track>>(emptyList())
    val trendingTracks = _trendingTracks.asStateFlow()

    private val _searchResults = MutableStateFlow<List<Track>>(emptyList())
    val searchResults = _searchResults.asStateFlow()

    private val _genreTracks = MutableStateFlow<List<Track>>(emptyList())
    val genreTracks: StateFlow<List<Track>> = _genreTracks.asStateFlow()

    private val _genreSections = MutableStateFlow<List<HomeSection>>(emptyList())
    val genreSections: StateFlow<List<HomeSection>> = _genreSections.asStateFlow()

    private val _isLoadingGenre = MutableStateFlow(false)
    val isLoadingGenre: StateFlow<Boolean> = _isLoadingGenre.asStateFlow()

    private val _activeBrowseDetails = MutableStateFlow<PlaylistBrowseDetails?>(null)
    val activeBrowseDetails: StateFlow<PlaylistBrowseDetails?> = _activeBrowseDetails.asStateFlow()

    private val _isLoadingBrowseDetails = MutableStateFlow(false)
    val isLoadingBrowseDetails: StateFlow<Boolean> = _isLoadingBrowseDetails.asStateFlow()

    private val _trackComments = MutableStateFlow(CommentsResult())
    val trackComments: StateFlow<CommentsResult> = _trackComments.asStateFlow()

    private val _isLoadingComments = MutableStateFlow(false)
    val isLoadingComments: StateFlow<Boolean> = _isLoadingComments.asStateFlow()

    private val _isPostingComment = MutableStateFlow(false)
    val isPostingComment: StateFlow<Boolean> = _isPostingComment.asStateFlow()

    private val _relatedTracks = MutableStateFlow<List<Track>>(emptyList())
    val relatedTracks: StateFlow<List<Track>> = _relatedTracks.asStateFlow()

    private val _suggestions = MutableStateFlow<List<String>>(emptyList())
    val suggestions = _suggestions.asStateFlow()

    private val favPrefs = getApplication<Application>().getSharedPreferences("kuro_favorites", Context.MODE_PRIVATE)

    private val _favorites = MutableStateFlow<List<Track>>(emptyList())
    val favorites = _favorites.asStateFlow()

    /* Optimistic likes whose server write has not been confirmed yet. Remote*/
    /* sync must never delete these. */
    private val pendingLikedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /* Favorites created while anonymous. They are local-only: a later
       login must neither delete them during liked-sync nor upload them
       to that account. Persisted by id so process death between login
       and the first sync cannot lose the distinction. */
    private val localOnlyFavoriteIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /* Pre-load mutation guard (batch 4): favorites load async in
       init, and a toggle landing first used to leading-edge commit
       its one-track snapshot over the stored fav_list. Until the
       initial load lands, toggles record their desired end state
       here, saves only queue their callbacks, and the load replays
       the intents onto the disk list and persists the merged
       result. Desired state, not a flip: the heart the user saw
       reflected the still-empty in-memory list. Intents/callbacks
       are guarded by favoritesPersistLock; the gate lets liked-sync
       wait for the load instead of merging against a partial list. */
    @Volatile
    private var favoritesLoaded = false
    private val favoritesLoadGate = CompletableDeferred<Unit>()
    private data class PreLoadFavoriteIntent(
        val track: Track,
        val present: Boolean,
        val generation: Long
    )
    private val pendingPreLoadFavoriteIntents =
        mutableListOf<PreLoadFavoriteIntent>()
    private val pendingPreLoadFavoriteCallbacks = mutableListOf<() -> Unit>()
    /* An external-toggle reload that beat the initial load already
       published the prefs list, so the load completion merges onto
       the live list instead of its possibly older disk read. */
    @Volatile
    private var favoritesReloadedBeforeLoad = false

    private fun persistLocalOnlyFavoriteIds() {
        /* Before the initial load the in-memory set does not yet
           hold the disk tags; persisting it would erase them. The
           load completion persists the merged set. */
        if (!favoritesLoaded) return
        synchronized(favoritesPersistLock) {
            val arr = JSONArray()
            localOnlyFavoriteIds.sorted().forEach { arr.put(it) }
            val raw = arr.toString()
            if (favPrefs.safeGetString("fav_local_only_ids", null) != raw) {
                favPrefs.edit().putString("fav_local_only_ids", raw).commit()
            }
        }
    }

    private fun loadLocalOnlyFavoriteIds() {
        val raw = favPrefs.safeGetString("fav_local_only_ids", null) ?: return
        val arr = parsePersistedTrackArray(raw)
        if (arr == null) {
            /* Corrupt/over-budget: quarantine before the next
               persist overwrites it with the in-memory set. */
            if (raw.isNotBlank()) {
                favPrefs.quarantineCorruptValue(
                    "fav_local_only_ids_corrupt_backup", raw,
                    scrub = ::scrubGoogleVideoUrlsForBackup
                )
            }
            return
        }
        for (i in 0 until arr.length()) {
            arr.optString(i)
                .takeIf { it.isNotBlank() && it != "null" && it.length <= 256 }
                ?.let { localOnlyFavoriteIds.add(it) }
        }
    }
    /* Serializes favorites persistence (finding 24): snapshots write in
       launch order on one thread, so an older snapshot can no longer land
       after a newer one in kuro_favorites. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val favoritesPersistDispatcher = Dispatchers.IO.limitedParallelism(1)

    /* Coalesced favorites persistence (efficiency #13): the whole list is
       serialized on every save, so a burst (rapid toggles, toggle + sync)
       used to rewrite the full JSON per mutation. The first save in a
       burst still writes immediately (leading edge — widget/service
       toggles read-modify-write the same prefs, so the single-toggle
       race window must not grow); further saves inside the window
       collapse into one trailing write of the latest snapshot, with all
       queued onSaved callbacks firing after it. */
    private class PendingFavoritesSave(
        val list: List<Track>,
        val generation: Long,
        val fingerprint: String?,
        val callbacks: MutableList<() -> Unit>,
        /* Raw fav_list in prefs when this burst's first snapshot was
           taken. Before any write lands, prefs are re-read and
           compared against this (and against our own last write):
           a difference means the widget/notification toggled a
           favorite externally during the coalescing window, and
           that change is merged into the snapshot instead of being
           overwritten by the trailing write. */
        val basePrefsRaw: String?
    )

    /* Shared with the widget/notification favorite toggles (see
       FavoritesStoreLock): every fav_list writer and the logout clear
       below serialize on this one lock, so a toggle's
       generation/fingerprint recheck + apply() is atomic against the
       clear instead of landing the old account's list after it. */
    private val favoritesPersistLock = FavoritesStoreLock.lock
    private var pendingFavoritesSave: PendingFavoritesSave? = null
    private var favoritesPersistJob: Job? = null
    private var lastFavoritesWriteStartedAtMs = -FAVORITES_COALESCE_WINDOW_MS
    /* Raw fav_list this ViewModel last wrote (guarded by
       favoritesPersistLock): prefs differing from both a snapshot's
       base and this value were changed externally. */
    private var lastWrittenFavoritesRaw: String? = null
    /* External widget/notification changes already merged into a
       landed write but not yet reflected in _favorites (the trailing
       snapshot was taken before the toggle). Applied to later
       snapshots until reloadFavoritesFromPrefs incorporates them
       into the UI state, after which new snapshots reflect them. */
    private var externalFavoritesAdded: List<Track> = emptyList()
    private var externalFavoritesRemovedIds: Set<String> = emptySet()
    private var externalFavoritesIncorporated = false
    /* Raw fav_list whose external diff reloadFavoritesFromPrefs has
       already consumed into the UI/pending snapshot (guarded by
       favoritesPersistLock). It is newer than lastWrittenFavoritesRaw,
       so a further external toggle on top of it must diff against
       this raw, not against our older write — diffing against the
       older write would re-include the consumed diff. Cleared once
       a write of ours lands and supersedes it. */
    private var consumedExternalPrefsRaw: String? = null
    /* Likes confirmed by the server; remote truth may delete anything else. */
    private val confirmedLikedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun loadStoredFavorites(): List<Track> {
        /* Favorites persisted under a different (or since logged-out) account
           must not load into this session, even if a logout clear did not
           reach disk. Untagged rows are anonymous/local favorites.
           Safe getters: one poisoned key type must not crash the
           load (or, for the tag, silently reclassify an account's
           favorites as anonymous local ones -- a poisoned tag fails
           closed like a mismatched one). */
        var fingerprintPoisoned = false
        val storedFp = favPrefs.safeGetString("fav_account_fp", null) {
            fingerprintPoisoned = true
        }?.takeIf { it.isNotBlank() }
        if (fingerprintPoisoned ||
            (storedFp != null && storedFp != currentAccountFingerprint())
        ) {
            /* Under the shared persist lock so this removal is atomic
               against a favorites writer's check-and-commit (finding
               59), re-reading the tag inside the lock: a list written
               by the next account after the check above must not be
               removed as if it were the stale one. */
            val dropped = synchronized(favoritesPersistLock) {
                var tagPoisonedNow = false
                val tagNow = favPrefs.safeGetString("fav_account_fp", null) {
                    tagPoisonedNow = true
                }?.takeIf { it.isNotBlank() }
                if (tagPoisonedNow ||
                    (fingerprintPoisoned && tagNow == null) ||
                    (tagNow != null && tagNow != currentAccountFingerprint())
                ) {
                    favPrefs.edit().remove("fav_list").remove("fav_account_fp")
                        .remove("fav_local_only_ids")
                        .remove("fav_list_corrupt_backup")
                        .remove("fav_list_corrupt_backup_2")
                        .remove("fav_local_only_ids_corrupt_backup")
                        .remove("fav_local_only_ids_corrupt_backup_2")
                        .commit()
                    localOnlyFavoriteIds.clear()
                    true
                } else {
                    false
                }
            }
            if (dropped) return emptyList()
        }
        val jsonStr = favPrefs.safeGetString("fav_list", null) ?: return emptyList()
        val stored = parseStoredFavoritesOrNull(jsonStr) ?: run {
            /* Corrupt/over-budget fav_list: quarantine the raw value
               before any later save overwrites it with the empty
               list this load returns. */
            if (jsonStr.isNotBlank()) {
                favPrefs.quarantineCorruptValue(
                    "fav_list_corrupt_backup", jsonStr,
                    scrub = ::scrubGoogleVideoUrlsForBackup
                )
            }
            emptyList()
        }
        loadLocalOnlyFavoriteIds()
        if (storedFp == null) {
            /* Untagged rows are anonymous/local favorites (including
               widget toggles made while this ViewModel was dead). */
            val before = localOnlyFavoriteIds.size
            stored.forEach { localOnlyFavoriteIds.add(it.id) }
            if (localOnlyFavoriteIds.size != before) persistLocalOnlyFavoriteIds()
        } else {
            localOnlyFavoriteIds.retainAll(stored.mapTo(HashSet()) { it.id })
        }
        return stored
    }

    private fun parseStoredFavorites(jsonStr: String?): List<Track> =
        parseStoredFavoritesOrNull(jsonStr) ?: emptyList()

    /* Reviewer B2 L7: fav_list is parsed raw at startup and on every
       external-toggle merge. The guarded parse bounds depth/node
       count before org.json recurses (StackOverflowError is an Error
       catch (Exception) would miss) and fails closed: null here,
       empty list for plain loads. L2: a legacy entry's signed
       googlevideo URL is replaced by the watch URL on load, so the
       next save cannot re-persist it. */
    private fun parseStoredFavoritesOrNull(jsonStr: String?): List<Track>? {
        val arr = parsePersistedTrackArray(jsonStr) ?: return null
        val list = mutableListOf<Track>()
        val seenIds = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            /* Blank/"null" (JSON null coerced) and duplicate ids
               crash the keyed favorites LazyColumn on every visit,
               and a duplicate toggle would only remove the first
               copy. First copy wins. */
            if (id.isBlank() || id == "null" || id.length > 256 ||
                !seenIds.add(id)
            ) {
                continue
            }
            list.add(
                Track(
                    id = id,
                    url = sanitizedPersistedTrackUrl(obj.optString("url"), id),
                    title = obj.optString("title"),
                    artist = obj.optString("artist"),
                    thumbnailUrl = obj.optString("thumbnailUrl"),
                    durationSeconds = obj.optLong("durationSeconds", 0L),
                    isFavorite = true
                )
            )
        }
        return list
    }

    /**
     * Merge external (widget/notification) favorites changes into
     * [snapshotList]. Must be called under favoritesPersistLock.
     *
     * Prefs are re-read: if the current raw fav_list differs from
     * both [basePrefsRaw] (prefs when the snapshot burst started)
     * and our own last write, an external toggle landed in between.
     * Its diff against the last state we know prefs held (our last
     * write, else the base) — tracks added / ids removed — is
     * applied on top of the snapshot and remembered as carry-over,
     * so a trailing snapshot taken before the toggle cannot undo
     * it either. With no new external change, any not-yet-
     * incorporated carry-over is still applied.
     *
     * Returns the merged list paired with the raw fav_list observed
     * in prefs: a caller incorporating the merge into a pending
     * snapshot must advance that snapshot's base to this raw, or
     * the same external diff is re-detected at write time and
     * re-applied over a deliberate user re-toggle made meanwhile.
     */
    private fun mergeExternalFavoritesLocked(
        snapshotList: List<Track>,
        basePrefsRaw: String?
    ): Pair<List<Track>, String?> {
        val currentRaw = favPrefs.safeGetString("fav_list", null)
        if (currentRaw != basePrefsRaw && currentRaw != lastWrittenFavoritesRaw) {
            /* Diff against the newest prefs state the external writer
               built on: the consumed raw when this snapshot's base
               was advanced to it, else our own last write. */
            val diffBaseRaw = if (basePrefsRaw != null &&
                basePrefsRaw == consumedExternalPrefsRaw
            ) {
                basePrefsRaw
            } else {
                lastWrittenFavoritesRaw ?: basePrefsRaw
            }
            val diffBase = parseStoredFavorites(diffBaseRaw)
            /* L7: a corrupt/over-budget external raw is not a
               deliberate empty list; diffing it as empty would merge
               as "everything removed" and wipe the snapshot. Skip
               the diff (carry-over below still applies), quarantine
               the corrupt raw, and only then let the pending write
               replace it. */
            val external = parseStoredFavoritesOrNull(currentRaw)
            if (external == null && !currentRaw.isNullOrBlank()) {
                favPrefs.quarantineCorruptValue(
                    "fav_list_corrupt_backup", currentRaw,
                    scrub = ::scrubGoogleVideoUrlsForBackup
                )
            }
            val diffBaseIds = diffBase.mapTo(HashSet()) { it.id }
            val externalIds = external?.mapTo(HashSet()) { it.id }.orEmpty()
            val added = external?.filter { it.id !in diffBaseIds }.orEmpty()
            val removedIds = if (external == null) {
                emptySet()
            } else {
                diffBaseIds - externalIds
            }
            if (added.isNotEmpty() || removedIds.isNotEmpty()) {
                externalFavoritesAdded =
                    (added + externalFavoritesAdded).distinctBy { it.id }
                        .filter { it.id !in removedIds }
                externalFavoritesRemovedIds =
                    (externalFavoritesRemovedIds + removedIds) -
                        added.mapTo(HashSet()) { it.id }
                externalFavoritesIncorporated = false
            }
        }
        if (externalFavoritesAdded.isEmpty() && externalFavoritesRemovedIds.isEmpty()) {
            return snapshotList to currentRaw
        }
        val snapshotIds = snapshotList.mapTo(HashSet()) { it.id }
        val prepended = externalFavoritesAdded.filter { it.id !in snapshotIds }
        val kept = snapshotList.filter { it.id !in externalFavoritesRemovedIds }
        val merged = if (prepended.isEmpty() && kept.size == snapshotList.size) {
            snapshotList
        } else {
            prepended + kept
        }
        return merged to currentRaw
    }

    private fun saveStoredFavorites(list: List<Track>, onSaved: (() -> Unit)? = null) {
        /* Pre-load snapshot: not the whole list, so persisting it
           would overwrite the stored favorites. Queue the callback;
           the load completion persists the merged list and fires
           it. The mutation itself is recorded as an intent by
           toggleFavorite (liked-sync waits on the load gate). */
        synchronized(favoritesPersistLock) {
            if (!favoritesLoaded) {
                onSaved?.let { pendingPreLoadFavoriteCallbacks.add(it) }
                return
            }
        }
        val generation = currentAccountGeneration()
        val fingerprint = currentAccountFingerprint()
        val nowMs = SystemClock.elapsedRealtime()
        var writeNow: PendingFavoritesSave? = null
        var scheduleTrailingInMs: Long? = null
        synchronized(favoritesPersistLock) {
            /* Once the UI state has incorporated external changes,
               new snapshots already reflect them (including a
               deliberate re-toggle), so the carry-over must not
               re-apply on top. */
            if (externalFavoritesIncorporated) {
                externalFavoritesAdded = emptyList()
                externalFavoritesRemovedIds = emptySet()
                externalFavoritesIncorporated = false
            }
            val basePrefsRaw = favPrefs.safeGetString("fav_list", null)
            val pending = pendingFavoritesSave
            when {
                pending != null && pending.generation == generation -> {
                    /* Same burst: keep only the latest snapshot, but every
                       queued callback still fires after the trailing write.
                       The burst keeps its original base so an external
                       toggle anywhere in the window is still detected. */
                    pendingFavoritesSave = PendingFavoritesSave(
                        list, generation, fingerprint,
                        pending.callbacks.apply { onSaved?.let { add(it) } },
                        pending.basePrefsRaw
                    )
                }
                nowMs - lastFavoritesWriteStartedAtMs >= FAVORITES_COALESCE_WINDOW_MS -> {
                    /* Leading edge: write immediately, as before coalescing. */
                    lastFavoritesWriteStartedAtMs = nowMs
                    writeNow = PendingFavoritesSave(
                        list, generation, fingerprint,
                        mutableListOf<() -> Unit>().apply { onSaved?.let { add(it) } },
                        basePrefsRaw
                    )
                }
                else -> {
                    /* Inside the burst window (or a stale-generation
                       pending snapshot): replace with the latest snapshot.
                       Callbacks from a previous account are dropped with
                       its snapshot instead of firing for the new one. */
                    pendingFavoritesSave = PendingFavoritesSave(
                        list, generation, fingerprint,
                        mutableListOf<() -> Unit>().apply { onSaved?.let { add(it) } },
                        basePrefsRaw
                    )
                    scheduleTrailingInMs =
                        FAVORITES_COALESCE_WINDOW_MS - (nowMs - lastFavoritesWriteStartedAtMs)
                }
            }
        }
        writeNow?.let { writeFavoritesSnapshot(it) }
        scheduleTrailingInMs?.let { delayMs ->
            favoritesPersistJob?.cancel()
            favoritesPersistJob = viewModelScope.launch {
                delay(delayMs)
                val snapshot = synchronized(favoritesPersistLock) {
                    val pending = pendingFavoritesSave
                    pendingFavoritesSave = null
                    if (pending != null) {
                        lastFavoritesWriteStartedAtMs = SystemClock.elapsedRealtime()
                    }
                    pending
                }
                if (snapshot != null) writeFavoritesSnapshot(snapshot)
            }
        }
    }

    private fun writeFavoritesSnapshot(snapshot: PendingFavoritesSave) {
        viewModelScope.launch(favoritesPersistDispatcher) {
            /* A save queued before logout/switch must not write the previous
               account's favorites back after they were cleared. */
            if (!isCurrentAccountGeneration(snapshot.generation)) return@launch
            try {
                /* Reviewer B2 L1: merge, serialization and commit all
                   run under one favoritesPersistLock hold. Previously
                   the merge ran under the lock but serialization
                   happened after releasing it, and the commit then
                   landed without re-merging -- a widget/notification
                   toggle in that gap was silently overwritten by the
                   stale merged snapshot. Holding the lock across
                   serialization (bounded by the favorites list size,
                   on the single-threaded persist dispatcher) makes
                   the whole read-modify-write atomic against those
                   toggles and against the logout clear, which takes
                   the same lock: a toggle either lands before this
                   merge (and is merged in) or after the commit (and
                   builds on it). Finding 59's generation recheck
                   stays inside the same hold, immediately before
                   commit(). commit() stays: coalescing already cut
                   the write count, and favorites are worth the
                   synchronous durability. */
                val (mergedList, committed) = synchronized(favoritesPersistLock) {
                    if (!isCurrentAccountGeneration(snapshot.generation)) {
                        snapshot.list to false
                    } else {
                        val merged = mergeExternalFavoritesLocked(
                            snapshot.list, snapshot.basePrefsRaw
                        ).first
                        val arr = JSONArray()
                        merged.filter { it.id.isNotBlank() && it.id != "null" }
                            .distinctBy { it.id }
                            .forEach { t ->
                                val obj = JSONObject().apply {
                                    put("id", t.id)
                                    /* L2: never re-persist a signed
                                       googlevideo URL carried in memory. */
                                    put("url", sanitizedPersistedTrackUrl(t.url, t.id))
                                    put("title", t.title)
                                    put("artist", t.artist)
                                    put("thumbnailUrl", t.thumbnailUrl)
                                    put("durationSeconds", t.durationSeconds)
                                }
                                arr.put(obj)
                            }
                        val rawToWrite = arr.toString()
                        favPrefs.edit()
                            .putString("fav_list", rawToWrite)
                            .putString("fav_account_fp", snapshot.fingerprint.orEmpty())
                            .commit()
                        lastWrittenFavoritesRaw = rawToWrite
                        /* Our write supersedes any consumed external raw. */
                        consumedExternalPrefsRaw = null
                        merged to true
                    }
                }
                if (!committed) return@launch
                if (isCurrentAccountGeneration(snapshot.generation)) {
                    withContext(Dispatchers.Main.immediate) {
                        /* Reflect a merged external change in the UI
                           when nothing newer has superseded this
                           snapshot in the meantime. */
                        if (mergedList !== snapshot.list &&
                            _favorites.value.map { it.id } ==
                            snapshot.list.map { it.id }
                        ) {
                            _favorites.value = mergedList
                            synchronized(favoritesPersistLock) {
                                externalFavoritesIncorporated = true
                            }
                            val cur = _currentTrack.value
                            if (cur != null) {
                                val isFav = mergedList.any { it.id == cur.id }
                                if (cur.isFavorite != isFav) {
                                    val updated = cur.copy(isFavorite = isFav)
                                    _currentTrack.value = updated
                                    queueManager.updateCurrentTrack(updated)
                                }
                            }
                        }
                        snapshot.callbacks.forEach { it.invoke() }
                    }
                }
            } catch (e: Exception) {
                Log.e("KuroVM", "Save favorites error: ${e.message}")
            }
        }
    }

    private val _isLoadingTrending = MutableStateFlow(false)
    val isLoadingTrending = _isLoadingTrending.asStateFlow()

    private val _isRefreshingHome = MutableStateFlow(false)
    val isRefreshingHome = _isRefreshingHome.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching = _isSearching.asStateFlow()

    val isShuffle: StateFlow<Boolean> = queueManager.isShuffle
    val repeatMode: StateFlow<Int> = queueManager.repeatMode
    val consecutiveErrors: StateFlow<Int> = queueManager.consecutiveErrors

    val authState = com.ayashii.kuro.data.auth.AuthManager.getInstance().authState

    /* Account-session generation: captured when async work starts, checked
       before its result is published or persisted. See AuthManager. */
    private fun currentAccountGeneration(): Long =
        com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountGeneration()

    private fun isCurrentAccountGeneration(generation: Long): Boolean =
        com.ayashii.kuro.data.auth.AuthManager.getInstance()
            .isCurrentAccountGeneration(generation)

    private fun currentAccountFingerprint(): String? =
        com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountFingerprint()

    val settingsManager = com.ayashii.kuro.data.settings.SettingsManager.getInstance()
    val themeMode = settingsManager.themeMode
    val audioQuality = settingsManager.audioQuality

    val audioOutputManager = com.ayashii.kuro.data.audio.AudioOutputManager.getInstance(getApplication())
    val audioDeviceState = audioOutputManager.deviceState
    fun openAudioOutputSettings() = audioOutputManager.openAudioSettings()

    private val historyStore = HistoryStore.getInstance(getApplication())
    val recentlyPlayed = historyStore.recentlyPlayed
    val searchRecents = historyStore.searchRecents

    fun removeFromRecents(trackId: String) = historyStore.removeFromRecents(trackId)
    fun clearRecentSearches() = historyStore.clearRecents()
    /* Search recents hold query strings; the screen records one on every
       submitted search so the recent list never implies "played earlier". */
    fun recordSearchQuery(query: String) = historyStore.recordSearchQuery(query)

    private val offlineManager = OfflineMusicManager.getInstance(getApplication())
    val offlineTracks = offlineManager.offlineTracks
    val downloadProgress = offlineManager.downloadProgress
    val downloadErrors = offlineManager.downloadErrors

    fun downloadTrack(track: Track, subQuality: AudioSubQuality = settingsManager.downloadSubQuality.value) {
        offlineManager.downloadTrack(track, subQuality)
    }

    fun deleteOfflineTrack(trackId: String) {
        offlineManager.deleteOfflineTrack(trackId)
    }

    fun isTrackDownloaded(trackId: String): Boolean = offlineManager.isDownloaded(trackId)

    val playlistManager = com.ayashii.kuro.data.playlist.PlaylistManager.getInstance(getApplication())
    val playlists = playlistManager.playlists
    val watchLaterTracks = playlistManager.watchLaterTracks

    fun createPlaylist(name: String) = playlistManager.createPlaylist(name)
    fun deletePlaylist(id: String) = playlistManager.deletePlaylist(id)
    fun renamePlaylist(id: String, name: String) = playlistManager.renamePlaylist(id, name)
    fun addTrackToPlaylist(id: String, track: Track) = playlistManager.addTrackToPlaylist(id, track)
    fun removeTrackFromPlaylist(id: String, trackId: String) = playlistManager.removeTrackFromPlaylist(id, trackId)
    fun toggleWatchLater(track: Track) = playlistManager.toggleWatchLater(track)
    fun isTrackInWatchLater(trackId: String) = playlistManager.isTrackInWatchLater(trackId)
    fun removeFromWatchLater(trackId: String) = playlistManager.removeFromWatchLater(trackId)

    fun playWatchLater(startTrack: Track? = null, shuffle: Boolean = false) {
        val tracks = watchLaterTracks.value
        if (tracks.isEmpty()) return
        val list = if (shuffle) tracks.shuffled() else tracks
        val initial = startTrack ?: list.first()
        playTrack(initial, list)
    }

    fun playPlaylist(playlist: com.ayashii.kuro.data.playlist.Playlist, startTrack: Track? = null, shuffle: Boolean = false) {
        if (playlist.tracks.isEmpty()) return
        val list = if (shuffle) playlist.tracks.shuffled() else playlist.tracks
        val initialTrack = startTrack ?: list.first()
        playTrack(initialTrack, list)
    }

    val lyricsRepository = com.ayashii.kuro.data.lyrics.LyricsRepository(getApplication())

    private val _currentLyrics = MutableStateFlow<com.ayashii.kuro.data.lyrics.LyricsData?>(null)
    val currentLyrics = _currentLyrics.asStateFlow()

    private val _isLoadingLyrics = MutableStateFlow(false)
    val isLoadingLyrics = _isLoadingLyrics.asStateFlow()

    /* Batch 2: timer state/job live in PlayerQueueManager so a
       recents swipe (ViewModel cleared, service still playing)
       cannot kill the sleep timer. The service registers the
       pause/isPlaying hooks; this layer only delegates + observes. */
    val sleepTimerMinutes: StateFlow<Int?> = queueManager.sleepTimerMinutes

    val sleepTimerEndOfTrack: StateFlow<Boolean> =
        queueManager.sleepTimerEndOfTrackState

    fun setSleepTimer(minutes: Int?, pauseAtEndOfTrack: Boolean = false) {
        queueManager.setSleepTimer(minutes, pauseAtEndOfTrack)
    }

    fun cancelSleepTimer() {
        queueManager.cancelSleepTimer()
    }

    val queueState: StateFlow<List<Track>> = queueManager.queueState

    /** Observable queue position — drives the FullPlayerSheet artwork pager sync. */
    val queueIndexState: StateFlow<Int> = queueManager.currentIndex

    /* TODO(UI lane): prefer observing queueManager.currentIndex (StateFlow<Int>) over polling this.*/
    fun getCurrentQueueIndex(): Int = queueManager.currentIndex.value

    /* LANE-B: uses the existing `queueIndexState` (lane A) for reactive queue index reads.*/

    fun addToQueue(track: Track) {
        queueManager.addToQueue(track)
    }

    fun removeFromQueue(index: Int): Boolean {
        val wasCurrent = index == queueManager.currentIndex.value
        val removed = queueManager.removeFromQueue(index)
        if (removed && wasCurrent) {
            if (queueManager.currentTrack.value != null) {
                triggerServicePlayCurrent()
            } else {
                mediaController?.stop()
                mediaController?.clearMediaItems()
            }
        }
        return removed
    }

    fun moveQueueItem(fromIndex: Int, toIndex: Int): Boolean = queueManager.moveQueueItem(fromIndex, toIndex)

    /* LANE-B: undo support for swipe-remove in QueueBottomSheet. Composes existing*/
    /* queueManager APIs (addToQueue appends at the end, then moveQueueItem relocates*/
    /* and remaps currentIndex) — PlayerQueueManager itself is outside this lane's scope.*/
    /* Restores at the original queue slot so "UNDO" returns the exact previous order.*/
    fun restoreQueueItem(index: Int, track: Track): Boolean {
        queueManager.addToQueue(track)
        val appendedIndex = queueManager.queueState.value.size - 1
        if (appendedIndex < 0) return false
        /* Clamp to the valid range so an index captured before other removals*/
        /* lands at the queue tail instead of being silently rejected (which*/
        /* would leave the restored track at the very end).*/
        val targetIndex = index.coerceIn(0, appendedIndex)
        if (targetIndex == appendedIndex) return true
        return queueManager.moveQueueItem(appendedIndex, targetIndex)
    }

    fun clearUpcomingQueue() {
        queueManager.clearUpcomingQueue()
    }

    fun playNext(track: Track) {
        queueManager.addPlayNext(track)
    }

    fun upcomingIndicesSnapshot(): List<Int> =
        queueManager.upcomingIndicesSnapshot()

    private var progressJob: Job? = null
    private var suggestJob: Job? = null
    private var lyricsJob: Job? = null
    private var searchJob: Job? = null
    private var genreJob: Job? = null

    /* Per-chip genre/mood result cache: switching chips and back
       within the TTL republishes the exact sections/tracks instead
       of refetching and re-flattening them. Keyed by account
       generation + language + chip, so an account or language
       change can never be served the previous entry; refreshHome
       (pull-to-refresh) and clearAccountScopedState clear it
       outright. Only non-empty results are stored, so a failed
       fetch stays retryable. Accessed from the main thread only
       (loadGenreTracks/refreshHome/clear and the viewModelScope
       genre job all run there), hence no synchronization. */
    private class GenreCacheEntry(
        val sections: List<HomeSection>,
        val tracks: List<Track>,
        val storedAtMs: Long
    )

    private val genreCache = LinkedHashMap<String, GenreCacheEntry>()

    private fun genreCacheKey(genre: String, accountGeneration: Long): String =
        "$accountGeneration|${settingsManager.language.value}|$genre"

    private fun putGenreCache(
        key: String,
        sections: List<HomeSection>,
        tracks: List<Track>
    ) {
        if (sections.isEmpty() && tracks.isEmpty()) return
        genreCache.remove(key)
        genreCache[key] = GenreCacheEntry(
            sections = sections,
            tracks = tracks,
            storedAtMs = System.currentTimeMillis()
        )
        while (genreCache.size > GENRE_CACHE_MAX_ENTRIES) {
            genreCache.remove(genreCache.keys.first())
        }
    }

    /* Distinct/flatten a genre shelf list off the main thread. The
       flat track list is built from the original shelves (not the
       title-deduped sections), exactly as the inline code did. */
    private suspend fun genreShelvesResult(
        shelves: List<HomeSection>
    ): Pair<List<HomeSection>, List<Track>> = withContext(Dispatchers.Default) {
        shelves.distinctBy { it.title.trim().lowercase() } to
            shelves.flatMap { it.tracks }
                .filter { !it.isCollection && !it.isArtistProfile }
                .distinctBy { it.id }
    }

    private var radioJob: Job? = null
    private var browseDetailsJob: Job? = null
    private var commentsJob: Job? = null
    private var likedSyncJob: Job? = null
    private var playlistSyncJob: Job? = null
    private var playHomeItemJob: Job? = null
    private var playHomeItemGeneration = 0L
    /* Controller-sync guard (finding 60, run-3 #47): set by
       clearAccountScopedState to the post-switch generation, together
       with the pre-switch mediaIds (controller item, current track and
       queue). The media controller may still hold the previous
       account's item until the service's own async auth collector
       clears it, so syncing from it -- or persisting it to widget
       state -- would resurrect that track under the new account.
       A blocked mediaId stays blocked even after the new account
       queues/plays something else: a non-empty queue alone never
       lifts the guard. It lifts only when the controller reports a
       non-blocked item that is the track established in the current
       session (proof the service swapped to the new queue), or when
       the blocked item itself is the track the user has since chosen
       to play in this session (same song, established after the
       clear, so syncing it resurrects nothing). The blocked set is
       kept across generation bumps (e.g. logout then login) until
       that confirmation, and a further clear unions into it. */
    private var controllerSyncBlockedForGeneration: Long? = null
    private var blockedControllerMediaIds: Set<String> = emptySet()

    /* True when [mediaId] (a non-null controller item's id, possibly
       blank) must not be synced/persisted as current-session state.
       Also performs the guard lift described above when the item
       confirms the controller now holds a current-session track. */
    private fun shouldIgnoreControllerItem(mediaId: String): Boolean {
        val blockedIds = blockedControllerMediaIds
        val currentId = _currentTrack.value?.id
            ?: queueManager.currentTrack.value?.id
        if (blockedIds.isNotEmpty()) {
            if (mediaId.isNotBlank() && mediaId !in blockedIds &&
                mediaId == currentId
            ) {
                /* Current-generation item confirmed: the service has
                   swapped away from the pre-switch queue. */
                blockedControllerMediaIds = emptySet()
                controllerSyncBlockedForGeneration = null
                return false
            }
            if (mediaId in blockedIds && mediaId != currentId) return true
            /* A blocked id that is also the track established after
               the clear falls through and syncs normally, but the
               rest of the blocked set stays up: a stale callback for
               another pre-switch item may still be in flight. */
        }
        /* Original finding-60 rule, kept for items that were not
           recorded (or when nothing was playing at clear time):
           while the guard generation is current and nothing new is
           established, any controller item is presumed pre-switch. */
        return controllerSyncBlockedForGeneration == currentAccountGeneration() &&
            _currentTrack.value == null &&
            queueManager.queueState.value.isEmpty()
    }
    private var lastCommentsVideoId: String? = null
    private var hasPendingServicePlay = false
    private var lastLyricsLoadedForId: String? = null
    private var lastRelatedLoadedForId: String? = null

    /* Efficiency #5: lyrics / translation / related-radio are UI-only
       fetches, so they must not fan out per track change while the app
       is backgrounded or the screen is off (MainActivity onStop ->
       onAppBackgrounded, onStart -> onAppForegrounded). Starts false:
       the ViewModel is created in onCreate, before onStart, so an
       early track trigger is deferred and flushed by the first
       onAppForegrounded instead of racing the lifecycle. Playback's
       own autoplay radio lives in PlaybackService and is NOT gated. */
    @Volatile
    private var appInForeground = false
    /* Track whose UI fetches were deferred while backgrounded; only
       the latest one is kept, so skipping through tracks from the
       notification costs zero UI fetches and the track that is
       actually playing on return is the one that loads. */
    private var pendingUiFetchTrack: Track? = null
    /* Deferred fetch must bypass the lastLyricsLoadedForId guard
       (duration-resync / interrupted translation). */
    private var pendingUiFetchForceLyrics = false

    private val mediaActionReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PlaybackService.ACTION_NEXT -> skipNext(userInitiated = true)
                PlaybackService.ACTION_PREV -> skipPrevious()
                PlaybackService.ACTION_PLAYBACK_STALLED -> releaseLoadingTrack()
                WIDGET_FAVORITES_CHANGED -> reloadFavoritesFromPrefs()
            }
        }
    }

    private fun reloadFavoritesFromPrefs() {
        if (!favoritesLoaded) favoritesReloadedBeforeLoad = true
        /* A coalesced snapshot that has not landed in prefs yet is newer
           than prefs; reloading prefs over it would resurrect a just-
           removed favorite until the trailing write flips it back. But
           this reload is usually triggered BY an external widget/
           notification toggle, so merge that toggle into the pending
           snapshot (and keep the merged list as the pending snapshot)
           instead of ignoring prefs until the trailing write would
           have overwritten the toggle. */
        val pendingSnapshot = synchronized(favoritesPersistLock) {
            val pending = pendingFavoritesSave?.takeIf {
                it.generation == currentAccountGeneration()
            }
            if (pending == null) {
                /* Prefs are about to be loaded into the UI as-is, so
                   any carry-over is incorporated too: the next save
                   must clear it instead of re-applying it over a
                   deliberate user re-toggle. */
                externalFavoritesIncorporated = true
                consumedExternalPrefsRaw = favPrefs.safeGetString("fav_list", null)
                null
            } else {
                val (merged, consumedPrefsRaw) = mergeExternalFavoritesLocked(
                    pending.list, pending.basePrefsRaw
                )
                /* Mark the external diff consumed even when the
                   merged list is unchanged: advancing the pending
                   base to the raw just read stops the trailing
                   write from re-detecting the same diff and
                   undoing a user re-toggle inside the window
                   (saveStoredFavorites clears the carry-over once
                   incorporated, but kept this base). */
                pendingFavoritesSave = PendingFavoritesSave(
                    merged, pending.generation, pending.fingerprint,
                    pending.callbacks, consumedPrefsRaw
                )
                consumedExternalPrefsRaw = consumedPrefsRaw
                externalFavoritesIncorporated = true
                merged
            }
        }
        val latest = pendingSnapshot ?: loadStoredFavorites()
        /* Merge optimistic likes whose save has not landed in prefs yet
           instead of replacing them wholesale (finding 24). */
        val latestIds = latest.mapTo(HashSet()) { it.id }
        val pending = _favorites.value.filter {
            it.id in pendingLikedIds && it.id !in latestIds
        }
        val merged = pending + latest
        _favorites.value = merged
        val current = _currentTrack.value
        if (current != null) {
            val favorite = merged.any { it.id == current.id }
            if (current.isFavorite != favorite) {
                val updated = current.copy(isFavorite = favorite)
                _currentTrack.value = updated
                queueManager.updateCurrentTrack(updated)
            }
        }
    }

    private fun hasActiveWidgets(): Boolean {
        return runCatching {
            val app = getApplication<Application>()
            val mgr = android.appwidget.AppWidgetManager.getInstance(app)
            val compactIds = mgr.getAppWidgetIds(ComponentName(app, com.ayashii.kuro.widget.KuroCompactWidgetProvider::class.java))
            val squareIds = mgr.getAppWidgetIds(ComponentName(app, com.ayashii.kuro.widget.KuroSquareWidgetProvider::class.java))
            compactIds.isNotEmpty() || squareIds.isNotEmpty()
        }.getOrDefault(true)
    }

    private val widgetPersistInFlight = AtomicBoolean(false)

    private fun syncWidgetState() {
        val controller = mediaController ?: return
        if (!hasActiveWidgets()) return
        /* Finding 60 / run-3 #47: do not persist the previous
           account's controller item into widget state (tagged with
           the new account) while it is a blocked pre-switch item --
           a new queue alone does not lift that block. */
        val controllerItem = controller.currentMediaItem
        if (controllerItem != null &&
            shouldIgnoreControllerItem(controllerItem.mediaId)
        ) return
        /* Snapshot player state on the main thread (media3 objects are main-only),*/
        /* then serialize + write prefs off the main thread. Throttled so overlapping*/
        /* player callbacks don't queue duplicate JSON parse/persist work.*/
        if (!widgetPersistInFlight.compareAndSet(false, true)) return
        val item = controllerItem
        val metadata = item?.mediaMetadata
        val track = if (item != null && metadata != null) {
            Track(
                id = item.mediaId,
                /* Never localConfiguration.uri (signed stream URL):
                   it would persist into the widget snapshot. Watch
                   URL from the mediaId when the extra is absent. */
                url = sanitizedPersistedTrackUrl(
                    metadata.extras?.getString(WIDGET_SOURCE_URL_KEY)
                        ?.takeIf { it.isNotBlank() },
                    item.mediaId
                ),
                title = metadata.title?.toString().orEmpty(),
                artist = metadata.artist?.toString().orEmpty(),
                thumbnailUrl = metadata.artworkUri?.toString().orEmpty(),
                durationSeconds = controller.duration.takeIf { it > 0 }?.div(1000L) ?: 0L,
                isFavorite = _favorites.value.any { it.id == item.mediaId }
            )
        } else null
        val playing = controller.playWhenReady
        val position = controller.currentPosition.coerceAtLeast(0L)
        val duration = controller.duration.coerceAtLeast(0L)
        val repeatMode = queueManager.repeatMode.value
        val generation = currentAccountGeneration()
        val fingerprint = currentAccountFingerprint()
        val appContext = getApplication<Application>().applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val trackJson = track?.let {
                    JSONObject().apply {
                        put("id", it.id)
                        put("url", sanitizedPersistedTrackUrl(it.url, it.id))
                        put("title", it.title)
                        put("artist", it.artist)
                        put("thumbnailUrl", it.thumbnailUrl)
                        put("durationSeconds", it.durationSeconds)
                        put("isFavorite", it.isFavorite)
                    }.toString()
                }
                /* Run-3 #46: generation recheck + prefs write under
                   WidgetStateStoreLock, the same lock
                   clearKuroWidgetState holds across its clear, so
                   check-and-write is atomic against the account
                   clear. This snapshot either lands before the clear
                   (which then wipes it) or observes the new
                   generation inside the lock and writes nothing --
                   it can no longer resurrect the previous account's
                   widget track after the clear. One editor, so the
                   track/fingerprint and playback fields land
                   together. */
                val wrote = synchronized(WidgetStateStoreLock.lock) {
                    if (!isCurrentAccountGeneration(generation)) {
                        false
                    } else {
                        val prefs = appContext.getSharedPreferences(
                            "kuro_widget_state", Context.MODE_PRIVATE
                        )
                        val editor = prefs.edit()
                        if (trackJson != null) {
                            editor.putString("track", trackJson)
                                .putString("account_fp", fingerprint.orEmpty())
                        }
                        editor.putBoolean("playing", playing)
                            .putLong("position", position)
                            .putLong("duration", duration)
                            .putInt("repeat_mode", repeatMode)
                            .apply()
                        true
                    }
                }
                if (wrote) updateKuroWidgets(appContext)
            } catch (e: Exception) {
                Log.e("KuroVM", "Widget persist error: ${e.message}")
            } finally {
                widgetPersistInFlight.set(false)
            }
        }
    }

    fun retranslateActiveLyrics(
        sourceLyrics: com.ayashii.kuro.data.lyrics.LyricsData? = _currentLyrics.value,
        targetLang: com.ayashii.kuro.data.settings.LyricsLanguage = settingsManager.lyricsLanguage.value
    ) {
        val data = sourceLyrics ?: return
        /* Lyrics opt-out also covers manual/language-change retranslate:
           no provider request may leave the device while it is off. */
        if (!settingsManager.lyricsFetchEnabled.value) return
        val trackId = data.trackId
        if (!appInForeground) {
            /* Language changed while backgrounded: defer the translation
               fetch; force flag makes the foreground flush re-run it
               even though lyrics for this track are already loaded. */
            _currentTrack.value?.takeIf { it.id == trackId }?.let {
                pendingUiFetchTrack = it
                pendingUiFetchForceLyrics = true
            }
            return
        }
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch(Dispatchers.IO) {
            _isLoadingLyrics.value = true
            try {
                val translated = lyricsRepository.translateLyrics(data, targetLang)
                if (_currentTrack.value?.id == trackId) {
                    _currentLyrics.value = translated
                }
            } catch (e: Exception) {
                Log.e("KuroVM", "Retranslate lyrics error: ${e.message}")
            } finally {
                _isLoadingLyrics.value = false
            }
        }
    }

    private fun triggerLyricsAndRadioForTrack(track: Track) {
        if (!appInForeground) {
            /* Defer, don't drop: remember only the newest track and
               flush on foreground. Drop stale lyrics from the previous
               track so returning to the app never shows them under the
               new title, and do not mark this track as loaded. */
            pendingUiFetchTrack = track
            lyricsJob?.cancel()
            radioJob?.cancel()
            if (_currentLyrics.value?.trackId != track.id) {
                _currentLyrics.value = null
            }
            _isLoadingLyrics.value = false
            return
        }
        if (pendingUiFetchTrack?.id == track.id) {
            pendingUiFetchTrack = null
            pendingUiFetchForceLyrics = false
        }
        val generation = currentAccountGeneration()
        /* Lyrics opt-out: no automatic third-party fetch (and no stale
           lyrics from the previous track) when the user turned it off.
           lastLyricsLoadedForId stays unset so re-enabling can refetch. */
        if (!settingsManager.lyricsFetchEnabled.value) {
            lyricsJob?.cancel()
            _currentLyrics.value = null
            _isLoadingLyrics.value = false
        } else if (lastLyricsLoadedForId != track.id) {
        lastLyricsLoadedForId = track.id

        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch(Dispatchers.IO) {
            _currentLyrics.value = null
            /* Efisiensi batch 1: debounce 1,5 dtk; skip cepat tidak
               memulai rantai fetch lirik untuk track yang lewat. */
            delay(1_500L)
            if (_currentTrack.value?.id != track.id) return@launch
            _isLoadingLyrics.value = true
            try {
                val data = lyricsRepository.getLyrics(
                    trackId = track.id,
                    title = track.title,
                    artist = track.artist,
                    durationSeconds = track.durationSeconds,
                    autoTranslate = false
                )
                if (!isCurrentAccountGeneration(generation) ||
                    _currentTrack.value?.id != track.id
                ) {
                    return@launch
                }
                _currentLyrics.value = data

                if (data != null && data.lines.isNotEmpty() && settingsManager.autoTranslate.value &&
                    settingsManager.lyricsFetchEnabled.value) {
                    if (!appInForeground) {
                        /* Backgrounded mid-fetch: keep the lyrics, defer
                           only the translation fetch to foreground. */
                        pendingUiFetchTrack = track
                        pendingUiFetchForceLyrics = true
                        return@launch
                    }
                    val translated = lyricsRepository.translateLyrics(data, settingsManager.lyricsLanguage.value)
                    if (_currentTrack.value?.id == track.id) {
                        _currentLyrics.value = translated
                    }
                }
            } catch (e: Exception) {
                Log.e("KuroVM", "Lyrics load error: ${e.message}")
            } finally {
                _isLoadingLyrics.value = false
            }
        }
        }

        radioJob?.cancel()
        radioJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                delay(1800L)
                if (_currentTrack.value?.id != track.id) return@launch
                if (!appInForeground) {
                    /* UI related-tracks only; PlaybackService autoplay
                       radio is separate and keeps running. */
                    pendingUiFetchTrack = track
                    return@launch
                }
                val radioTracks = repository.getRadioTracks(track.id)
                if (_currentTrack.value?.id != track.id ||
                    !isCurrentAccountGeneration(generation)
                ) return@launch
                /* Related tracks are UI-only now. Queue replenishment (autoplay)*/
                /* has a single owner: PlaybackService, so two delayed jobs can no*/
                /* longer append the same radio set twice from stale snapshots.*/
                /* Mark even an empty result as loaded so a
                   background/foreground cycle does not refetch it. */
                lastRelatedLoadedForId = track.id
                if (radioTracks.isNotEmpty()) {
                    _relatedTracks.value = radioTracks
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d("KuroVM", "Automix radio fetch: ${e.message}")
            }
        }
    }

    init {
        initializeMediaController()
        loadTrending()

        viewModelScope.launch {
            queueManager.currentTrack.collect { trk ->
                if (trk == null && queueManager.queueState.value.isEmpty()) {
                    _currentTrack.value = null
                } else if (trk != null) {
                    val isFav = _favorites.value.any { it.id == trk.id }
                    val syncedTrk = if (trk.isFavorite != isFav) trk.copy(isFavorite = isFav) else trk
                    if (_currentTrack.value == syncedTrk) return@collect
                    val changedId = _currentTrack.value?.id != syncedTrk.id
                    _currentTrack.value = syncedTrk
                    if (changedId) {
                        triggerLyricsAndRadioForTrack(syncedTrk)
                    }
                }
            }
        }
        /* React to account-session changes via the AuthManager generation,
           not profile fields: profile refreshes and cookie merges emit new
           auth states but must not be mistaken for an account switch.
           Clearing happens when a signed-in account is replaced by logout
           or a different account. Login from an anonymous session keeps
           local data (favorites/history/queue built while logged out), and
           re-authenticating as the same account keeps everything. */
        var lastAccountGeneration = currentAccountGeneration()
        var lastAccountFingerprint = currentAccountFingerprint()
        viewModelScope.launch {
            authState.collect { account ->
                val generation = currentAccountGeneration()
                if (generation == lastAccountGeneration) return@collect
                val previousFingerprint = lastAccountFingerprint
                val newFingerprint =
                    com.ayashii.kuro.data.auth.AuthManager.getInstance()
                        .accountFingerprint(account)
                lastAccountGeneration = generation
                lastAccountFingerprint = newFingerprint
                if (previousFingerprint != null && previousFingerprint != newFingerprint) {
                    clearAccountScopedState()
                } else if (newFingerprint != null) {
                    /* Login from anonymous / same-account re-auth keeps
                       local data, but history and the home snapshot are
                       durably re-tagged to this account (finding 28) so
                       a later switch -- even interrupted by process
                       death -- drops them instead of carrying them to
                       the next user. */
                    /* Off-main (file/prefs commits); generation-checked
                       so a bind queued for this login cannot re-tag
                       anything after a further switch -- the load-time
                       re-tag covers process death before this runs. */
                    viewModelScope.launch(Dispatchers.IO) {
                        if (isCurrentAccountGeneration(generation)) {
                            historyStore.bindToCurrentAccount()
                            UiStateCache.bindSnapshotToCurrentAccount(getApplication())
                        }
                    }
                }
                repository.invalidateHomeCache()
                /* Force: a still-running home load from the previous session
                   must be replaced, not block this one. */
                loadTrending(force = true)
                if (account != null) {
                    syncLikedSongs()
                }
            }
        }
        var lastObservedAppLang = settingsManager.language.value
        viewModelScope.launch {
            settingsManager.language.collect { newLang ->
                if (newLang != lastObservedAppLang) {
                    lastObservedAppLang = newLang
                    repository.invalidateHomeCache()
                    /* Force, like the account change above: a home load
                       still running in the old language must be
                       replaced, not block this reload and then serve
                       its shelves. */
                    loadTrending(force = true)
                }
            }
        }
        var lastObservedLyricsLang = settingsManager.lyricsLanguage.value
        viewModelScope.launch {
            settingsManager.lyricsLanguage.collect { newTargetLang ->
                if (newTargetLang != lastObservedLyricsLang) {
                    lastObservedLyricsLang = newTargetLang
                    val existingLyrics = _currentLyrics.value
                    val activeTrk = _currentTrack.value
                    if (existingLyrics != null && activeTrk != null && existingLyrics.trackId == activeTrk.id) {
                        retranslateActiveLyrics(existingLyrics, newTargetLang)
                    }
                }
            }
        }
        viewModelScope.launch {
            settingsManager.lyricsFetchEnabled.collect { enabled ->
                if (!enabled) {
                    /* Opt-out takes effect now: cancel in-flight lyrics
                       work and drop displayed lyrics instead of letting
                       a running fetch finish into the UI. */
                    lyricsJob?.cancel()
                    _currentLyrics.value = null
                    _isLoadingLyrics.value = false
                    lastLyricsLoadedForId = null
                }
            }
        }
        val initGeneration = currentAccountGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val storedFavs = runCatching { loadStoredFavorites() }
                .getOrDefault(emptyList())
            /* Run-3 #46: publish on Main.immediate with the
               generation recheck inside that block, serialized
               against clearAccountScopedState on the main thread.
               Checking on IO and assigning there could interleave
               with the clear and resurrect the previous account's
               favorites into the next session. Batch 4: this also
               completes the pre-load guard -- replay toggle intents
               recorded before the load onto the disk list, persist
               the merged list, and always open the gate (even on an
               empty/stale load) so later saves are never suppressed
               forever. */
            withContext(Dispatchers.Main.immediate) {
                var wasLoadedBefore = false
                val (intents, callbacks) = synchronized(favoritesPersistLock) {
                    wasLoadedBefore = favoritesLoaded
                    favoritesLoaded = true
                    val drainedIntents =
                        ArrayList(pendingPreLoadFavoriteIntents)
                    pendingPreLoadFavoriteIntents.clear()
                    val drainedCallbacks =
                        ArrayList(pendingPreLoadFavoriteCallbacks)
                    pendingPreLoadFavoriteCallbacks.clear()
                    drainedIntents to drainedCallbacks
                }
                /* Publish unless an account clear already ran (it sets
                   favoritesLoaded and drains the intents itself). A
                   login/re-auth before the load lands changes the
                   generation without clearing, and the disk list plus
                   anonymous intents must still merge in -- dropping
                   them would let the next save overwrite fav_list
                   with the optimistic partial list. */
                if (!wasLoadedBefore) {
                    var merged = if (favoritesReloadedBeforeLoad) {
                        _favorites.value
                    } else {
                        storedFavs
                    }
                    for (intent in intents) {
                        merged = if (intent.present) {
                            if (merged.any { it.id == intent.track.id }) {
                                merged
                            } else {
                                listOf(intent.track.copy(isFavorite = true)) +
                                    merged
                            }
                        } else {
                            merged.filterNot { it.id == intent.track.id }
                        }
                    }
                    merged = merged
                        .filter { it.id.isNotBlank() && it.id != "null" }
                        .distinctBy { it.id }
                    _favorites.value = merged
                    val cur = _currentTrack.value
                    if (cur != null) {
                        val isFav = merged.any { it.id == cur.id }
                        if (cur.isFavorite != isFav) {
                            val updated = cur.copy(isFavorite = isFav)
                            _currentTrack.value = updated
                            queueManager.updateCurrentTrack(updated)
                        }
                    }
                    /* Disk local-only tags were merged into the set
                       during load; persist the union now that the
                       pre-load gate is open. */
                    persistLocalOnlyFavoriteIds()
                    if (intents.isNotEmpty() || callbacks.isNotEmpty()) {
                        saveStoredFavorites(merged) {
                            callbacks.forEach { it.invoke() }
                        }
                    }
                }
                favoritesLoadGate.complete(Unit)
            }
        }
        try {
            val filter = IntentFilter().apply {
                addAction(PlaybackService.ACTION_NEXT)
                addAction(PlaybackService.ACTION_PREV)
                addAction(PlaybackService.ACTION_PLAYBACK_STALLED)
                addAction(WIDGET_FAVORITES_CHANGED)
            }
            ContextCompat.registerReceiver(
                getApplication(),
                mediaActionReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: Exception) {}
    }

    /* Logout / account switch: drop every piece of account-scoped state so
       the next user starts clean. Local, non-account data is preserved:
       user-created playlists, Watch Later and offline downloads stay.
       In-flight async work is cancelled where it has a job handle and is
       generation-guarded everywhere else, so nothing from the previous
       account can repopulate what is cleared here. */
    private fun clearAccountScopedState() {
        suggestJob?.cancel()
        searchJob?.cancel()
        genreJob?.cancel()
        browseDetailsJob?.cancel()
        commentsJob?.cancel()
        radioJob?.cancel()
        lyricsJob?.cancel()
        likedSyncJob?.cancel()
        playlistSyncJob?.cancel()
        trendingJob?.cancel()
        homeRefreshJob?.cancel()
        homeEnrichmentJob?.cancel()
        /* A playlist fetch started under the previous account must not
           start playback after this clear; bumping the generation also
           drops its result if the fetch ignores cancellation. */
        playHomeItemJob?.cancel()
        playHomeItemGeneration += 1
        queueManager.cancelSleepTimer()
        /* Drop any coalesced favorites snapshot so its trailing write
           cannot land after the prefs clear below (the generation check
           in the writer is the second line of defense). */
        favoritesPersistJob?.cancel()
        synchronized(favoritesPersistLock) {
            pendingFavoritesSave = null
            lastWrittenFavoritesRaw = null
            externalFavoritesAdded = emptyList()
            externalFavoritesRemovedIds = emptySet()
            externalFavoritesIncorporated = false
            consumedExternalPrefsRaw = null
            /* Pre-load intents/callbacks belong to the cleared
               account; dropping them and marking favorites loaded
               (disk and memory are both empty now) keeps the stale
               initial load from publishing or persisting anything,
               and lets the next account save normally. */
            pendingPreLoadFavoriteIntents.clear()
            pendingPreLoadFavoriteCallbacks.clear()
            favoritesLoaded = true
            /* Finding 59: removal under the same lock the writer holds
               across its final generation check + commit, so no
               previous-account snapshot can land after this clear. */
            runCatching {
                favPrefs.edit().remove("fav_list").remove("fav_account_fp")
                    .remove("fav_local_only_ids")
                    .remove("fav_list_corrupt_backup")
                    .remove("fav_list_corrupt_backup_2")
                    .remove("fav_local_only_ids_corrupt_backup")
                    .remove("fav_local_only_ids_corrupt_backup_2")
                    .commit()
            }
            localOnlyFavoriteIds.clear()
        }
        favoritesLoadGate.complete(Unit)
        /* Run-3 #47: record every pre-switch mediaId before the
           queue/current track/controller are cleared below, so a
           stale controller callback for any of them is ignored even
           after the new account establishes its own queue. Union
           with any still-unconfirmed blocked ids from an earlier
           switch: the controller may still hold those too. */
        blockedControllerMediaIds = (
            blockedControllerMediaIds + listOfNotNull(
                mediaController?.currentMediaItem?.mediaId,
                _currentTrack.value?.id,
                queueManager.currentTrack.value?.id
            ) + queueManager.queueState.value.map { it.id }
            ).filter { it.isNotBlank() }.toSet()
        controllerSyncBlockedForGeneration = currentAccountGeneration()
        queueManager.cancelSleepTimer()

        activeSearchEcho = null
        typingQuery = null
        lastCommentsVideoId = null
        lastLyricsLoadedForId = null
        lastRelatedLoadedForId = null
        pendingUiFetchTrack = null
        pendingUiFetchForceLyrics = false
        _suggestions.value = emptyList()
        _searchResults.value = emptyList()
        genreCache.clear()
        _genreTracks.value = emptyList()
        _genreSections.value = emptyList()
        _relatedTracks.value = emptyList()
        _activeBrowseDetails.value = null
        _trackComments.value = CommentsResult()
        _currentLyrics.value = null
        _homeSections.value = emptyList()
        _trendingTracks.value = emptyList()
        _isSearching.value = false
        _isLoadingGenre.value = false
        _isLoadingBrowseDetails.value = false
        _isLoadingComments.value = false
        _isLoadingLyrics.value = false
        _isRefreshingHome.value = false

        _favorites.value = emptyList()
        pendingLikedIds.clear()
        confirmedLikedIds.clear()

        historyStore.clearAll()
        UiStateCache.clearSnapshot(getApplication())
        playlistManager.clearSyncedPlaylists()

        /* Stop playback and drop the queue, in memory and persisted. The
           service does the same on its own auth collector in case no UI
           controller is connected here. */
        try {
            mediaController?.stop()
            mediaController?.clearMediaItems()
        } catch (_: Exception) {}
        queueManager.setQueue(emptyList())
        runCatching {
            getApplication<Application>()
                .getSharedPreferences("kuro_playback_queue", Context.MODE_PRIVATE)
                .edit().clear().commit()
        }
        _currentTrack.value = null
        _isPlaying.value = false
        _isLoadingTrack.value = false
        _playbackPosition.value = 0L
        _bufferedPosition.value = 0L
        _duration.value = 0L
        _isPlayerExpanded.value = false
        stopProgressTracking()

        clearKuroWidgetState(getApplication())

        /* Cached artwork/avatar images of the previous account. */
        runCatching {
            val imageLoader = coil.Coil.imageLoader(getApplication())
            imageLoader.memoryCache?.clear()
            viewModelScope.launch(Dispatchers.IO) {
                runCatching { imageLoader.diskCache?.clear() }
            }
        }
    }

    private fun initializeMediaController() {
        val sessionToken = SessionToken(
            getApplication(),
            ComponentName(getApplication(), PlaybackService::class.java)
        )
        controllerFuture = MediaController.Builder(getApplication(), sessionToken).buildAsync()
        controllerFuture?.addListener({
            try {
                mediaController = controllerFuture?.get()
                val hadPending = hasPendingServicePlay
                if (hadPending) {
                    hasPendingServicePlay = false
                    triggerServicePlayCurrent()
                } else {
                    syncCurrentTrackFromController()
                }
                mediaController?.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(playing: Boolean) {
                        _isPlaying.value = playing
                        syncWidgetState()
                        if (playing) {
                            releaseLoadingTrack()
                            startProgressTracking()
                        } else {
                            stopProgressTracking()
                        }
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        syncWidgetState()
                        when (playbackState) {
                            Player.STATE_BUFFERING -> {
                                _isLoadingTrack.value = true
                                mediaController?.let { ctrl ->
                                    val pos = ctrl.currentPosition.coerceAtLeast(0L)
                                    anchorPosition = pos
                                    anchorTimestamp = SystemClock.elapsedRealtime()
                                    _playbackPosition.value = pos
                                }
                            }
                            Player.STATE_READY -> {
                                queueManager.recordPlaybackSuccess()
                                releaseLoadingTrack()
                                isSeeking = false
                                mediaController?.let { controller ->
                                    val pos = controller.currentPosition.coerceAtLeast(0L)
                                    anchorPosition = pos
                                    anchorTimestamp = SystemClock.elapsedRealtime()
                                    lastGroundTruthSync = anchorTimestamp
                                    _playbackPosition.value = pos
                                    val d = controller.duration
                                    if (d > 0) {
                                        _duration.value = d
                                        val currentLrc = _currentLyrics.value
                                        val currentTrk = _currentTrack.value
                                        if (currentTrk != null && settingsManager.lyricsFetchEnabled.value && (currentLrc == null || !currentLrc.isSynced)) {
                                            val realDurSec = d / 1000L
                                            if (realDurSec > 0 && realDurSec != currentTrk.durationSeconds && !appInForeground) {
                                                /* Defer the resync refetch; force
                                                   flag bypasses the loaded guard
                                                   on the foreground flush. */
                                                pendingUiFetchTrack = currentTrk
                                                pendingUiFetchForceLyrics = true
                                            } else if (realDurSec > 0 && realDurSec != currentTrk.durationSeconds) {
                                                lyricsJob?.cancel()
                                                lyricsJob = viewModelScope.launch(Dispatchers.IO) {
                                                    try {
                                                        _isLoadingLyrics.value = true
                                                        val refreshed = lyricsRepository.getLyrics(
                                                            trackId = currentTrk.id,
                                                            title = currentTrk.title,
                                                            artist = currentTrk.artist,
                                                            durationSeconds = realDurSec,
                                                            autoTranslate = settingsManager.autoTranslate.value
                                                        )
                                                        if (refreshed != null && refreshed.isSynced && _currentTrack.value?.id == currentTrk.id) {
                                                            _currentLyrics.value = refreshed
                                                        }
                                                    } catch (e: Exception) {
                                                        Log.e("KuroVM", "Lyrics duration resync error: ${e.message}")
                                                    } finally {
                                                        _isLoadingLyrics.value = false
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Player.STATE_ENDED -> {
                                /* Sleep end-of-track is consumed only
                                   by the service; a second consumer
                                   here raced it and could let the
                                   service advance past the timer. */
                                releaseLoadingTrack()
                            }
                            Player.STATE_IDLE -> {
                                releaseLoadingTrack()
                            }
                        }
                    }

                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo,
                        reason: Int
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                            isSeeking = false
                            mediaController?.let { ctrl ->
                                val pos = ctrl.currentPosition.coerceAtLeast(0L)
                                anchorPosition = pos
                                val now = SystemClock.elapsedRealtime()
                                anchorTimestamp = now
                                lastGroundTruthSync = now
                                _playbackPosition.value = pos
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        Log.e("KuroMusicViewModel", "Observed player error: ${error.message}", error)
                        releaseLoadingTrack()
                        _isPlaying.value = false
                    }

                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        val incomingId = mediaItem?.mediaId
                        val isMetadataRefreshForSameTrack = !incomingId.isNullOrBlank() &&
                            incomingId == _currentTrack.value?.id &&
                            reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
                        if (!isMetadataRefreshForSameTrack) {
                            anchorPosition = 0L
                            val now = SystemClock.elapsedRealtime()
                            anchorTimestamp = now
                            lastGroundTruthSync = now
                            _playbackPosition.value = 0L
                        }
                        syncCurrentTrackFromController()
                        syncWidgetState()
                    }
                })
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, MoreExecutors.directExecutor())
    }

    private fun syncCurrentTrackFromController() {
        val controller = mediaController ?: return
        val item = controller.currentMediaItem ?: return
        /* Finding 60 / run-3 #47: after a logout/account switch the
           controller can still hold the previous account's item
           until the service's own auth collector clears the player.
           A recorded pre-switch mediaId must not become the current
           track, join the queue, or trigger lyrics/radio -- even
           after the new account queues something else; only a
           confirmed current-session item lifts the block (see
           shouldIgnoreControllerItem). Login from anonymous and
           same-account re-auth never set the guard, so their queue
           keeps syncing as before. */
        if (shouldIgnoreControllerItem(item.mediaId)) return
        val metadata = item.mediaMetadata
        val favorite = _favorites.value.any { it.id == item.mediaId }
        val existing = _currentTrack.value

        if (existing != null && existing.id == item.mediaId) {
            if (existing.isFavorite != favorite) {
                val updated = existing.copy(isFavorite = favorite)
                _currentTrack.value = updated
                queueManager.updateCurrentTrack(updated)
            }
            return
        }
        if (item.mediaId.isBlank() && metadata.title.isNullOrBlank()) return

        val resolved = Track(
            id = item.mediaId,
            /* Never localConfiguration.uri (signed stream URL): this
               track can be persisted into fav_list on favorite. Watch
               URL from the mediaId when the extra is absent. */
            url = sanitizedPersistedTrackUrl(
                metadata.extras?.getString(WIDGET_SOURCE_URL_KEY)
                    ?.takeIf { it.isNotBlank() },
                item.mediaId
            ),
            title = metadata.title?.toString().orEmpty(),
            artist = metadata.artist?.toString().orEmpty(),
            thumbnailUrl = metadata.artworkUri?.toString().orEmpty(),
            durationSeconds = controller.duration.takeIf { it > 0 }?.div(1000L) ?: 0L,
            isFavorite = favorite
        )
        _currentTrack.value = resolved
        if (queueManager.queueState.value.isEmpty()) {
            queueManager.playTrack(resolved, listOf(resolved))
        } else {
            queueManager.updateCurrentTrack(resolved)
        }
        triggerLyricsAndRadioForTrack(resolved)
        _isPlaying.value = controller.isPlaying
        _duration.value = when {
            controller.duration > 0 -> controller.duration
            resolved.durationSeconds > 0 -> resolved.durationSeconds * 1000L
            else -> 0L
        }
        _playbackPosition.value = controller.currentPosition.coerceAtLeast(0)
        anchorPosition = _playbackPosition.value
        val now = SystemClock.elapsedRealtime()
        anchorTimestamp = now
        lastGroundTruthSync = now
        if (controller.isPlaying) startProgressTracking()
    }

    private var anchorPosition = 0L
    private var anchorTimestamp = 0L
    private var lastGroundTruthSync = 0L
    private var isSeeking = false
    private var lastSeekTimestamp = 0L

    private fun startProgressTracking() {
        progressJob?.cancel()
        val controller = mediaController
        val initialPos = controller?.currentPosition?.coerceAtLeast(0L) ?: _playbackPosition.value
        anchorPosition = initialPos
        anchorTimestamp = SystemClock.elapsedRealtime()
        lastGroundTruthSync = anchorTimestamp
        _playbackPosition.value = initialPos

        progressJob = viewModelScope.launch {
            while (true) {
                val now = SystemClock.elapsedRealtime()

                if (isSeeking && (now - lastSeekTimestamp >= 1200L)) {
                    isSeeking = false
                }

                if (!isSeeking && (now - lastGroundTruthSync >= 500L)) {
                    mediaController?.let { ctrl ->
                        val actualPos = ctrl.currentPosition.coerceAtLeast(0L)
                        _bufferedPosition.value = ctrl.bufferedPosition.coerceAtLeast(0L)
                        val realDuration = ctrl.duration
                        if (realDuration > 0) {
                            _duration.value = realDuration
                        }
                        anchorPosition = actualPos
                        anchorTimestamp = now
                        lastGroundTruthSync = now
                    }
                }

                if (!isSeeking) {
                    val ctrl = mediaController
                    val isBuffering = ctrl?.playbackState == Player.STATE_BUFFERING || _isLoadingTrack.value
                    val isPlayingNow = _isPlaying.value && (ctrl?.isPlaying == true) && !isBuffering

                    val pos = if (isPlayingNow) {
                        val elapsed = now - anchorTimestamp
                        val dur = _duration.value
                        val calcPos = if (dur > 0) (anchorPosition + elapsed).coerceAtMost(dur)
                        else anchorPosition + elapsed

                        val currentPos = _playbackPosition.value
                        if (currentPos > 0 && calcPos < currentPos) {
                            currentPos
                        } else {
                            calcPos
                        }
                    } else {
                        if (isBuffering) {
                            anchorTimestamp = now
                        }
                        anchorPosition
                    }
                    _playbackPosition.value = pos.coerceAtLeast(0L)
                }

                /* No periodic widget sync here (efficiency #1): the
                   PlaybackService ticker sends per-second partial
                   progress updates, and syncWidgetState() still runs on
                   play/pause/state/track-change callbacks. */

                /* Collapsed player polls at 1s (only the progress-bar leaf reads the*/
                /* State); expanded keeps 250ms for scrubber + live lyrics smoothness.*/
                delay(if (_isPlayerExpanded.value) 250L else 1000L)
            }
        }
    }

    private fun stopProgressTracking() {
        progressJob?.cancel()
        mediaController?.let { ctrl ->
            val pos = ctrl.currentPosition.coerceAtLeast(0L)
            anchorPosition = pos
            anchorTimestamp = SystemClock.elapsedRealtime()
            _playbackPosition.value = pos
        }
    }

    private var homeRefreshCycle = 0
    private var trendingJob: Job? = null
    private var homeRefreshJob: Job? = null
    private var homeEnrichmentJob: Job? = null
    /* Every Home load/refresh gets a generation. Late responses from older
       requests are ignored so they cannot replace the currently visible feed. */
    @Volatile
    private var homeLoadGeneration = 0L
    private var lastHomeLoadedAtMs: Long = 0L

    /* Deterministic-but-unique shuffle seed for one home refresh. It is built*/
    /* once per refresh in the VM (never inside a composable), so the grid*/
    /* stays stable across recompositions yet differs on every refresh.*/
    private fun buildHomeRefreshToken(): Long {
        homeRefreshCycle = (homeRefreshCycle + 1) % 1_000_000
        return (homeRefreshCycle.toLong() * 1_000_003L) xor
            (System.currentTimeMillis() and 0x7FFFFFFFL)
    }

    private fun <T> rotateListBy(items: List<T>, offset: Int): List<T> {
        if (items.size <= 1) return items
        val shift = ((offset % items.size) + items.size) % items.size
        if (shift == 0) return items
        return items.drop(shift) + items.take(shift)
    }

    private fun selectRotatingHomeSeed(fallbackPool: List<Track>): Track? {
        val candidates = ArrayList<Track>()
        val seen = HashSet<String>()
        for (t in (recentlyPlayed.value.take(10) + _favorites.value.take(12) + fallbackPool.take(12))) {
            if (!t.isCollection && !t.isArtistProfile && t.id.isNotBlank() && seen.add(t.id)) {
                candidates.add(t)
            }
        }
        if (candidates.isEmpty()) return null
        return candidates[homeRefreshCycle % candidates.size]
    }

    private fun personalizeHomeShelves(
        shelves: List<HomeSection>,
        rotateTop: Boolean,
        freshQuickPickTracks: List<Track> = emptyList(),
        seedTrack: Track? = null,
        refreshToken: Long = 0L
    ): List<HomeSection> {
        if (shelves.isEmpty() && freshQuickPickTracks.isEmpty()) return shelves
        val cycle = homeRefreshCycle
        val recents = recentlyPlayed.value
        val favs = _favorites.value
        val activeNow = _currentTrack.value

        val dedupedServer = shelves.distinctBy { it.title.trim().lowercase() }
        val allServerSongs = dedupedServer.flatMap { it.tracks }
            .filter { !it.isCollection && !it.isArtistProfile && it.id.isNotBlank() }
            .distinctBy { it.id }
        val allServerCollections = dedupedServer.flatMap { it.tracks }
            .filter { (it.isCollection || it.isArtistProfile) && it.id.isNotBlank() }
            .distinctBy { it.id }

        /* 1. Dynamic Speed Dial (3x3 Multi-Page Grid, up to 27 items / 3 pages) */
        val serverSpeedDial = dedupedServer.firstOrNull {
            it.layoutType == com.ayashii.kuro.data.model.HomeSectionType.SPEED_DIAL ||
                "speed dial" in it.title.lowercase()
        }
        /* Server shelf order is authoritative: YTM itself swaps the dial*/
        /* contents on every feed refresh, so whatever the server sends is the*/
        /* freshest page. Local signals only top the pool up when the shelf is*/
        /* missing or too small to fill three pages of nine tiles.*/
        val speedSeen = HashSet<String>()
        val serverSpeedOrdered = ArrayList<Track>()
        for (item in serverSpeedDial?.tracks.orEmpty()) {
            if (item.id.isNotBlank() && speedSeen.add(item.id) &&
                serverSpeedOrdered.size < SPEED_DIAL_SLOTS
            ) {
                serverSpeedOrdered.add(item)
            }
        }
        val speedFallback = ArrayList<Track>()
        if (serverSpeedOrdered.size < SPEED_DIAL_SLOTS) {
            val missingSlots = SPEED_DIAL_SLOTS - serverSpeedOrdered.size
            for (item in (listOfNotNull(activeNow) + recents + favs +
                allServerCollections.take(9) + allServerSongs.take(18))) {
                if (item.id.isNotBlank() && speedSeen.add(item.id)) {
                    speedFallback.add(item)
                    if (speedFallback.size >= missingSlots) break
                }
            }
        }
        /* One Random seeded from the refresh token drives every speed-dial*/
        /* decision for this build. It is created once here (never inside a*/
        /* composable), so recomposition reuses the same order while the next*/
        /* pull-to-refresh gets a different token and therefore a new layout.*/
        val speedSeed = refreshToken
        val speedRotate = speedSeed != 0L
        val speedRandom = kotlin.random.Random(speedSeed)
        if (speedRotate && speedFallback.size > 1) {
            speedFallback.shuffle(speedRandom)
        }
        /* No pinned anchor any more: the currently playing track and recents*/
        /* are ordinary pool members (the grid still badges the playing tile).*/
        val speedPool = serverSpeedOrdered + speedFallback
        /* The whole pool is rotated by one seeded offset per refresh. A cyclic*/
        /* shift keeps the server's own relative ordering intact while moving a*/
        /* different slice into the first page on every pull-to-refresh.*/
        val rotatedSpeedPool = if (speedRotate && speedPool.size > 1) {
            rotateListBy(speedPool, speedRandom.nextInt(speedPool.size))
        } else speedPool
        val finalSpeedDialTracks = rotatedSpeedPool
            .distinctBy { it.id }
            .take(SPEED_DIAL_SLOTS)
        val speedDialSection = if (finalSpeedDialTracks.size >= 6) {
            val accountName = authState.value?.name?.takeIf { it.isNotBlank() }
            HomeSection(
                title = serverSpeedDial?.title ?: "Speed dial",
                subtitle = serverSpeedDial?.subtitle?.takeIf { it.isNotBlank() }
                    ?: accountName?.uppercase().orEmpty(),
                tracks = finalSpeedDialTracks,
                layoutType = com.ayashii.kuro.data.model.HomeSectionType.SPEED_DIAL,
                headerAvatarUrl = authState.value?.avatarUrl?.takeIf { it.isNotBlank() }
            )
        } else null

        /* 2. Dynamic Quick Picks (Re-seeded via Automix Radio + Rotated Server Songs) */
        val serverQuickPicks = dedupedServer.firstOrNull {
            "quick picks" in it.title.lowercase() ||
                "pilihan cepat" in it.title.lowercase() ||
                it.layoutType == com.ayashii.kuro.data.model.HomeSectionType.COMPACT_COLUMNS
        }
        val rotatedServerQp = rotateListBy(
            serverQuickPicks?.tracks?.filter { !it.isCollection && !it.isArtistProfile }.orEmpty(),
            cycle * 4
        )
        val mergedQuickPicks = ArrayList<Track>()
        val qpSeen = HashSet<String>()
        val interleavedQp = ArrayList<Track>()
        val maxQpLen = maxOf(freshQuickPickTracks.size, rotatedServerQp.size)
        for (i in 0 until maxQpLen) {
            if (i < freshQuickPickTracks.size) interleavedQp.add(freshQuickPickTracks[i])
            if (i < rotatedServerQp.size) interleavedQp.add(rotatedServerQp[i])
        }
        for (t in (interleavedQp + rotateListBy(allServerSongs, cycle * 5))) {
            if (t.id.isNotBlank() && qpSeen.add(t.id)) {
                mergedQuickPicks.add(t)
                if (mergedQuickPicks.size >= 20) break
            }
        }
        val qpStrapline = if (seedTrack != null && (cycle % 2 == 1 || freshQuickPickTracks.isNotEmpty())) {
            "START RADIO BASED ON ${seedTrack.title.uppercase()}"
        } else {
            "START RADIO FROM A SONG"
        }
        val quickPicksSection = if (mergedQuickPicks.isNotEmpty()) {
            HomeSection(
                title = serverQuickPicks?.title ?: "Quick picks",
                subtitle = qpStrapline,
                tracks = mergedQuickPicks,
                layoutType = com.ayashii.kuro.data.model.HomeSectionType.COMPACT_COLUMNS
            )
        } else null

        /* 3. Dynamic Listen Again Shelf */
        val serverListenAgain = dedupedServer.firstOrNull {
            "listen again" in it.title.lowercase() || "dengarkan lagi" in it.title.lowercase()
        }
        val listenAgainPool = (rotateListBy(recents, cycle * 2) +
            serverListenAgain?.tracks.orEmpty() +
            rotateListBy(favs, cycle * 3))
            .distinctBy { it.id }
            .take(14)
        val listenAgainSection = if (listenAgainPool.size >= 4) {
            HomeSection(
                title = serverListenAgain?.title ?: "Listen again",
                subtitle = serverListenAgain?.subtitle?.takeIf { it.isNotBlank() } ?: "FROM YOUR RECENT SESSIONS",
                tracks = listenAgainPool,
                layoutType = com.ayashii.kuro.data.model.HomeSectionType.SQUARE_CAROUSEL
            )
        } else null

        /* 4. Dynamic Forgotten Favorites Shelf */
        val recentTopIds = recents.take(3).mapTo(HashSet()) { it.id }
        val serverForgotten = dedupedServer.firstOrNull {
            "forgotten" in it.title.lowercase()
        }
        val forgottenPool = (rotateListBy(favs.filterNot { it.id in recentTopIds }, cycle * 3) +
            rotateListBy(recents.drop(4), cycle * 2) +
            serverForgotten?.tracks.orEmpty())
            .distinctBy { it.id }
            .take(12)
        val forgottenSection = if (forgottenPool.size >= 4) {
            HomeSection(
                title = serverForgotten?.title ?: "Forgotten favorites",
                subtitle = "REDISCOVER YOUR SOUND",
                tracks = forgottenPool,
                layoutType = com.ayashii.kuro.data.model.HomeSectionType.WIDE_CARDS
            )
        } else null

        /* 5. Dynamic Similar To [Artist] Shelf */
        val artistSourceTracks = (recents + favs + allServerSongs)
            .filter {
                val clean = it.artist.substringBefore("•").substringBefore(",").trim()
                clean.length >= 2 && !clean.equals("Unknown Artist", ignoreCase = true)
            }
        val distinctArtists = artistSourceTracks
            .groupBy { it.artist.substringBefore("•").substringBefore(",").trim() }
            .entries
            .filter { it.key.isNotBlank() }
            .toList()
        val dynamicSimilarSection = if (distinctArtists.isNotEmpty()) {
            val chosenEntry = distinctArtists[cycle % distinctArtists.size]
            val artistName = chosenEntry.key
            val artistTracks = chosenEntry.value
            val avatarThumb = artistTracks.firstOrNull { it.thumbnailUrl.isNotBlank() }?.thumbnailUrl
            val relatedForArtist = (artistTracks +
                freshQuickPickTracks.filter { it.artist.contains(artistName, ignoreCase = true) } +
                rotateListBy(freshQuickPickTracks.ifEmpty { allServerSongs }, cycle * 3))
                .distinctBy { it.id }
                .take(12)
            if (relatedForArtist.size >= 4) {
                HomeSection(
                    title = artistName,
                    subtitle = "SIMILAR TO",
                    tracks = relatedForArtist,
                    layoutType = com.ayashii.kuro.data.model.HomeSectionType.SIMILAR_TO,
                    headerAvatarUrl = avatarThumb
                )
            } else null
        } else null

        /* 6. Dynamic Time-of-Day Vibe Shelf */
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        val (timeTitle, timeSub) = when (hour) {
            in 5..11 -> "Morning energize" to "FRESH START FOR TODAY"
            in 12..16 -> "Afternoon focus" to "MIDDAY FLOW"
            in 17..21 -> "Evening feel good" to "UNWIND & VIBE"
            else -> "Late night chill" to "AFTER HOURS SESSIONS"
        }
        val timeTracks = rotateListBy(
            (allServerSongs + freshQuickPickTracks + favs).distinctBy { it.id },
            cycle * 7 + 3
        ).take(12)
        val timeSection = if (timeTracks.size >= 5) {
            HomeSection(
                title = timeTitle,
                subtitle = timeSub,
                tracks = timeTracks,
                layoutType = com.ayashii.kuro.data.model.HomeSectionType.SQUARE_CAROUSEL
            )
        } else null

        /* 7. Remaining Server Shelves (Rotated & Internal Tracks Shifted on Refresh) */
        val consumedTitles = setOfNotNull(
            serverSpeedDial?.title?.lowercase(),
            serverQuickPicks?.title?.lowercase(),
            serverListenAgain?.title?.lowercase(),
            serverForgotten?.title?.lowercase()
        )
        val remainingServerShelves = dedupedServer
            .filterNot { it.title.trim().lowercase() in consumedTitles }
            .mapIndexed { idx, sec ->
                if (rotateTop && sec.tracks.size > 3) {
                    sec.copy(tracks = rotateListBy(sec.tracks, cycle * 2 + idx + 1))
                } else {
                    sec
                }
            }

        /* 8. Assemble Dynamic Living Feed (stable shelf order, rotation only inside shelves) */
        val assembled = ArrayList<HomeSection>()
        if (speedDialSection != null) assembled.add(speedDialSection)
        if (quickPicksSection != null) assembled.add(quickPicksSection)

        val midDynamicPool = listOfNotNull(
            listenAgainSection,
            dynamicSimilarSection,
            timeSection,
            forgottenSection
        )

        val maxLen = maxOf(midDynamicPool.size, remainingServerShelves.size)
        for (i in 0 until maxLen) {
            if (i < midDynamicPool.size) assembled.add(midDynamicPool[i])
            if (i < remainingServerShelves.size) assembled.add(remainingServerShelves[i])
        }

        return assembled.distinctBy { "${it.layoutType}_${it.title.trim().lowercase()}" }
    }

    fun refreshHome() {
        if (_isRefreshingHome.value) return
        /* Pull-to-refresh is the user's explicit freshness signal:
           cached genre/mood chip results go too, so the next chip
           tap re-derives its result instead of serving the
           pre-refresh entry (repository caches keep their own TTL). */
        genreCache.clear()
        homeLoadGeneration += 1
        val generation = homeLoadGeneration
        val accountGeneration = currentAccountGeneration()
        trendingJob?.cancel()
        homeEnrichmentJob?.cancel()
        homeRefreshJob?.cancel()
        _isRefreshingHome.value = true
        homeRefreshJob = viewModelScope.launch {
            try {
                val token = buildHomeRefreshToken()
                /* Pull-to-refresh is the one path that skips the
                   explore rails; a forced loadTrending (account /
                   language change) bypasses the cache but still
                   fetches them. */
                val ytmShelves = repository.getHomeShelves(
                    forceRefresh = true,
                    skipExplore = true
                )
                if (generation != homeLoadGeneration ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch

                val baseSongs = ytmShelves.flatMap { it.tracks }
                val seed = selectRotatingHomeSeed(baseSongs)
                val tuners = listOf("AUTOMIX_SETTING_NORMAL", "AUTOMIX_SETTING_DISCOVER", "AUTOMIX_SETTING_FAMILIAR")
                val tuner = tuners[homeRefreshCycle % tuners.size]
                val freshRadio = if (seed != null) {
                    /* Radio only feeds Quick Picks enrichment; a pull-to-refresh*/
                    /* may reuse the 30 min radio cache instead of firing another*/
                    /* /next request on every swipe.*/
                    repository.getRadioTracks(seed.id, tunerSetting = tuner, forceRefresh = false)
                } else emptyList()
                if (generation != homeLoadGeneration ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch

                if (ytmShelves.isNotEmpty() || freshRadio.isNotEmpty()) {
                    /* Personalize + flatten off the main thread, like
                       loadTrending already does: the shelf assembly
                       walks every track several times and used to run
                       on Main during pull-to-refresh. */
                    val (personalized, personalizedTracks) =
                        withContext(Dispatchers.Default) {
                            val assembled = personalizeHomeShelves(
                                shelves = ytmShelves,
                                rotateTop = true,
                                freshQuickPickTracks = freshRadio,
                                seedTrack = seed,
                                refreshToken = token
                            )
                            assembled to assembled.flatMap { it.tracks }
                                .distinctBy { it.id }
                        }
                    if (generation == homeLoadGeneration &&
                        isCurrentAccountGeneration(accountGeneration)
                    ) {
                        _homeSections.value = personalized
                        _trendingTracks.value = personalizedTracks
                    }
                } else {
                    val fallback = repository.getTrendingTracks()
                    if (generation == homeLoadGeneration &&
                        isCurrentAccountGeneration(accountGeneration) && fallback.isNotEmpty()
                    ) {
                        _trendingTracks.value = fallback
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (generation == homeLoadGeneration) {
                    _isRefreshingHome.value = false
                }
            }
        }
    }

    fun loadTrending(force: Boolean = false) {
        if (!force && trendingJob?.isActive == true) return
        homeLoadGeneration += 1
        val generation = homeLoadGeneration
        val accountGeneration = currentAccountGeneration()
        homeRefreshJob?.cancel()
        homeEnrichmentJob?.cancel()
        _isRefreshingHome.value = false
        trendingJob?.cancel()
        trendingJob = viewModelScope.launch {
            _isLoadingTrending.value = true
            try {
                /* force must reach the repository cache too, not just
                   replace a running job: an account/language change
                   reload otherwise re-serves the cached shelves. */
                val ytmShelves = repository.getHomeShelves(forceRefresh = force)
                if (generation != homeLoadGeneration ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch

                val baseSongs = ytmShelves.flatMap { it.tracks }
                val seed = selectRotatingHomeSeed(baseSongs)
                val initialPersonalized = withContext(Dispatchers.Default) {
                    personalizeHomeShelves(
                        shelves = ytmShelves,
                        rotateTop = false,
                        freshQuickPickTracks = emptyList(),
                        seedTrack = seed
                    )
                }
                if (generation != homeLoadGeneration ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch
                if (initialPersonalized.isNotEmpty()) {
                    _homeSections.value = initialPersonalized
                }
                val tracks = if (initialPersonalized.isNotEmpty()) {
                    initialPersonalized.flatMap { it.tracks }.distinctBy { it.id }
                } else {
                    repository.getTrendingTracks()
                }
                if (generation != homeLoadGeneration ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch
                if (tracks.isNotEmpty()) {
                    _trendingTracks.value = tracks
                }
                lastHomeLoadedAtMs = System.currentTimeMillis()

                if (seed != null) {
                    val tuners = listOf("AUTOMIX_SETTING_NORMAL", "AUTOMIX_SETTING_DISCOVER", "AUTOMIX_SETTING_FAMILIAR")
                    val tuner = tuners[homeRefreshCycle % tuners.size]
                    /* Enrichment is deliberately independent of the initial
                       load. It may update the feed only while its generation
                       is still current; a newer load cancels it. */
                    homeEnrichmentJob = viewModelScope.launch(Dispatchers.IO) {
                        try {
                            val freshRadio = repository.getRadioTracks(
                                seed.id,
                                tunerSetting = tuner,
                                forceRefresh = false
                            )
                            if (freshRadio.isNotEmpty() && generation == homeLoadGeneration &&
                                isCurrentAccountGeneration(accountGeneration)
                            ) {
                                val enriched = withContext(Dispatchers.Default) {
                                    personalizeHomeShelves(
                                        shelves = ytmShelves,
                                        rotateTop = false,
                                        freshQuickPickTracks = freshRadio,
                                        seedTrack = seed
                                    )
                                }
                                if (generation == homeLoadGeneration &&
                                    isCurrentAccountGeneration(accountGeneration)
                                ) {
                                    _homeSections.value = enriched
                                    _trendingTracks.value = enriched.flatMap { it.tracks }.distinctBy { it.id }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.d("KuroVM", "Home radio enrichment: ${e.message}")
                        }
                    }
                }

                viewModelScope.launch(Dispatchers.IO) {
                    delay(2000)
                    if (generation != homeLoadGeneration ||
                        !isCurrentAccountGeneration(accountGeneration)
                    ) return@launch
                    tracks.firstOrNull { it.browseId == null && it.playlistId == null }?.let {
                        repository.getAudioStreamUrl(it.url, settingsManager.audioQuality.value)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (generation == homeLoadGeneration) {
                    _isLoadingTrending.value = false
                }
            }
        }
    }

    private var activeSearchEcho: String? = null

    /* Typing state for the search settle gate: the last query that came
       from keystrokes (loadSuggestions) and when. */
    private var typingQuery: String? = null
    private var lastTypedAtMs = 0L

    /* Typing only fetches suggestions (efficiency #3). Previously every
       typing pause also fired the full search (3 parallel /search POSTs)
       360 ms later, so one query cost 4 requests per pause. The full
       search now runs on submit / suggestion tap / filter chip
       (search/searchWithFilter). Cancelling searchJob here also cancels
       the in-flight OkHttp Calls now that the repository binds them to
       the coroutine. */
    fun loadSuggestions(query: String) {
        suggestJob?.cancel()
        searchJob?.cancel()
        if (query.isBlank()) {
            activeSearchEcho = null
            typingQuery = null
            _suggestions.value = emptyList()
            _searchResults.value = emptyList()
            _isSearching.value = false
            return
        }
        typingQuery = query
        lastTypedAtMs = SystemClock.elapsedRealtime()
        activeSearchEcho = query
        /* Clear the previous query's results so stale songs never linger
           under the new query; suggestions replace them while typing. */
        _searchResults.value = emptyList()
        _isSearching.value = false
        val accountGeneration = currentAccountGeneration()
        suggestJob = viewModelScope.launch {
            delay(180)
            val list = repository.getSuggestions(query)
            /* Suggestions can contain the previous account's search history;
               never publish them after a switch, even for the same query. */
            if (activeSearchEcho == query && isCurrentAccountGeneration(accountGeneration)) {
                _suggestions.value = list
            }
        }
    }

    /* How long a full search for [query] must still wait before it may
       start. Only the search screen's AUTOMATIC filtered follow-up
       (searchWithFilter(userInitiated = false), fired ~360 ms after
       the last keystroke when a non-"All" filter is selected) is
       gated: it waits until typing has been quiet for
       SEARCH_TYPING_SETTLE_MS and is cancelled outright by the next
       keystroke via loadSuggestions. Every explicit action — submit,
       filter-chip tap, suggestion tap, voice, category/recent tap —
       passes userInitiated = true (the default) and starts
       immediately, even a fast submit right after typing. The old
       timing heuristic could not tell a fast deliberate submit from
       the automatic follow-up and delayed both. */
    private fun searchSettleDelayMs(query: String, userInitiated: Boolean): Long {
        if (userInitiated) return 0L
        if (query != typingQuery) return 0L
        val sinceTypedMs = SystemClock.elapsedRealtime() - lastTypedAtMs
        return (SEARCH_TYPING_SETTLE_MS - sinceTypedMs).coerceAtLeast(0L)
    }

    fun search(query: String, userInitiated: Boolean = true) {
        suggestJob?.cancel()
        searchJob?.cancel()
        if (query.isBlank()) {
            activeSearchEcho = null
            typingQuery = null
            _suggestions.value = emptyList()
            _searchResults.value = emptyList()
            _isSearching.value = false
            return
        }
        activeSearchEcho = query
        if (userInitiated) typingQuery = null
        val accountGeneration = currentAccountGeneration()
        val settleDelayMs = searchSettleDelayMs(query, userInitiated)
        /* A deferred automatic follow-up keeps the suggestions on screen
           until the fetch actually starts; a deliberate submit clears
           them right away. */
        if (settleDelayMs == 0L) _suggestions.value = emptyList()
        searchJob = viewModelScope.launch {
            try {
                if (settleDelayMs > 0L) {
                    delay(settleDelayMs)
                    _suggestions.value = emptyList()
                }
                _isSearching.value = true
                val results = repository.searchTracks(query)
                if (activeSearchEcho != query ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch
                _searchResults.value = results

                launch(Dispatchers.IO) {
                    delay(1500)
                    if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                    results.take(2).forEach {
                        repository.getAudioStreamUrl(it.url, settingsManager.audioQuality.value)
                    }
                }
            } finally {
                if (activeSearchEcho == query &&
                    isCurrentAccountGeneration(accountGeneration)
                ) {
                    _isSearching.value = false
                }
            }
        }
    }

    fun searchWithFilter(
        query: String,
        filterType: String,
        userInitiated: Boolean = true
    ) {
        suggestJob?.cancel()
        searchJob?.cancel()
        if (query.isBlank()) {
            activeSearchEcho = null
            typingQuery = null
            _suggestions.value = emptyList()
            _searchResults.value = emptyList()
            _isSearching.value = false
            return
        }
        activeSearchEcho = query
        if (userInitiated) typingQuery = null
        val accountGeneration = currentAccountGeneration()
        val settleDelayMs = searchSettleDelayMs(query, userInitiated)
        if (settleDelayMs == 0L) _suggestions.value = emptyList()
        searchJob = viewModelScope.launch {
            try {
                if (settleDelayMs > 0L) {
                    delay(settleDelayMs)
                    _suggestions.value = emptyList()
                }
                _isSearching.value = true
                val results = if (filterType == "All") {
                    repository.searchTracks(query)
                } else {
                    repository.searchByCategoryFilter(query, filterType)
                }
                if (activeSearchEcho != query ||
                    !isCurrentAccountGeneration(accountGeneration)
                ) return@launch
                _searchResults.value = results
            } finally {
                if (activeSearchEcho == query &&
                    isCurrentAccountGeneration(accountGeneration)
                ) {
                    _isSearching.value = false
                }
            }
        }
    }

    fun loadGenreTracks(genre: String) {
        genreJob?.cancel()
        if (genre.isBlank() || genre == "Semua") {
            _genreTracks.value = emptyList()
            _genreSections.value = emptyList()
            _isLoadingGenre.value = false
            return
        }
        val accountGeneration = currentAccountGeneration()
        val cacheKey = genreCacheKey(genre, accountGeneration)
        genreCache[cacheKey]?.let { entry ->
            if (System.currentTimeMillis() - entry.storedAtMs <
                GENRE_CACHE_TTL_MS
            ) {
                /* Fresh chip result: publish synchronously, no clear
                   flash, no loading state, no fetch. */
                _genreSections.value = entry.sections
                _genreTracks.value = entry.tracks
                _isLoadingGenre.value = false
                return
            }
            genreCache.remove(cacheKey)
        }
        /* Clear the previous genre/mood results up front so switching moods never*/
        /* shows stale tracks under the new header while the fetch is in flight.*/
        _genreTracks.value = emptyList()
        _genreSections.value = emptyList()
        _isLoadingGenre.value = true
        genreJob = viewModelScope.launch {
            _isLoadingGenre.value = true
            try {
                if (genre.startsWith("FEmusic_")) {
                    val exploreShelves = repository.getExploreShelves(genre)
                    if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                    val (sections, flat) = genreShelvesResult(exploreShelves)
                    if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                    _genreSections.value = sections
                    _genreTracks.value = flat
                    putGenreCache(cacheKey, sections, flat)
                    return@launch
                }

                val discoveredChips = repository.getDiscoveredMoodChips()
                val matchedToken = discoveredChips.entries.firstOrNull { (k, _) ->
                    k.equals(genre, ignoreCase = true) || k.contains(genre, ignoreCase = true) || genre.contains(k, ignoreCase = true)
                }?.value

                if (!matchedToken.isNullOrBlank()) {
                    val moodShelves = repository.getHomeShelves(forceRefresh = true, filterParams = matchedToken)
                    if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                    if (moodShelves.isNotEmpty()) {
                        val (sections, flat) = genreShelvesResult(moodShelves)
                        if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                        _genreSections.value = sections
                        _genreTracks.value = flat
                        putGenreCache(cacheKey, sections, flat)
                        return@launch
                    }
                }

                _genreSections.value = emptyList()
                val results = repository.searchTracks("$genre music")
                val seed = results.firstOrNull()
                val ytmRadio = if (seed != null) {
                    repository.getRadioTracks(seed.id)
                } else {
                    emptyList()
                }
                if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                /* The quadratic dedup with per-track JNI key
                   normalization runs on Default, not Main. */
                val combined = withContext(Dispatchers.Default) {
                    val deduped = ArrayList<Track>(results.size + ytmRadio.size)
                    /* Precomputed dedup keys (efficiency #7): normalize once
                       per track instead of 4 JNI title cleans per comparison. */
                    val combinedTitleKeys = ArrayList<String>()
                    val combinedArtistKeys = ArrayList<String>()
                    for (t in (results.take(5) + ytmRadio + results.drop(5))) {
                        val titleKey = com.ayashii.kuro.data.native.KuroNativeCore
                            .normalizeSongTitleKey(t.title)
                        val artistKey = com.ayashii.kuro.data.native.KuroNativeCore
                            .normalizeSongTitleKey(t.artist)
                        var duplicate = false
                        for (keptIdx in deduped.indices) {
                            if (com.ayashii.kuro.data.native.KuroNativeCore.isDuplicateOrVariantTrack(
                                    t.id, titleKey, artistKey,
                                    deduped[keptIdx].id,
                                    combinedTitleKeys[keptIdx], combinedArtistKeys[keptIdx]
                                )
                            ) {
                                duplicate = true
                                break
                            }
                        }
                        if (!duplicate) {
                            deduped.add(t)
                            combinedTitleKeys.add(titleKey)
                            combinedArtistKeys.add(artistKey)
                        }
                    }
                    deduped
                }
                if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                _genreTracks.value = combined
                putGenreCache(cacheKey, emptyList(), combined)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("KuroMusicViewModel", "Load genre tracks error: ${e.message}")
                _genreTracks.value = emptyList()
                _genreSections.value = emptyList()
            } finally {
                if (genreJob === coroutineContext[Job]) {
                    _isLoadingGenre.value = false
                }
            }
        }
    }

    fun openBrowseItemDetails(item: Track) {
        browseDetailsJob?.cancel()
        val accountGeneration = currentAccountGeneration()
        browseDetailsJob = viewModelScope.launch {
            _isLoadingBrowseDetails.value = true
            _activeBrowseDetails.value = PlaylistBrowseDetails(
                title = item.title,
                subtitle = item.artist,
                thumbnailUrl = item.thumbnailUrl,
                tracks = emptyList(),
                browseId = item.browseId,
                playlistId = item.playlistId
            )
            try {
                val details = repository.getPlaylistBrowseDetails(
                    browseId = item.browseId,
                    playlistId = item.playlistId,
                    fallbackTitle = item.title,
                    fallbackSubtitle = item.artist,
                    fallbackThumb = item.thumbnailUrl
                )
                if (isCurrentAccountGeneration(accountGeneration)) {
                    _activeBrowseDetails.value = details
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (browseDetailsJob === coroutineContext[Job]) {
                    _isLoadingBrowseDetails.value = false
                }
            }
        }
    }

    fun closeBrowseItemDetails() {
        browseDetailsJob?.cancel()
        browseDetailsJob = null
        _activeBrowseDetails.value = null
        _isLoadingBrowseDetails.value = false
    }

    fun saveBrowseDetailsAsPlaylist(details: PlaylistBrowseDetails) {
        if (details.tracks.isEmpty()) return
        /* One batch mutation/persist, capped (finding 25), instead of a
           full-library serialization per track. */
        playlistManager.createPlaylistWithTracks(details.title, details.tracks.take(1000))
        val remoteTarget = details.playlistId ?: details.browseId
        if (!remoteTarget.isNullOrBlank() && authState.value != null) {
            val accountGeneration = currentAccountGeneration()
            viewModelScope.launch(Dispatchers.IO) {
                repository.saveRemotePlaylistToLibrary(
                    remoteTarget,
                    isSaved = true,
                    expectedGeneration = accountGeneration
                )
            }
        }
    }

    fun loadCommentsForCurrentTrack(videoId: String, force: Boolean = false) {
        if (videoId.isBlank()) return
        if (!force && lastCommentsVideoId == videoId && _trackComments.value.comments.isNotEmpty()) {
            return
        }
        commentsJob?.cancel()
        if (lastCommentsVideoId != videoId) {
            lastCommentsVideoId = videoId
            _trackComments.value = CommentsResult()
        }
        val accountGeneration = currentAccountGeneration()
        commentsJob = viewModelScope.launch {
            _isLoadingComments.value = true
            try {
                val fetched = repository.getTrackComments(videoId)
                if (lastCommentsVideoId == videoId &&
                    isCurrentAccountGeneration(accountGeneration)
                ) {
                    if (fetched.comments.isNotEmpty() || _trackComments.value.comments.isEmpty()) {
                        _trackComments.value = fetched
                    }
                }
            } finally {
                if (lastCommentsVideoId == videoId) {
                    _isLoadingComments.value = false
                }
            }
        }
    }

    fun postCommentOnCurrentTrack(
        commentText: String,
        expectedTrackId: String? = null,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val cur = _currentTrack.value ?: return
        val text = commentText.trim()
        if (text.isBlank() || _isPostingComment.value) return
        val accountGeneration = currentAccountGeneration()
        /* The sheet binds its draft to a track; if playback has moved on,
           refuse rather than publish the draft on the new track. */
        if (expectedTrackId != null && expectedTrackId != cur.id) {
            onComplete(false)
            return
        }
        viewModelScope.launch {
            _isPostingComment.value = true
            try {
                /* createCommentParams determine the real comment target, so
                   only reuse them when they were fetched for this track;
                   otherwise pass null and let the repository refetch. */
                val commentsBelongToTrack = lastCommentsVideoId == cur.id
                val currentParams = if (commentsBelongToTrack) {
                    _trackComments.value.createCommentParams
                } else {
                    null
                }
                /* Optimistic: surface the comment immediately, roll back if the server rejects it.*/
                val acc = authState.value
                val newComment = YtmComment(
                    id = "local_${System.currentTimeMillis()}",
                    authorName = acc?.name?.ifBlank { "You" } ?: "You",
                    authorAvatarUrl = acc?.avatarUrl.orEmpty(),
                    publishedTimeText = "Just now",
                    text = text,
                    likeCountText = "0"
                )
                if (commentsBelongToTrack) {
                    val before = _trackComments.value
                    _trackComments.value = before.copy(
                        comments = listOf(newComment) + before.comments
                    )
                }
                val ok = repository.postTrackComment(
                    cur.id,
                    currentParams,
                    text,
                    expectedGeneration = accountGeneration
                )
                if (!isCurrentAccountGeneration(accountGeneration)) {
                    /* Account changed mid-post: comments were already cleared;
                       do not roll back into or report into the new session. */
                    onComplete(false)
                    return@launch
                }
                if (!ok && commentsBelongToTrack && lastCommentsVideoId == cur.id) {
                    val current = _trackComments.value
                    _trackComments.value = current.copy(
                        comments = current.comments.filterNot { it.id == newComment.id }
                    )
                }
                onComplete(ok)
            } finally {
                _isPostingComment.value = false
            }
        }
    }

    fun playTrackFromSearch(track: Track) {
        if (track.isCollection || track.isArtistProfile) {
            openBrowseItemDetails(track)
        } else {
            playTrack(track, listOf(track))
        }
    }

    fun playHomeItem(item: Track, fallbackQueue: List<Track> = emptyList()) {
        if (item.browseId.isNullOrBlank() && item.playlistId.isNullOrBlank()) {
            val playableQueue = fallbackQueue.filter { it.browseId.isNullOrBlank() && it.playlistId.isNullOrBlank() }
            playTrack(item, playableQueue.ifEmpty { listOf(item) })
            return
        }
        playHomeItemJob?.cancel()
        playHomeItemGeneration += 1
        val requestGeneration = playHomeItemGeneration
        val accountGeneration = currentAccountGeneration()
        playHomeItemJob = viewModelScope.launch {
            _isLoadingTrack.value = true
            armLoadingTrackWatchdog()
            val tracks = repository.getPlaylistOrBrowseTracks(item.browseId, item.playlistId)
                .filter { !it.isCollection && !it.isArtistProfile }
            /* Superseded by a newer tap or dropped by
               clearAccountScopedState: never play this result. */
            if (requestGeneration != playHomeItemGeneration) return@launch
            if (!isCurrentAccountGeneration(accountGeneration)) {
                /* Account changed without a clear (e.g. login from an
                   anonymous session): drop the previous session's
                   tracks instead of playing them, and don't leave the
                   loading spinner to the watchdog. */
                releaseLoadingTrack()
                return@launch
            }
            if (tracks.isNotEmpty()) {
                playTrack(tracks.first(), tracks)
            } else {
                releaseLoadingTrack()
                openBrowseItemDetails(item)
            }
        }
    }

    fun playTrack(track: Track, newQueue: List<Track> = emptyList()) {
        queueManager.playTrack(track, newQueue)
        val active = queueManager.currentTrack.value ?: track
        prepareUiForTrack(active)
        triggerServicePlayCurrent()
    }

    fun playTrackAtIndex(index: Int) {
        val targetTrack = queueManager.queueState.value.getOrNull(index) ?: return
        queueManager.playTrackAtIndex(index)
        prepareUiForTrack(targetTrack)
        triggerServicePlayCurrent()
    }

    private fun prepareUiForTrack(track: Track) {
        val isFav = _favorites.value.any { it.id == track.id }
        val activeTrack = if (track.isFavorite != isFav) track.copy(isFavorite = isFav) else track
        _currentTrack.value = activeTrack
        _isLoadingTrack.value = true
        armLoadingTrackWatchdog()
        _playbackPosition.value = 0L
        anchorPosition = 0L
        val now = SystemClock.elapsedRealtime()
        anchorTimestamp = now
        lastGroundTruthSync = now
        _duration.value = if (activeTrack.durationSeconds > 0) activeTrack.durationSeconds * 1000L else 0L
        triggerLyricsAndRadioForTrack(activeTrack)
    }

    private fun triggerServicePlayCurrent() {
        val controller = mediaController
        if (controller != null) {
            try {
                val serviceIntent = Intent(getApplication(), PlaybackService::class.java)
                getApplication<Application>().startService(serviceIntent)
            } catch (_: Exception) {}
            controller.sendCustomCommand(
                androidx.media3.session.SessionCommand(PlaybackService.CUSTOM_ACTION_PLAY_CURRENT, Bundle.EMPTY),
                Bundle.EMPTY
            )
        } else {
            hasPendingServicePlay = true
            try {
                val serviceIntent = Intent(getApplication(), PlaybackService::class.java).apply {
                    action = PlaybackService.ACTION_PLAY_CURRENT
                }
                getApplication<Application>().startService(serviceIntent)
            } catch (_: Exception) {}
        }
    }

    fun togglePlayPause() {
        mediaController?.let { controller ->
            if (controller.playWhenReady) {
                controller.pause()
            } else {
                controller.play()
            }
        }
    }

    fun getProgress(): Float {
        val d = if (_duration.value > 0) _duration.value else ((_currentTrack.value?.durationSeconds ?: 0) * 1000L)
        return if (d > 0) (_playbackPosition.value.toFloat() / d.toFloat()).coerceIn(0f, 1f) else 0f
    }

    fun seekTo(positionMs: Long) {
        val target = positionMs.coerceAtLeast(0L)
        _playbackPosition.value = target
        anchorPosition = target
        val now = SystemClock.elapsedRealtime()
        anchorTimestamp = now
        lastGroundTruthSync = now
        lastSeekTimestamp = now
        isSeeking = true
        mediaController?.seekTo(target)
    }

    /** Relative seek used by the double-tap ±10s artwork gesture (see FullPlayerSheet). */
    fun seekBy(deltaMs: Long) {
        val duration = _duration.value
        val target = if (duration > 0) {
            (_playbackPosition.value + deltaMs).coerceIn(0L, duration)
        } else {
            (_playbackPosition.value + deltaMs).coerceAtLeast(0L)
        }
        seekTo(target)
    }

    fun getPositionMs(): Long = _playbackPosition.value

    private var lastSkipPreviousTapWallMs = 0L

    fun skipNext(userInitiated: Boolean = true, isErrorRecovery: Boolean = false) {
        val controller = mediaController
        if (controller != null && controller.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT)) {
            /* A deliberate user skip clears the failure streak so a transient*/
            /* error burst can never permanently lock auto-advance.*/
            if (userInitiated) queueManager.resetErrorCount()
            _isLoadingTrack.value = true
            armLoadingTrackWatchdog()
            controller.seekToNext()
        } else {
            val fallbackNext = queueManager.getNextTrack(userInitiated = userInitiated, isErrorRecovery = isErrorRecovery)
            if (fallbackNext != null) {
                prepareUiForTrack(fallbackNext)
            }
            triggerServicePlayCurrent()
        }
    }

    private var loadingTrackWatchdogJob: Job? = null

    /* Watchdog: the service may legitimately fail to resolve any next track*/
    /* (radio and trending empty). Without this the skip spinner would stay*/
    /* visible forever, so it self-releases and logs after the timeout.*/
    private fun armLoadingTrackWatchdog() {
        loadingTrackWatchdogJob?.cancel()
        loadingTrackWatchdogJob = viewModelScope.launch {
            delay(LOADING_TRACK_TIMEOUT_MS)
            if (_isLoadingTrack.value) {
                Log.w("KuroVM", "Loading-track spinner timed out; releasing it")
                _isLoadingTrack.value = false
            }
        }
    }

    private fun releaseLoadingTrack() {
        loadingTrackWatchdogJob?.cancel()
        loadingTrackWatchdogJob = null
        _isLoadingTrack.value = false
    }

    fun skipPrevious() {
        val controller = mediaController
        if (controller != null) {
            controller.seekToPrevious()
        } else {
            val now = SystemClock.elapsedRealtime()
            val isDoubleTap = (now - lastSkipPreviousTapWallMs) <= 3500L
            lastSkipPreviousTapWallMs = now
            if (!isDoubleTap && _playbackPosition.value > 3500L) {
                seekTo(0L)
                return
            }
            val prevTrack = queueManager.getPreviousTrack()
            if (prevTrack != null) {
                prepareUiForTrack(prevTrack)
            }
            triggerServicePlayCurrent()
        }
    }

    fun toggleShuffle() {
        queueManager.toggleShuffle()
    }

    fun toggleRepeat() {
        queueManager.toggleRepeat()
        val next = queueManager.repeatMode.value
        /* Full queue mode: the service translates ONE vs ALL/OFF
           for the single loaded item. Writing OFF for ALL here
           would overwrite the queue mode through that mapping. */
        mediaController?.repeatMode = next
        syncWidgetState()
    }

    /* ThumbDown: kirim dislike ke YTM (hanya saat login) lalu langsung
       skip, tanpa menunggu jaringan. Generation guard sama seperti
       toggleFavorite: dislike yang dimulai di akun lama tidak boleh
       terkirim memakai sesi akun berikutnya, dan kegagalan jaringan
       diam-diam saja (tidak ada rollback UI, skip tetap jalan). */
    fun dislikeAndSkip(track: Track) {
        val accountGeneration = currentAccountGeneration()
        val loggedInAtStart = authState.value != null
        if (loggedInAtStart) {
            viewModelScope.launch(Dispatchers.IO) {
                if (!isCurrentAccountGeneration(accountGeneration)) return@launch
                runCatching {
                    repository.setTrackDislikeStatus(
                        track.id,
                        expectedGeneration = accountGeneration
                    )
                }
            }
        }
        skipNext()
    }

    fun toggleFavorite(track: Track) {
        val accountGeneration = currentAccountGeneration()
        val loggedInAtStart = authState.value != null
        val previousFavs = _favorites.value
        val previousFavoriteFlag = track.isFavorite
        val currentFavs = previousFavs.toMutableList()
        val exists = currentFavs.any { it.id == track.id }
        val newLikeState = !exists
        if (exists) {
            currentFavs.removeAll { it.id == track.id }
        } else {
            currentFavs.add(0, track.copy(isFavorite = true))
        }
        _favorites.value = currentFavs
        if (!favoritesLoaded) {
            synchronized(favoritesPersistLock) {
                pendingPreLoadFavoriteIntents.add(
                    PreLoadFavoriteIntent(
                        track.copy(isFavorite = true),
                        newLikeState,
                        accountGeneration
                    )
                )
            }
        }
        saveStoredFavorites(currentFavs) {
            /* No self-broadcast here: the VM already has the updated list in memory and*/
            /* PlaybackService refreshes its notification via the currentTrack collector.*/
            /* The widget's own toggle path still sends WIDGET_FAVORITES_CHANGED itself.*/
            syncWidgetState()
        }

        if (_currentTrack.value?.id == track.id) {
            val updated = _currentTrack.value?.copy(isFavorite = newLikeState)
            _currentTrack.value = updated
            if (updated != null) {
                queueManager.updateCurrentTrack(updated)
            }
        }

        /* Track the optimistic like so a server-authoritative sync does not*/
        /* delete it before the write is confirmed (and so a failed write can*/
        /* be reverted instead of leaving one-way local state).*/
        if (newLikeState) pendingLikedIds.add(track.id) else pendingLikedIds.remove(track.id)

        if (!loggedInAtStart) {
            /* Local-only favorite: never write it to whichever account might
               sign in after this toggle, and never let that account's
               liked-sync delete it either. */
            pendingLikedIds.remove(track.id)
            if (newLikeState) localOnlyFavoriteIds.add(track.id)
            else localOnlyFavoriteIds.remove(track.id)
            persistLocalOnlyFavoriteIds()
            return
        }
        if (!newLikeState && localOnlyFavoriteIds.remove(track.id)) {
            persistLocalOnlyFavoriteIds()
        }
        viewModelScope.launch(Dispatchers.IO) {
            if (!isCurrentAccountGeneration(accountGeneration)) return@launch
            val success = runCatching {
                repository.setTrackLikeStatus(
                    track.id,
                    isLiked = newLikeState,
                    expectedGeneration = accountGeneration
                )
            }.getOrDefault(false)
            /* If the account changed while the write was in flight, local
               state was already cleared/replaced; applying confirmation or
               rollback now would resurrect the previous account's favorite
               into the new session. */
            if (!isCurrentAccountGeneration(accountGeneration)) return@launch
            if (success) {
                if (newLikeState) confirmedLikedIds.add(track.id) else confirmedLikedIds.remove(track.id)
                pendingLikedIds.remove(track.id)
                repository.invalidateHomeCache()
            } else {
                pendingLikedIds.remove(track.id)
                withContext(Dispatchers.Main.immediate) {
                    if (!isCurrentAccountGeneration(accountGeneration)) return@withContext
                    val reverted = _favorites.value.filterNot { it.id == track.id }.toMutableList()
                    if (previousFavoriteFlag || previousFavs.any { it.id == track.id }) {
                        val restored = previousFavs.firstOrNull { it.id == track.id }
                            ?: track.copy(isFavorite = true)
                        reverted.add(0, restored)
                    }
                    _favorites.value = reverted
                    if (!favoritesLoaded) {
                        /* The rollback supersedes the toggle intent
                           recorded before the load. */
                        synchronized(favoritesPersistLock) {
                            pendingPreLoadFavoriteIntents.add(
                                PreLoadFavoriteIntent(
                                    track.copy(isFavorite = true),
                                    reverted.any { it.id == track.id },
                                    accountGeneration
                                )
                            )
                        }
                    }
                    saveStoredFavorites(reverted) { syncWidgetState() }
                    val cur = _currentTrack.value
                    if (cur != null && cur.id == track.id) {
                        val restoredFlag = reverted.any { it.id == track.id }
                        val undoTrack = cur.copy(isFavorite = restoredFlag)
                        _currentTrack.value = undoTrack
                        queueManager.updateCurrentTrack(undoTrack)
                    }
                }
                Log.w("KuroVM", "Reverted favorite toggle for ${track.id}: server write failed")
            }
        }
    }

    fun expandPlayer(expand: Boolean) {
        _isPlayerExpanded.value = expand
    }

    /* Sync throttle state (efficiency #15), scoped to the account
       generation so a switch/login is never throttled by the previous
       account's sync. */
    private var lastLikedSyncGeneration = -1L
    private var lastLikedSyncStartedAtMs = 0L
    private var lastLikedSyncSuccessAtMs = 0L
    private var lastPlaylistSyncGeneration = -1L
    private var lastPlaylistSyncStartedAtMs = 0L
    private var lastPlaylistSyncSuccessAtMs = 0L

    private fun syncThrottled(
        generation: Long,
        lastGeneration: Long,
        lastStartedAtMs: Long,
        lastSuccessAtMs: Long
    ): Boolean {
        if (generation != lastGeneration) return false
        val nowMs = SystemClock.elapsedRealtime()
        return nowMs - lastStartedAtMs < SYNC_MIN_START_INTERVAL_MS ||
            nowMs - lastSuccessAtMs < SYNC_SUCCESS_THROTTLE_MS
    }

    /* [force] = explicit user tap (Library sync button): bypasses the
       throttle so a manual sync is never silently swallowed. The
       throttle only spaces out automatic syncs (login collector).
       A sync already running is still joined, not restarted. */
    fun syncLikedSongs(force: Boolean = false) {
        if (authState.value == null) return
        val accountGeneration = currentAccountGeneration()
        /* Coalesce instead of cancel-and-restart: a second tap (or the
           login collector racing a manual tap) joins the running sync
           rather than throwing away its paginated fetch and starting
           over. Account switches cancel the job in
           clearAccountScopedState, so this never joins a previous
           account's sync. */
        if (likedSyncJob?.isActive == true) return
        if (!force && syncThrottled(
                accountGeneration, lastLikedSyncGeneration,
                lastLikedSyncStartedAtMs, lastLikedSyncSuccessAtMs
            )
        ) return
        lastLikedSyncGeneration = accountGeneration
        lastLikedSyncStartedAtMs = SystemClock.elapsedRealtime()
        likedSyncJob = viewModelScope.launch {
            /* Null = failed/incomplete fetch: keep local favorites. An empty
               list is a verified-empty account and replaces them below. */
            val liked = runCatching { repository.getLikedTracks() }.getOrNull()
                ?: return@launch
            /* Merge against the loaded list, never the pre-load
               partial one: local-only/pending rows still on disk
               would otherwise be dropped from the merged snapshot
               that replaces fav_list. */
            favoritesLoadGate.await()
            if (!isCurrentAccountGeneration(accountGeneration)) return@launch
            lastLikedSyncSuccessAtMs = SystemClock.elapsedRealtime()
            val remoteIds = liked.mapTo(HashSet()) { it.id }
            val currentFavs = _favorites.value
            val existingById = currentFavs.associateBy { it.id }
            val merged = mutableListOf<Track>()
            val seen = HashSet<String>()
            for (track in liked) {
                if (track.id.isNotBlank() && track.id != "null" &&
                    seen.add(track.id)
                ) {
                    val existing = existingById[track.id]
                    val dur = if (track.durationSeconds > 0L) track.durationSeconds else (existing?.durationSeconds ?: 0L)
                    merged.add(track.copy(durationSeconds = dur, isFavorite = true))
                }
            }
            /* Server is the source of truth for removal: drop local favorites the*/
            /* account no longer likes, but never drop an optimistic like that is*/
            /* still awaiting confirmation (pending) or confirmed locally.*/
            for (localTrack in currentFavs) {
                if (localTrack.id in remoteIds) continue
                if (localTrack.id in localOnlyFavoriteIds ||
                    localTrack.id in pendingLikedIds) {
                    if (seen.add(localTrack.id)) merged.add(localTrack.copy(isFavorite = true))
                    continue
                }
                confirmedLikedIds.remove(localTrack.id)
            }
            confirmedLikedIds.retainAll(remoteIds)
            if (localOnlyFavoriteIds.removeAll(remoteIds)) {
                persistLocalOnlyFavoriteIds()
            }
            if (!isCurrentAccountGeneration(accountGeneration)) return@launch
            _favorites.value = merged
            saveStoredFavorites(merged)
            val cur = _currentTrack.value
            if (cur != null) {
                val isFav = merged.any { it.id == cur.id }
                if (cur.isFavorite != isFav) {
                    val updated = cur.copy(isFavorite = isFav)
                    _currentTrack.value = updated
                    queueManager.updateCurrentTrack(updated)
                }
            }
        }
    }

    fun syncUserPlaylists(force: Boolean = false) {
        if (authState.value == null) return
        val accountGeneration = currentAccountGeneration()
        if (playlistSyncJob?.isActive == true) return
        if (!force && syncThrottled(
                accountGeneration, lastPlaylistSyncGeneration,
                lastPlaylistSyncStartedAtMs, lastPlaylistSyncSuccessAtMs
            )
        ) return
        lastPlaylistSyncGeneration = accountGeneration
        lastPlaylistSyncStartedAtMs = SystemClock.elapsedRealtime()
        playlistSyncJob = viewModelScope.launch {
            val sync = repository.getUserPlaylists()
            /* Playlists fetched for a previous account must never be written
               into the next account's library. */
            if (!isCurrentAccountGeneration(accountGeneration)) return@launch
            /* Only a sync that actually returned account data arms the
               longer success throttle; a failed/empty-incomplete fetch
               may be retried after the short start interval. */
            if (sync.complete || sync.playlists.isNotEmpty()) {
                lastPlaylistSyncSuccessAtMs = SystemClock.elapsedRealtime()
            }
            if (sync.complete) {
                /* Verified-complete enumeration: also removes synced
                   playlists deleted/un-saved on the account. */
                playlistManager.reconcileSyncedPlaylists(sync.playlists, sync.accountFingerprint, sync.accountGeneration)
            } else if (sync.playlists.isNotEmpty()) {
                playlistManager.upsertSyncedPlaylists(sync.playlists, sync.accountFingerprint, sync.accountGeneration)
            }
        }
    }

    fun logout() {
        val hadAccount = currentAccountFingerprint() != null
        val loggedOut = com.ayashii.kuro.data.auth.AuthManager.getInstance().logout()
        if (!loggedOut) {
            /* Durable clear failed: stay signed in and say so instead of
               wiping local state while the old session survives restart. */
            android.widget.Toast.makeText(
                getApplication(),
                "Logout failed. Please try again.",
                android.widget.Toast.LENGTH_LONG
            ).show()
            return
        }
        /* Clear synchronously as well as via the auth collector, so the
           account-scoped data is gone even if the process dies before the
           collector runs. The collector clear that follows is idempotent. */
        if (hadAccount) {
            clearAccountScopedState()
            repository.invalidateHomeCache()
        }
    }

    fun onAppBackgrounded(currentPage: Int) {
        appInForeground = false
        val snapshot = UiSnapshot(
            lastPage = currentPage,
            isPlayerExpanded = _isPlayerExpanded.value,
            homeSections = _homeSections.value,
            trendingTracks = _trendingTracks.value,
            accountFingerprint = currentAccountFingerprint()
        )
        val accountGeneration = currentAccountGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            if (isCurrentAccountGeneration(accountGeneration)) {
                UiStateCache.saveSnapshot(getApplication(), snapshot)
            }
        }
        progressJob?.cancel()
        /* Efficiency #5: stop UI-only lyrics/translation/related-radio
           work and remember what still owes a fetch, so returning to
           the foreground loads it for the then-current track instead
           of losing it. A fetch that already completed for this track
           (lyrics present, related loaded, no job running) owes
           nothing and is not refetched. */
        val current = _currentTrack.value
        val lyricsOwed = current != null && settingsManager.lyricsFetchEnabled.value &&
            (lyricsJob?.isActive == true || lastLyricsLoadedForId != current.id)
        val relatedOwed = current != null &&
            (radioJob?.isActive == true || lastRelatedLoadedForId != current.id)
        if (current != null && (lyricsOwed || relatedOwed)) {
            pendingUiFetchTrack = current
            if (lyricsJob?.isActive == true) {
                /* Interrupted mid-fetch/translation: force the flush
                   past the loaded guard. */
                pendingUiFetchForceLyrics = true
            }
        }
        if (lyricsJob?.isActive == true || _currentLyrics.value == null) {
            lastLyricsLoadedForId = null
        }
        lyricsJob?.cancel()
        radioJob?.cancel()
        _isLoadingLyrics.value = false
        searchJob?.cancel()
        suggestJob?.cancel()
        genreJob?.cancel()
    }

    fun onAppForegrounded() {
        appInForeground = true
        /* Flush UI fetches deferred while backgrounded, for the track
           that is current NOW (it may have changed several times via
           notification/widget while away). */
        val pending = pendingUiFetchTrack
        if (pending != null) {
            val forceLyrics = pendingUiFetchForceLyrics
            pendingUiFetchTrack = null
            pendingUiFetchForceLyrics = false
            val current = _currentTrack.value
            val target = when {
                current != null && current.id == pending.id -> current
                current != null -> current
                else -> null
            }
            if (target != null) {
                if (forceLyrics && target.id == pending.id) {
                    lastLyricsLoadedForId = null
                }
                triggerLyricsAndRadioForTrack(target)
            }
        }
        val accountGeneration = currentAccountGeneration()
        viewModelScope.launch(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val recentlyLoaded = lastHomeLoadedAtMs > 0L && (now - lastHomeLoadedAtMs) < 5 * 60 * 1000L
            /* Home and trending are already populated from a load
               inside the freshness window: the snapshot could only
               fill empty state, and loadTrending below is already
               suppressed by recentlyLoaded, so skip the disk read +
               JSON parse entirely on this foreground. */
            val skipSnapshot = recentlyLoaded &&
                _homeSections.value.isNotEmpty() &&
                _trendingTracks.value.isNotEmpty()
            val snapshot = if (skipSnapshot) {
                null
            } else {
                UiStateCache.loadSnapshot(getApplication())
            }
            /* Run-3 #46: publish the snapshot on Main.immediate with
               the generation recheck inside that block, serialized
               against clearAccountScopedState on the main thread.
               Checking/assigning on IO could interleave with the
               clear and resurrect the previous account's home
               shelves into the next session. */
            withContext(Dispatchers.Main.immediate) {
                if (snapshot != null &&
                    isCurrentAccountGeneration(accountGeneration)
                ) {
                    if (_homeSections.value.isEmpty() && snapshot.homeSections.isNotEmpty()) {
                        _homeSections.value = snapshot.homeSections
                    }
                    if (_trendingTracks.value.isEmpty() && snapshot.trendingTracks.isNotEmpty()) {
                        _trendingTracks.value = snapshot.trendingTracks
                    }
                }
                if (_isPlaying.value) {
                    startProgressTracking()
                }
            }
            val snapshotStale = !skipSnapshot &&
                (snapshot == null || (now - snapshot.savedAtMs) > 5 * 60 * 1000L)
            if (isCurrentAccountGeneration(accountGeneration) &&
                !recentlyLoaded && (snapshotStale || _homeSections.value.isEmpty()) && trendingJob?.isActive != true
            ) {
                loadTrending()
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        try {
            getApplication<Application>().unregisterReceiver(mediaActionReceiver)
        } catch (_: Exception) {}
        stopProgressTracking()
        /* Batch 2: deliberately NOT cancelling the sleep timer here.
           onCleared also runs on a recents swipe while the service
           keeps playing; the timer is owned by PlayerQueueManager
           and must survive this ViewModel. Logout/switch cancels
           it explicitly in the account-clear path. */
        suggestJob?.cancel()
        genreJob?.cancel()
        searchJob?.cancel()
        lyricsJob?.cancel()
        trendingJob?.cancel()
        homeRefreshJob?.cancel()
        homeEnrichmentJob?.cancel()
        likedSyncJob?.cancel()
        playlistSyncJob?.cancel()
        playHomeItemJob?.cancel()
        favoritesPersistJob?.cancel()
        controllerFuture?.let { MediaController.releaseFuture(it) }
    }
}
