package com.ayashii.kuro.data.cache

import android.content.Context
import android.content.SharedPreferences
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.data.quarantineCorruptValue
import com.ayashii.kuro.data.safeGetString
import com.ayashii.kuro.widget.sanitizedPersistedTrackUrl
import com.ayashii.kuro.widget.scrubGoogleVideoUrlsForBackup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

class HistoryStore private constructor(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())

    private val _recentlyPlayed = MutableStateFlow<List<Track>>(emptyList())
    val recentlyPlayed: StateFlow<List<Track>> = _recentlyPlayed.asStateFlow()

    /* Search recents are plain query strings. The flow name stays `searchRecents`
       so existing view-model plumbing keeps working, but the payload is a query
       rather than a played track (played tracks live in recentlyPlayed above). */
    private val _searchRecents = MutableStateFlow<List<String>>(emptyList())
    val searchRecents: StateFlow<List<String>> = _searchRecents.asStateFlow()

    private var lastRecordedId: String? = null
    private var lastRecordedAt: Long = 0L

    /* Account binding (findings 11/28): every persisted history snapshot is
       tagged with the fingerprint of the account that owned it ("" for an
       anonymous session, absent only in pre-binding legacy stores). A load
       whose tag does not match the current account -- including a legacy
       untagged store, which cannot be attributed -- is dropped and purged
       instead of surfacing under whoever signs in next, so an account
       switch interrupted by process death cannot resurrect the previous
       account's history. Anonymous history is the one carry-over: it is
       kept on login and re-tagged to the new account (bindToCurrentAccount)
       so a later switch drops it like any other account data.
       [ownerFingerprint] and the per-collection epochs are guarded by
       this instance's monitor (all mutators are @Synchronized); an epoch
       is bumped on every clear/bind of its collection and captured by
       coalesced writers, whose commit re-checks it under the writer
       lock. Per-collection so clearing search recents does not drop a
       pending recently-played write. */
    @Volatile
    private var ownerFingerprint: String? = null
    @Volatile
    private var recentsEpoch = 0L
    @Volatile
    private var searchEpoch = 0L

    /* History writes are coalesced per collection (efficiency audit #13):
       rapid track skips / repeated searches serialize only the latest
       snapshot once per window and persist with apply(). The clears below
       are flush points and keep commit(): they are the logout/privacy
       boundary, and they cancel any pending snapshot so it cannot
       resurrect cleared rows. */
    /* The fingerprint tag is written in the same editor as the list it
       describes, so a snapshot and its owner can never land separately. */
    private val recentsWriter = CoalescedSnapshotWriter<List<Track>>(
        scope = scope,
        serialize = ::serializeTracks,
        persist = { raw, commit ->
            val editor = prefs.edit()
                .putString(KEY_RECENTS, raw)
                .putString(KEY_ACCOUNT_FP, ownerFingerprint.orEmpty())
            if (commit) editor.commit() else editor.apply()
        }
    )
    private val searchRecentsWriter = CoalescedSnapshotWriter<List<String>>(
        scope = scope,
        serialize = ::serializeQueries,
        persist = { raw, commit ->
            val editor = prefs.edit()
                .putString(KEY_SEARCH_RECENTS, raw)
                .putString(KEY_ACCOUNT_FP, ownerFingerprint.orEmpty())
            if (commit) editor.commit() else editor.apply()
        }
    )

    init {
        /* load() is cheap: prefs are in-memory after first read, and HistoryStore is*/
        /* constructed lazily on first use (often from an IO path). Kept synchronous to*/
        /* avoid exposing an empty StateFlow to an immediate first reader.*/
        load()
    }

    @Synchronized
    fun recordTrackPlayed(track: Track) {
        val now = System.currentTimeMillis()
        /* Short window (3s): long enough to dedupe rapid double-fires of the same*/
        /* track, short enough to still record short tracks (<20s) that are replayed.*/
        if (track.id == lastRecordedId && (now - lastRecordedAt) < 3_000L) return
        lastRecordedId = track.id
        lastRecordedAt = now

        val nextRecent = (_recentlyPlayed.value.filterNot { it.id == track.id }).toMutableList().apply {
            add(0, track)
        }.take(MAX_ITEMS)
        _recentlyPlayed.value = nextRecent
        saveListAsync(KEY_RECENTS, nextRecent)
    }

    @Synchronized
    fun recordSearchQuery(query: String) {
        val cleaned = query.trim().take(MAX_QUERY_LENGTH)
        if (cleaned.isEmpty()) return
        val next = (_searchRecents.value.filterNot { it.equals(cleaned, ignoreCase = true) })
            .toMutableList()
            .apply { add(0, cleaned) }
            .take(MAX_ITEMS)
        _searchRecents.value = next
        saveQueriesAsync(next)
    }

    /**
     * Name kept for API compatibility (MusicViewModel.removeFromRecents calls this);
     * the argument is the recorded query string now that search recents only hold
     * queries.
     */
    @Synchronized
    fun removeFromRecents(trackId: String) {
        val updated = _searchRecents.value.filterNot { it == trackId }
        _searchRecents.value = updated
        saveQueriesAsync(updated)
    }

    @Synchronized
    fun clearRecents() {
        _searchRecents.value = emptyList()
        searchEpoch += 1
        /* Flush point (privacy, finding 11): cancel any pending coalesced
           snapshot and commit the empty list synchronously, under the
           writer lock, before returning -- an async commit could be lost
           to process death and resurrect cleared queries on next load.
           The epoch bump also drops a writer already serializing. */
        searchRecentsWriter.cancelPendingAndRun {
            runCatching {
                prefs.edit()
                    .putString(KEY_SEARCH_RECENTS, "[]")
                    .putString(KEY_ACCOUNT_FP, ownerFingerprint.orEmpty())
                    /* Quarantined corrupt copies are still the user's
                       queries; a privacy clear removes them too. */
                    .remove(KEY_SEARCH_BACKUP)
                    .remove(KEY_SEARCH_BACKUP + "_2")
                    .commit()
            }
        }
    }

    /* Logout / account switch: listening history and search queries are
       account-scoped and must not carry over to the next user. */
    @Synchronized
    fun clearAll() {
        _recentlyPlayed.value = emptyList()
        _searchRecents.value = emptyList()
        lastRecordedId = null
        lastRecordedAt = 0L
        recentsEpoch += 1
        searchEpoch += 1
        /* The cleared store belongs to whoever is signed in now (usually
           nobody, after logout): tag it so the empty state itself is
           attributable and a later load does not treat it as legacy. */
        ownerFingerprint = currentAccountFingerprint()
        /* Flush point (logout, finding 11): cancel pending coalesced
           snapshots and commit both empty lists synchronously, nested
           under both writer locks (always recents-then-search), before
           returning. Process death after logout therefore cannot leave
           the previous account's rows in prefs, and a writer already
           serializing is dropped by the epoch/generation guards instead
           of landing after the clear. */
        recentsWriter.cancelPendingAndRun {
            searchRecentsWriter.cancelPendingAndRun {
                runCatching {
                    prefs.edit()
                        .putString(KEY_RECENTS, "[]")
                        .putString(KEY_SEARCH_RECENTS, "[]")
                        .putString(KEY_ACCOUNT_FP, ownerFingerprint.orEmpty())
                        .remove(KEY_RECENTS_BACKUP)
                        .remove(KEY_RECENTS_BACKUP + "_2")
                        .remove(KEY_SEARCH_BACKUP)
                        .remove(KEY_SEARCH_BACKUP + "_2")
                        .commit()
                }
            }
        }
    }

    /* Login from an anonymous session (or re-authenticating as the same
       account) keeps local history; this durably re-tags it to the current
       account without clearing anything, so a later account switch --
       even one interrupted by process death -- drops it as that account's
       data instead of carrying it to the next user. Pending coalesced
       writes are cancelled and the full current lists committed under
       the new tag, so no anonymous-tagged snapshot can land afterwards.
       Run-3 #30: re-tagging is only allowed from an anonymous owner
       (null/empty) or the same account. A bind queued for one login can
       run after a switch to a different account (the caller's generation
       check does not make this atomic); if the lists still belong to
       that other account they are dropped, never committed under the
       new account's tag, mirroring UiStateCache's snapshot bind. */
    @Synchronized
    fun bindToCurrentAccount() {
        val fingerprint = currentAccountFingerprint() ?: return
        val owner = ownerFingerprint
        if (owner == fingerprint) return
        val dropOtherAccountRows = !owner.isNullOrEmpty()
        if (dropOtherAccountRows) {
            _recentlyPlayed.value = emptyList()
            _searchRecents.value = emptyList()
            lastRecordedId = null
            lastRecordedAt = 0L
        }
        ownerFingerprint = fingerprint
        recentsEpoch += 1
        searchEpoch += 1
        recentsWriter.cancelPendingAndRun {
            searchRecentsWriter.cancelPendingAndRun {
                runCatching {
                    val editor = prefs.edit()
                        .putString(KEY_RECENTS, serializeTracks(_recentlyPlayed.value))
                        .putString(KEY_SEARCH_RECENTS, serializeQueries(_searchRecents.value))
                        .putString(KEY_ACCOUNT_FP, fingerprint)
                    if (dropOtherAccountRows) {
                        /* Quarantined copies of the other account's
                           history go with its rows. */
                        editor.remove(KEY_RECENTS_BACKUP)
                            .remove(KEY_RECENTS_BACKUP + "_2")
                            .remove(KEY_SEARCH_BACKUP)
                            .remove(KEY_SEARCH_BACKUP + "_2")
                    }
                    editor.commit()
                }
            }
        }
    }

    private fun currentAccountFingerprint(): String? = runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountFingerprint()
    }.getOrNull()

    private fun saveListAsync(key: String, tracks: List<Track>) {
        /* Only KEY_RECENTS is ever passed; the parameter stays so call sites
           keep naming the collection they mutate. */
        check(key == KEY_RECENTS)
        val epoch = recentsEpoch
        recentsWriter.schedule(ArrayList(tracks)) { epoch == recentsEpoch }
    }

    private fun saveQueriesAsync(queries: List<String>) {
        val epoch = searchEpoch
        searchRecentsWriter.schedule(ArrayList(queries)) { epoch == searchEpoch }
    }

    private fun serializeTracks(snapshot: List<Track>): String {
        val arr = JSONArray()
        for (t in snapshot.filter { it.id.isNotBlank() && it.id != "null" }
            .distinctBy { it.id }) {
            arr.put(JSONObject().apply {
                put("id", t.id.take(MAX_ID_LENGTH))
                /* Reviewer B3 L2: never write a signed googlevideo
                   URL back to disk, even if an in-memory track still
                   carries one. */
                put(
                    "url",
                    sanitizedPersistedTrackUrl(t.url, t.id).take(MAX_URL_LENGTH)
                )
                put("title", t.title.take(MAX_TEXT_LENGTH))
                put("artist", t.artist.take(MAX_TEXT_LENGTH))
                put("thumbnailUrl", t.thumbnailUrl.take(MAX_URL_LENGTH))
                put("durationSeconds", t.durationSeconds)
            })
        }
        return arr.toString()
    }

    private fun serializeQueries(snapshot: List<String>): String {
        val arr = JSONArray()
        for (q in snapshot) {
            arr.put(q.take(MAX_QUERY_LENGTH))
        }
        return arr.toString()
    }

    private fun load() {
        runCatching {
            val currentFingerprint = currentAccountFingerprint()
            /* Safe getters, one per key: a single poisoned key type
               used to abort the whole load (both collections empty,
               owner unset), and the next mutation then overwrote
               one collection while the poisoned other kept aborting
               every restart. A poisoned account tag is not an absent
               legacy tag: the rows cannot be attributed, so they
               fail closed below instead of surfacing as anonymous. */
            var fingerprintPoisoned = false
            /* Absent tag = pre-binding legacy store; "" = anonymous. */
            val storedFingerprint = prefs.safeGetString(KEY_ACCOUNT_FP, null) {
                fingerprintPoisoned = true
            }
            val recentsRaw = prefs.safeGetString(KEY_RECENTS, null)
            val searchRaw = prefs.safeGetString(KEY_SEARCH_RECENTS, null)
            val hasRows = (recentsRaw != null && recentsRaw != "[]") ||
                (searchRaw != null && searchRaw != "[]")
            val attributable = when {
                fingerprintPoisoned -> false
                /* Anonymous history carries into the first login. */
                storedFingerprint == "" -> true
                storedFingerprint != null -> storedFingerprint == currentFingerprint
                /* Legacy rows cannot be attributed to anyone; fail closed
                   rather than show a possible previous account's history
                   to the current user (one-time loss on upgrade). */
                else -> !hasRows
            }
            if (!attributable) {
                ownerFingerprint = currentFingerprint
                prefs.edit()
                    .putString(KEY_RECENTS, "[]")
                    .putString(KEY_SEARCH_RECENTS, "[]")
                    .putString(KEY_ACCOUNT_FP, currentFingerprint.orEmpty())
                    .remove(KEY_RECENTS_BACKUP)
                    .remove(KEY_RECENTS_BACKUP + "_2")
                    .remove(KEY_SEARCH_BACKUP)
                    .remove(KEY_SEARCH_BACKUP + "_2")
                    .commit()
                return@runCatching
            }
            ownerFingerprint = currentFingerprint
            _recentlyPlayed.value = parseTracks(recentsRaw ?: "[]")
            if (searchRaw != null) {
                _searchRecents.value = parseSearchQueries(searchRaw)
            }
            /* Re-tag carried-over anonymous/legacy-empty history to the
               current account durably at load, and rewrite the migrated
               search layout (query strings) once, so neither round-trips
               under the old attribution again. */
            if (storedFingerprint != currentFingerprint.orEmpty()) {
                prefs.edit()
                    .putString(KEY_RECENTS, serializeTracks(_recentlyPlayed.value))
                    .putString(KEY_SEARCH_RECENTS, serializeQueries(_searchRecents.value))
                    .putString(KEY_ACCOUNT_FP, currentFingerprint.orEmpty())
                    .commit()
            }
        }
    }

    /* Bounded parse of a stored history array. The row caps below run
       only after JSONArray has materialized the whole DOM, and
       org.json's parser recurses per nesting level, so a corrupt or
       bloated prefs value could exhaust memory or overflow the stack
       (StackOverflowError is an Error, not caught by catch
       (Exception)) before any cap applies. JsonGuard bounds depth
       and node count before
       parsing; the length cap bounds huge string values, which
       neither scan counts. A maximal legitimate store (MAX_ITEMS
       tracks/queries at the field caps, even in the retired
       track-object search layout) is far below all three budgets.
       Over-budget or unparseable values fail closed to an empty
       list, like a corrupt store. This does not change the legacy
       attribution decision in load(): unattributable legacy rows
       are still dropped before parsing is reached. */
    private fun parseHistoryArray(raw: String): JSONArray? {
        if (raw.length > MAX_HISTORY_JSON_LENGTH ||
            JsonGuard.exceeds(raw, MAX_HISTORY_JSON_DEPTH, MAX_HISTORY_JSON_NODES)
        ) {
            return null
        }
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            /* Defense in depth: the depth scan above should already
               have rejected anything deep enough to overflow. */
            null
        }
    }

    /* Accepts the current string-array layout and the retired track-object layout;
       object entries are read as their title so old installs keep a usable query
       instead of crashing or showing nothing. */
    private fun parseSearchQueries(raw: String): List<String> {
        val arr = parseHistoryArray(raw) ?: run {
            /* Quarantine before the re-tag rewrite / next mutation
               overwrites the corrupt raw with an empty list. */
            if (raw.isNotBlank()) {
                prefs.quarantineCorruptValue(
                    KEY_SEARCH_BACKUP, raw,
                    scrub = ::scrubGoogleVideoUrlsForBackup
                )
            }
            return emptyList()
        }
        val out = ArrayList<String>(minOf(arr.length(), MAX_ITEMS))
        for (i in 0 until minOf(arr.length(), MAX_ITEMS * 4)) {
            val value = when (val item = arr.opt(i)) {
                is String -> item
                is JSONObject -> item.optString("title", "")
                else -> ""
            }
            val cleaned = value.trim().take(MAX_QUERY_LENGTH)
            if (cleaned.isNotEmpty() && out.none { it.equals(cleaned, ignoreCase = true) }) {
                out.add(cleaned)
            }
        }
        return out.take(MAX_ITEMS)
    }

    private fun parseTracks(raw: String): List<Track> {
        val arr = parseHistoryArray(raw) ?: run {
            if (raw.isNotBlank()) {
                prefs.quarantineCorruptValue(
                    KEY_RECENTS_BACKUP, raw,
                    scrub = ::scrubGoogleVideoUrlsForBackup
                )
            }
            return emptyList()
        }
        val out = ArrayList<Track>(minOf(arr.length(), MAX_ITEMS))
        val seenIds = HashSet<String>()
        /* Scan past MAX_ITEMS so dropped duplicate/blank rows do not
           shrink the history; first copy wins, since duplicate ids
           crash the keyed recents LazyColumn on every visit. */
        for (i in 0 until minOf(arr.length(), MAX_ITEMS * 4)) {
            if (out.size >= MAX_ITEMS) break
            val obj = arr.optJSONObject(i) ?: continue
            val trackId = obj.optString("id").take(MAX_ID_LENGTH)
            if (trackId.isBlank() || trackId == "null" ||
                !seenIds.add(trackId)
            ) {
                continue
            }
            out.add(
                Track(
                    id = trackId,
                    /* Reviewer B3 L2: a legacy signed googlevideo URL
                       stored by an older build is replaced by the
                       watch URL (or empty) on load, so it is neither
                       used nor re-persisted on the next save. */
                    url = sanitizedPersistedTrackUrl(obj.optString("url"), trackId)
                        .take(MAX_URL_LENGTH),
                    title = obj.optString("title").take(MAX_TEXT_LENGTH),
                    artist = obj.optString("artist").take(MAX_TEXT_LENGTH),
                    thumbnailUrl = obj.optString("thumbnailUrl").take(MAX_URL_LENGTH),
                    durationSeconds = obj.optLong("durationSeconds", 0L)
                )
            )
        }
        return out
    }

    companion object {
        private const val PREF_NAME = "kuro_history_store"
        private const val KEY_RECENTS = "recents"
        private const val KEY_SEARCH_RECENTS = "search_recents"
        private const val KEY_ACCOUNT_FP = "account_fp"
        private const val KEY_RECENTS_BACKUP = "recents_corrupt_backup"
        private const val KEY_SEARCH_BACKUP = "search_recents_corrupt_backup"
        private const val MAX_ITEMS = 30
        private const val MAX_ID_LENGTH = 512
        private const val MAX_TEXT_LENGTH = 512
        private const val MAX_URL_LENGTH = 2048
        private const val MAX_QUERY_LENGTH = 200
        /* Pre-parse budgets for stored history JSON (parseHistoryArray):
           length, nesting depth (legitimate layout is depth 2), and
           JsonGuard node count -- half the old { [ , : token budget,
           which keeps the empty-object flood bound unchanged; a
           maximal legitimate store is a few hundred nodes. */
        private const val MAX_HISTORY_JSON_LENGTH = 1024 * 1024
        private const val MAX_HISTORY_JSON_DEPTH = 16
        private const val MAX_HISTORY_JSON_NODES = 5_000

        @Volatile
        private var INSTANCE: HistoryStore? = null

        fun getInstance(context: Context): HistoryStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: HistoryStore(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

/* Coalescing snapshot writer (efficiency audit #13): bursts of mutations to
   one collection serialize and persist only the latest snapshot, once per
   [COALESCE_DELAY_MS] window measured from the first pending mutation, so
   staleness is bounded by the window instead of growing with the burst.
   Ordinary writes use apply(); commit is reserved for flush points the
   caller marks (logout / privacy clears).
   A generation counter guards ordering: cancelPending bumps it, so a
   delayed writer holding an older snapshot can never overwrite a newer
   immediate write (e.g. resurrect rows a logout clear just removed). */
private class CoalescedSnapshotWriter<T>(
    private val scope: CoroutineScope,
    private val serialize: (T) -> String,
    private val persist: (raw: String, commit: Boolean) -> Unit
) {
    private val lock = Any()
    private var pending: T? = null
    private var pendingGuard: (() -> Boolean)? = null
    private var job: Job? = null
    private var generation = 0L

    /* [guard] is re-checked under the writer lock at commit time, atomic
       with persist(): a snapshot captured before an account clear/bind
       (epoch bump) can never commit after it. */
    fun schedule(snapshot: T, guard: () -> Boolean = { true }) {
        synchronized(lock) {
            pending = snapshot
            pendingGuard = guard
            if (job?.isActive == true) return
            val gen = generation
            job = scope.launch {
                delay(COALESCE_DELAY_MS)
                val latest: T
                val latestGuard: (() -> Boolean)?
                synchronized(lock) {
                    if (gen != generation) return@launch
                    latest = pending ?: return@launch
                    latestGuard = pendingGuard
                    pending = null
                    pendingGuard = null
                    job = null
                }
                writeIfCurrent(latest, gen, commit = false, guard = latestGuard)
            }
        }
    }

    /* Drop any pending snapshot, invalidate a write already in flight,
       and run [block] (the caller's synchronous clear/bind commit) under
       the writer lock, so check-and-persist of an in-flight writer and
       the clear commit are mutually exclusive and ordered. */
    fun cancelPendingAndRun(block: () -> Unit) {
        synchronized(lock) {
            generation++
            pending = null
            pendingGuard = null
            job?.cancel()
            job = null
            block()
        }
    }

    private fun writeIfCurrent(
        snapshot: T,
        gen: Long,
        commit: Boolean,
        guard: (() -> Boolean)? = null
    ) {
        val raw = runCatching { serialize(snapshot) }.getOrNull() ?: return
        synchronized(lock) {
            if (gen != generation) return
            if (guard != null && !guard()) return
            /* persist() under the lock keeps check-and-write atomic against
               a concurrent clear; apply() is a memory update plus a
               queued disk write. */
            runCatching { persist(raw, commit) }
        }
    }

    companion object {
        private const val COALESCE_DELAY_MS = 500L
    }
}
