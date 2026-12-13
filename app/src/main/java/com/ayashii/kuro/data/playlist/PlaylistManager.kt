package com.ayashii.kuro.data.playlist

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
import java.util.UUID

data class Playlist(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAt: Long = System.currentTimeMillis(),
    val tracks: List<Track> = emptyList(),
    val remoteId: String? = null,
    /* Fingerprint of the account a synced (remoteId) playlist belongs to.
       Null for local playlists and for synced playlists stored before
       owner tagging existed. */
    val ownerFingerprint: String? = null
)

class PlaylistManager private constructor(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val ioScope = CoroutineScope(Dispatchers.IO.limitedParallelism(1) + SupervisorJob())
    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists.asStateFlow()

    /* False until the on-disk playlist index has been read once. UI holds its
       empty state behind this flag so a cold start does not flash "No Playlists"
       for the frame(s) before the async load lands. */
    private val _isLoaded = MutableStateFlow(false)
    val isLoaded: StateFlow<Boolean> = _isLoaded.asStateFlow()

    private val _watchLaterTracks = MutableStateFlow<List<Track>>(emptyList())
    val watchLaterTracks: StateFlow<List<Track>> = _watchLaterTracks.asStateFlow()

    /* Collection writes are coalesced per collection (efficiency audit
       #13): a burst of mutations serializes only the latest snapshot once
       per window and persists with apply(). commit() is reserved for the
       logout/account-switch clear and the other-account purge on load,
       which flush immediately so synced rows cannot resurrect. */
    private val playlistsWriter = CoalescedSnapshotWriter<List<Playlist>>(
        scope = ioScope,
        serialize = ::serializePlaylists,
        persist = { raw, commit ->
            if (commit) {
                prefs.edit().putString(KEY_PLAYLISTS, raw).commit()
            } else {
                prefs.edit().putString(KEY_PLAYLISTS, raw).apply()
            }
        }
    )
    private val watchLaterWriter = CoalescedSnapshotWriter<List<Track>>(
        scope = ioScope,
        serialize = ::serializeWatchLater,
        persist = { raw, commit ->
            if (commit) {
                prefs.edit().putString(KEY_WATCH_LATER, raw).commit()
            } else {
                prefs.edit().putString(KEY_WATCH_LATER, raw).apply()
            }
        }
    )

    init {
        ioScope.launch {
            loadPlaylists()
            loadWatchLater()
        }
    }

    /* Corrupt-store quarantine (finding 13): preserve the raw unparseable
       value under a backup key before any later save overwrites it, so the
       data stays recoverable instead of being silently replaced by an
       empty library. Only the first corrupt copy is kept. */
    private fun quarantineCorruptValue(backupKey: String, raw: String) {
        runCatching {
            if (!prefs.contains(backupKey)) {
                prefs.edit().putString(backupKey, raw).apply()
            }
        }
    }

    @Synchronized
    private fun loadPlaylists() {
        val raw = prefs.getString(KEY_PLAYLISTS, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            val list = mutableListOf<Playlist>()
            var droppedOtherAccount = false
            for (i in 0 until arr.length()) {
                val pObj = arr.optJSONObject(i) ?: continue
                val id = pObj.optString("id", UUID.randomUUID().toString())
                val name = pObj.optString("name", "Playlist")
                val createdAt = pObj.optLong("createdAt", System.currentTimeMillis())
                val remoteId = pObj.optString("remoteId", "").takeIf { it.isNotBlank() }
                val ownerFingerprint = pObj.optString("ownerFingerprint", "").takeIf { it.isNotBlank() }
                /* A synced playlist tagged with another (or no longer signed
                   in) account must never surface in this session, even if a
                   logout clear did not reach disk before process death.
                   Untagged legacy rows are kept; the logout/switch clear and
                   sync reconciliation remove them going forward. */
                if (remoteId != null && ownerFingerprint != null &&
                    ownerFingerprint != currentAccountFingerprint()
                ) {
                    droppedOtherAccount = true
                    continue
                }

                val tracksArr = pObj.optJSONArray("tracks") ?: JSONArray()
                val tracks = mutableListOf<Track>()
                for (j in 0 until tracksArr.length()) {
                    val tObj = tracksArr.optJSONObject(j) ?: continue
                    tracks.add(
                        Track(
                            id = tObj.optString("id"),
                            url = tObj.optString("url"),
                            title = tObj.optString("title"),
                            artist = tObj.optString("artist"),
                            thumbnailUrl = tObj.optString("thumbnailUrl"),
                            durationSeconds = tObj.optLong("durationSeconds", 0L)
                        )
                    )
                }
                list.add(Playlist(id = id, name = name, createdAt = createdAt, tracks = tracks, remoteId = remoteId, ownerFingerprint = ownerFingerprint))
            }
            if (!prefs.contains(KEY_WATCH_LATER)) {
                val legacyWatchLater = list.firstOrNull { it.name == "Putar Nanti" && it.remoteId == null }
                if (legacyWatchLater != null) {
                    _watchLaterTracks.value = legacyWatchLater.tracks
                    saveWatchLater(legacyWatchLater.tracks)
                    val migratedList = mergeInMemoryPlaylists(list.filter { it.id != legacyWatchLater.id })
                    _playlists.value = migratedList
                    savePlaylists(migratedList)
                    return
                }
            }
            _playlists.value = mergeInMemoryPlaylists(list)
            if (droppedOtherAccount) {
                /* Purge the other account's rows from disk too, not just
                   from memory. Flush immediately with commit: this is the
                   same security boundary as the logout clear. */
                savePlaylists(_playlists.value, flushCommit = true)
            }
        } catch (_: Exception) {
            quarantineCorruptValue(KEY_PLAYLISTS_BACKUP, raw)
            _playlists.value = mergeInMemoryPlaylists(emptyList())
        } finally {
            /* A mutation made while this load was in flight scheduled a
               coalesced write of its pre-load snapshot; point that pending
               write at the merged list so it cannot persist the stale copy
               over the playlists just read from disk. No-op when nothing is
               pending (the common cold start writes nothing). */
            playlistsWriter.replacePendingIfPresent(ArrayList(_playlists.value))
            _isLoaded.value = true
        }
    }

    /* Playlists created (or synced) while the initial disk read was in flight are
       not part of the parsed snapshot yet; keep them ahead of the loaded rows
       instead of replacing the live list with the stale disk copy. */
    @Synchronized
    private fun mergeInMemoryPlaylists(loaded: List<Playlist>): List<Playlist> {
        val live = _playlists.value
        if (live.isEmpty()) return loaded
        val result = ArrayList<Playlist>(live.size + loaded.size)
        result.addAll(live)
        for (p in loaded) {
            val duplicate = result.any { existing ->
                existing.id == p.id ||
                    (!p.remoteId.isNullOrBlank() && existing.remoteId == p.remoteId)
            }
            if (!duplicate) result.add(p)
        }
        return result
    }

    private fun currentAccountFingerprint(): String? = runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountFingerprint()
    }.getOrNull()

    private fun savePlaylists(list: List<Playlist>, flushCommit: Boolean = false) {
        _playlists.value = list
        val snapshot = ArrayList(list)
        if (flushCommit) {
            /* Logout / purge flush point: write now with commit, superseding
               any coalesced snapshot that still contains synced rows. Runs
               on ioScope like every other write, so callers on the main
               thread never serialize the library inline. */
            playlistsWriter.writeNow(snapshot, commit = true)
        } else {
            playlistsWriter.schedule(snapshot)
        }
    }

    private fun serializePlaylists(snapshot: List<Playlist>): String {
        val arr = JSONArray()
        for (p in snapshot) {
            val pObj = JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("createdAt", p.createdAt)
                if (!p.remoteId.isNullOrBlank()) {
                    put("remoteId", p.remoteId)
                }
                if (!p.ownerFingerprint.isNullOrBlank()) {
                    put("ownerFingerprint", p.ownerFingerprint)
                }
                val tArr = JSONArray()
                for (t in p.tracks) {
                    val tObj = JSONObject().apply {
                        put("id", t.id)
                        put("url", t.url)
                        put("title", t.title)
                        put("artist", t.artist)
                        put("thumbnailUrl", t.thumbnailUrl)
                        put("durationSeconds", t.durationSeconds)
                    }
                    tArr.put(tObj)
                }
                put("tracks", tArr)
            }
            arr.put(pObj)
        }
        return arr.toString()
    }

    @Synchronized
    private fun loadWatchLater() {
        val raw = prefs.getString(KEY_WATCH_LATER, null) ?: return
        try {
            val arr = JSONArray(raw)
            val list = mutableListOf<Track>()
            for (i in 0 until arr.length()) {
                val tObj = arr.optJSONObject(i) ?: continue
                list.add(
                    Track(
                        id = tObj.optString("id"),
                        url = tObj.optString("url"),
                        title = tObj.optString("title"),
                        artist = tObj.optString("artist"),
                        thumbnailUrl = tObj.optString("thumbnailUrl"),
                        durationSeconds = tObj.optLong("durationSeconds", 0L)
                    )
                )
            }
            _watchLaterTracks.value = list
        } catch (_: Exception) {
            quarantineCorruptValue(KEY_WATCH_LATER_BACKUP, raw)
            _watchLaterTracks.value = emptyList()
        }
        /* Same stale-snapshot guard as loadPlaylists. */
        watchLaterWriter.replacePendingIfPresent(ArrayList(_watchLaterTracks.value))
    }

    private fun saveWatchLater(list: List<Track>) {
        _watchLaterTracks.value = list
        watchLaterWriter.schedule(ArrayList(list))
    }

    private fun serializeWatchLater(snapshot: List<Track>): String {
        val arr = JSONArray()
        for (t in snapshot) {
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    put("url", t.url)
                    put("title", t.title)
                    put("artist", t.artist)
                    put("thumbnailUrl", t.thumbnailUrl)
                    put("durationSeconds", t.durationSeconds)
                }
            )
        }
        return arr.toString()
    }

    @Synchronized
    fun isTrackInWatchLater(trackId: String): Boolean {
        return _watchLaterTracks.value.any { it.id == trackId }
    }

    @Synchronized
    fun toggleWatchLater(track: Track): Boolean {
        val current = _watchLaterTracks.value.toMutableList()
        val exists = current.any { it.id == track.id }
        return if (exists) {
            current.removeAll { it.id == track.id }
            saveWatchLater(current)
            false
        } else {
            current.add(0, track)
            saveWatchLater(current)
            true
        }
    }

    @Synchronized
    fun removeFromWatchLater(trackId: String) {
        val current = _watchLaterTracks.value.filter { it.id != trackId }
        saveWatchLater(current)
    }

    /* Contract: only pass playlists whose remote fetch succeeded. An empty
       track list here means the remote playlist is verified empty and will
       replace the local copy; a playlist whose fetch failed must be omitted
       from the list so its existing local copy is preserved untouched. */
    @Synchronized
    fun upsertSyncedPlaylists(remotePlaylists: List<Triple<String, String, List<Track>>>) {
        if (remotePlaylists.isEmpty()) return
        val current = _playlists.value.toMutableList()
        applySyncedUpserts(current, remotePlaylists)
        savePlaylists(current)
    }

    /* Full reconciliation for a sync that enumerated the account's playlists
       completely: synced playlists absent from the remote list were deleted
       (or un-saved) on the account and are removed locally too. Local
       playlists (no remoteId) are never touched. Only call this with a
       verified-complete enumeration; a partial/failed sync must use
       upsertSyncedPlaylists so missing rows are not mistaken for deletions. */
    @Synchronized
    fun reconcileSyncedPlaylists(remotePlaylists: List<Triple<String, String, List<Track>>>) {
        val remoteIds = remotePlaylists.mapTo(HashSet()) { it.first }
        val current = _playlists.value
            .filter { it.remoteId.isNullOrBlank() || it.remoteId in remoteIds }
            .toMutableList()
        applySyncedUpserts(current, remotePlaylists)
        savePlaylists(current)
    }

    /* Logout / account switch: drop every synced playlist. Local playlists
       the user created on this device and Watch Later stay. This is a flush
       point: the filtered list is written immediately with commit(),
       superseding any coalesced snapshot still holding synced rows, so an
       earlier mutation cannot resurrect them after the clear. */
    @Synchronized
    fun clearSyncedPlaylists() {
        val current = _playlists.value.filter { it.remoteId.isNullOrBlank() }
        if (current.size != _playlists.value.size) {
            savePlaylists(current, flushCommit = true)
        }
    }

    private fun applySyncedUpserts(
        current: MutableList<Playlist>,
        remotePlaylists: List<Triple<String, String, List<Track>>>
    ) {
        val owner = currentAccountFingerprint()
        for ((remoteId, title, tracks) in remotePlaylists) {
            val existingIdx = current.indexOfFirst { it.remoteId == remoteId }
            if (existingIdx != -1) {
                val existing = current[existingIdx]
                current[existingIdx] = existing.copy(
                    name = title.ifBlank { existing.name },
                    tracks = tracks,
                    ownerFingerprint = owner ?: existing.ownerFingerprint
                )
            } else {
                current.add(
                    Playlist(
                        id = UUID.randomUUID().toString(),
                        name = title.ifBlank { "YouTube Music Playlist" },
                        createdAt = System.currentTimeMillis(),
                        tracks = tracks,
                        remoteId = remoteId,
                        ownerFingerprint = owner
                    )
                )
            }
        }
    }

    @Synchronized
    fun createPlaylist(name: String): Playlist {
        val trimmed = name.trim().ifBlank { "Playlist Baru" }
        val newPlaylist = Playlist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            createdAt = System.currentTimeMillis(),
            tracks = emptyList()
        )
        val current = _playlists.value.toMutableList()
        current.add(0, newPlaylist)
        savePlaylists(current)
        return newPlaylist
    }

    /* Creates a playlist with all tracks in one mutation and one persist
       (finding 25). Saving a large browse playlist previously called
       addTrackToPlaylist per track, queueing a full-library serialization
       per track. Duplicate ids (within the batch) are dropped, matching
       addTrackToPlaylist's per-track dedupe. */
    @Synchronized
    fun createPlaylistWithTracks(name: String, tracks: List<Track>): Playlist {
        val trimmed = name.trim().ifBlank { "Playlist Baru" }
        val seenIds = HashSet<String>()
        val deduped = tracks.filter { seenIds.add(it.id) }
        val newPlaylist = Playlist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            createdAt = System.currentTimeMillis(),
            tracks = deduped
        )
        val current = _playlists.value.toMutableList()
        current.add(0, newPlaylist)
        savePlaylists(current)
        return newPlaylist
    }

    @Synchronized
    fun deletePlaylist(playlistId: String) {
        val current = _playlists.value.filter { it.id != playlistId }
        savePlaylists(current)
    }

    @Synchronized
    fun renamePlaylist(playlistId: String, newName: String) {
        val trimmed = newName.trim().ifBlank { "Playlist" }
        val current = _playlists.value.map {
            if (it.id == playlistId) it.copy(name = trimmed) else it
        }
        savePlaylists(current)
    }

    @Synchronized
    fun addTrackToPlaylist(playlistId: String, track: Track): Boolean {
        val current = _playlists.value.toMutableList()
        val index = current.indexOfFirst { it.id == playlistId }
        if (index == -1) return false

        val p = current[index]
        if (p.tracks.any { it.id == track.id }) return false

        val newTracks = p.tracks.toMutableList().apply { add(track) }
        current[index] = p.copy(tracks = newTracks)
        savePlaylists(current)
        return true
    }

    @Synchronized
    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        val current = _playlists.value.toMutableList()
        val index = current.indexOfFirst { it.id == playlistId }
        if (index == -1) return

        val p = current[index]
        val newTracks = p.tracks.filter { it.id != trackId }
        current[index] = p.copy(tracks = newTracks)
        savePlaylists(current)
    }

    companion object {
        private const val PREF_NAME = "kuro_playlists"
        private const val KEY_PLAYLISTS = "playlist_data"
        private const val KEY_WATCH_LATER = "watch_later_tracks"
        private const val KEY_PLAYLISTS_BACKUP = "playlist_data_corrupt_backup"
        private const val KEY_WATCH_LATER_BACKUP = "watch_later_tracks_corrupt_backup"

        @Volatile
        private var INSTANCE: PlaylistManager? = null

        fun getInstance(context: Context): PlaylistManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: PlaylistManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}

/* Coalescing snapshot writer (efficiency audit #13): bursts of mutations to
   one collection serialize and persist only the latest snapshot, once per
   [COALESCE_DELAY_MS] window measured from the first pending mutation, so
   staleness is bounded by the window instead of growing with the burst.
   Ordinary writes use apply(); commit is reserved for flush points the
   caller marks (logout / security clears).
   A generation counter guards ordering: writeNow bumps it, so a delayed
   writer holding an older snapshot can never overwrite a newer immediate
   write (e.g. resurrect rows a logout clear just removed). */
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

    /* Swap the pending snapshot without scheduling a new write; used after
       the initial disk load merges in-memory mutations. */
    fun replacePendingIfPresent(snapshot: T) {
        synchronized(lock) {
            if (pending != null) pending = snapshot
        }
    }

    /* Immediate write on the writer scope, superseding any pending
       coalesced snapshot. */
    fun writeNow(snapshot: T, commit: Boolean) {
        val gen: Long
        synchronized(lock) {
            generation++
            gen = generation
            pending = null
            job?.cancel()
            job = null
        }
        scope.launch { writeIfCurrent(snapshot, gen, commit) }
    }

    private fun writeIfCurrent(snapshot: T, gen: Long, commit: Boolean) {
        val raw = runCatching { serialize(snapshot) }.getOrNull() ?: return
        synchronized(lock) {
            if (gen != generation) return
            /* persist() under the lock keeps check-and-write atomic against
               a concurrent superseding write; apply() is a memory update
               plus a queued disk write, and commit() only happens on the
               rare flush paths. */
            runCatching { persist(raw, commit) }
        }
    }

    companion object {
        private const val COALESCE_DELAY_MS = 500L
    }
}
