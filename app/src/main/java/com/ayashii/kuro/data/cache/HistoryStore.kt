package com.ayashii.kuro.data.cache

import android.content.Context
import android.content.SharedPreferences
import com.ayashii.kuro.data.model.Track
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

    /* History writes are coalesced per collection (efficiency audit #13):
       rapid track skips / repeated searches serialize only the latest
       snapshot once per window and persist with apply(). The clears below
       are flush points and keep commit(): they are the logout/privacy
       boundary, and they cancel any pending snapshot so it cannot
       resurrect cleared rows. */
    private val recentsWriter = CoalescedSnapshotWriter<List<Track>>(
        scope = scope,
        serialize = ::serializeTracks,
        persist = { raw, commit ->
            if (commit) {
                prefs.edit().putString(KEY_RECENTS, raw).commit()
            } else {
                prefs.edit().putString(KEY_RECENTS, raw).apply()
            }
        }
    )
    private val searchRecentsWriter = CoalescedSnapshotWriter<List<String>>(
        scope = scope,
        serialize = ::serializeQueries,
        persist = { raw, commit ->
            if (commit) {
                prefs.edit().putString(KEY_SEARCH_RECENTS, raw).commit()
            } else {
                prefs.edit().putString(KEY_SEARCH_RECENTS, raw).apply()
            }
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
        val cleaned = query.trim()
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
        /* Flush point (privacy): drop any pending coalesced snapshot first,
           then commit the empty list so cleared queries cannot resurrect
           from a delayed write or survive process death. */
        searchRecentsWriter.cancelPending()
        scope.launch {
            runCatching { prefs.edit().putString(KEY_SEARCH_RECENTS, "[]").commit() }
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
        /* Flush point (logout): cancel pending coalesced snapshots so a
           delayed write cannot resurrect either list after the commit
           below; the generation guard in the writer also drops a write
           that is already serializing. */
        recentsWriter.cancelPending()
        searchRecentsWriter.cancelPending()
        scope.launch {
            runCatching {
                prefs.edit()
                    .putString(KEY_RECENTS, "[]")
                    .putString(KEY_SEARCH_RECENTS, "[]")
                    .commit()
            }
        }
    }

    private fun saveListAsync(key: String, tracks: List<Track>) {
        /* Only KEY_RECENTS is ever passed; the parameter stays so call sites
           keep naming the collection they mutate. */
        check(key == KEY_RECENTS)
        recentsWriter.schedule(ArrayList(tracks))
    }

    private fun saveQueriesAsync(queries: List<String>) {
        searchRecentsWriter.schedule(ArrayList(queries))
    }

    private fun serializeTracks(snapshot: List<Track>): String {
        val arr = JSONArray()
        for (t in snapshot) {
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("url", t.url)
                put("title", t.title)
                put("artist", t.artist)
                put("thumbnailUrl", t.thumbnailUrl)
                put("durationSeconds", t.durationSeconds)
            })
        }
        return arr.toString()
    }

    private fun serializeQueries(snapshot: List<String>): String {
        val arr = JSONArray()
        for (q in snapshot) {
            arr.put(q)
        }
        return arr.toString()
    }

    private fun load() {
        runCatching {
            val recents = parseTracks(prefs.getString(KEY_RECENTS, "[]") ?: "[]")
            _recentlyPlayed.value = recents
            val searchRaw = prefs.getString(KEY_SEARCH_RECENTS, null)
            if (searchRaw != null) {
                val parsed = parseSearchQueries(searchRaw)
                _searchRecents.value = parsed
                /* Rewrite the migrated layout (query strings) once so legacy track
                   JSON payloads never round-trip again. */
                saveQueriesAsync(parsed)
            }
        }
    }

    /* Accepts the current string-array layout and the retired track-object layout;
       object entries are read as their title so old installs keep a usable query
       instead of crashing or showing nothing. */
    private fun parseSearchQueries(raw: String): List<String> {
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val value = when (val item = arr.opt(i)) {
                is String -> item
                is JSONObject -> item.optString("title", "")
                else -> ""
            }
            val cleaned = value.trim()
            if (cleaned.isNotEmpty() && out.none { it.equals(cleaned, ignoreCase = true) }) {
                out.add(cleaned)
            }
        }
        return out.take(MAX_ITEMS)
    }

    private fun parseTracks(raw: String): List<Track> {
        val arr = JSONArray(raw)
        val out = ArrayList<Track>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            out.add(
                Track(
                    id = obj.optString("id"),
                    url = obj.optString("url"),
                    title = obj.optString("title"),
                    artist = obj.optString("artist"),
                    thumbnailUrl = obj.optString("thumbnailUrl"),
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
        private const val MAX_ITEMS = 30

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
    private var job: Job? = null
    private var generation = 0L

    fun schedule(snapshot: T) {
        synchronized(lock) {
            pending = snapshot
            if (job?.isActive == true) return
            val gen = generation
            job = scope.launch {
                delay(COALESCE_DELAY_MS)
                val latest: T
                synchronized(lock) {
                    if (gen != generation) return@launch
                    latest = pending ?: return@launch
                    pending = null
                    job = null
                }
                writeIfCurrent(latest, gen, commit = false)
            }
        }
    }

    /* Drop any pending snapshot and invalidate a write already in flight;
       the caller persists the replacement state itself (clear commit). */
    fun cancelPending() {
        synchronized(lock) {
            generation++
            pending = null
            job?.cancel()
            job = null
        }
    }

    private fun writeIfCurrent(snapshot: T, gen: Long, commit: Boolean) {
        val raw = runCatching { serialize(snapshot) }.getOrNull() ?: return
        synchronized(lock) {
            if (gen != generation) return
            /* persist() under the lock keeps check-and-write atomic against
               a concurrent cancelPending; apply() is a memory update plus a
               queued disk write. */
            runCatching { persist(raw, commit) }
        }
    }

    companion object {
        private const val COALESCE_DELAY_MS = 500L
    }
}
