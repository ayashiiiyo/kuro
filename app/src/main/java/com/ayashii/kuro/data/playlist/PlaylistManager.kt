package com.ayashii.kuro.data.playlist

import android.content.Context
import android.content.SharedPreferences
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.model.Track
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
import org.json.JSONException
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch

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

    /* Durable synced-clear tombstone (finding 44): set (and committed) by
       clearSyncedPlaylists, cleared only by a playlist write that lands
       after the initial load has applied the clear. While set, the load
       drops every synced row found on disk, so a clear issued before the
       async load finished -- or interrupted by process death -- cannot
       let the previous account's synced playlists resurface. Read by the
       writer's persist lambda so the tombstone and the playlist snapshot
       it describes always land in the same editor. */
    @Volatile
    private var syncedClearTombstone: Boolean =
        prefs.getBoolean(KEY_SYNCED_CLEAR_TOMBSTONE, false)
    /* True when a clear arrived before the initial load completed: the
       load must drop synced disk rows even if the same account has since
       signed back in (fingerprint match alone would resurrect them).
       Guarded by this instance's monitor. */
    private var pendingSyncedClearForLoad = false
    /* A mutation made before the initial load finished must not persist
       its pre-load snapshot over the not-yet-read disk library (process
       death in that window would lose every stored local playlist).
       Such mutations only update memory; the load merges them and the
       merged list is persisted from loadPlaylists' finally block. */
    private var playlistsDirtyBeforeLoad = false

    /* Collection writes are coalesced per collection (efficiency audit
       #13): a burst of mutations serializes only the latest snapshot once
       per window and persists with apply(). commit() is reserved for the
       logout/account-switch clear and the other-account purge on load,
       which flush immediately so synced rows cannot resurrect. */
    private val playlistsWriter = CoalescedSnapshotWriter<List<Playlist>>(
        scope = ioScope,
        serialize = ::serializePlaylists,
        persist = { raw, commit ->
            val editor = prefs.edit()
                .putString(KEY_PLAYLISTS, raw)
                .putBoolean(KEY_SYNCED_CLEAR_TOMBSTONE, syncedClearTombstone)
            if (commit) editor.commit() else editor.apply()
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
            scrubExistingBackups()
            loadPlaylists()
            loadWatchLater()
        }
    }

    /* Corrupt-store quarantine (finding 13): preserve the raw unparseable
       value under a backup key before any later save overwrites it, so the
       data stays recoverable instead of being silently replaced by an
       empty library. Only the first corrupt copy is kept.
       Reviewer B4 L2: the backup is permanent, so a legacy signed
       googlevideo URL inside the raw value is scrubbed out first
       (structure preserved for recovery); a backup written verbatim
       by an older build is scrubbed in place the next time this runs.
       Reviewer B5: that next quarantine may never come, so
       scrubExistingBackups below also scrubs any pre-existing
       backup proactively at init. */
    private fun quarantineCorruptValue(backupKey: String, raw: String) {
        runCatching {
            val existing = prefs.getString(backupKey, null)
            if (existing == null) {
                prefs.edit()
                    .putString(backupKey, scrubGoogleVideoUrlsForBackup(raw))
                    .apply()
            } else {
                val scrubbed = scrubGoogleVideoUrlsForBackup(existing)
                if (scrubbed != existing) {
                    prefs.edit().putString(backupKey, scrubbed).apply()
                }
            }
        }
    }

    /* Reviewer B5: a backup written verbatim by an older build must
       not keep a signed googlevideo URL until some future corrupt
       value happens to quarantine again. Scrub both existing
       backups once at init, before the loads, on the same
       single-thread ioScope the quarantine path runs on. Cheap:
       an absent backup is one getString, a present one is one
       scan, and prefs are written only when a value actually
       changed. Each key is guarded separately (reviewer B6 minor):
       a failure reading or scrubbing one backup -- say a value
       stored under the wrong type -- must neither skip the other
       key nor lose its already-scrubbed value. */
    private fun scrubExistingBackups() {
        for (backupKey in listOf(KEY_PLAYLISTS_BACKUP, KEY_WATCH_LATER_BACKUP)) {
            runCatching {
                val existing = prefs.getString(backupKey, null)
                if (existing != null) {
                    val scrubbed = scrubGoogleVideoUrlsForBackup(existing)
                    if (scrubbed != existing) {
                        prefs.edit().putString(backupKey, scrubbed).apply()
                    }
                }
            }
        }
    }

    /* Guarded parse for the on-disk playlist / Watch Later arrays
       (run-2 L7). The stored value is normally written by this class,
       but a corrupt or tampered prefs value must not crash or OOM the
       initial load: org.json recurses per nesting level, so a deeply
       nested value overflows the stack (StackOverflowError is an Error,
       which the loaders' catch (Exception) never stopped), and a flat
       flood of tiny nodes amplifies into a huge DOM. JsonGuard bounds
       depth (the real format nests 4 deep: array > playlist > tracks >
       track) and JsonGuard's node scan bounds node count before
       JSONArray materializes anything; the parse still catches
       StackOverflowError as defense in depth. Null means "treat as
       corrupt": callers throw into their existing quarantine path, so
       the raw value is preserved under the backup key exactly as for
       an unparseable value. */
    private fun parseLocalJsonArray(raw: String): JSONArray? {
        if (raw.isBlank() ||
            JsonGuard.exceeds(raw, MAX_LOCAL_JSON_DEPTH, MAX_LOCAL_JSON_NODES)
        ) return null
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            null
        }
    }

    @Synchronized
    private fun loadPlaylists() {
        val raw = prefs.getString(KEY_PLAYLISTS, "[]") ?: "[]"
        try {
            /* Null = unparseable or over the depth/node caps; throwing
               routes it into the same quarantine path below. */
            val arr = parseLocalJsonArray(raw)
                ?: throw JSONException("Stored playlists rejected by JSON guard")
            val list = mutableListOf<Playlist>()
            var droppedOtherAccount = false
            /* A clear that beat this load (or a tombstone left by a clear
               interrupted by process death) drops every synced disk row,
               whatever account is signed in now. */
            val dropAllSynced = pendingSyncedClearForLoad || syncedClearTombstone
            for (i in 0 until arr.length()) {
                val pObj = arr.optJSONObject(i) ?: continue
                val id = pObj.optString("id", UUID.randomUUID().toString())
                    .take(MAX_STORED_TRACK_ID_LENGTH)
                val name = cappedPlaylistName(pObj.optString("name", "Playlist"), "Playlist")
                val createdAt = pObj.optLong("createdAt", System.currentTimeMillis())
                /* Run-3 #12: identifier fields are length-capped on
                   load too, so a legacy/tampered value cannot be
                   re-persisted unbounded. An over-long remoteId is
                   dropped, which makes the row local -- the owning
                   account's next sync re-creates the synced row. */
                val remoteId = pObj.optString("remoteId", "")
                    .takeIf { it.isNotBlank() && it.length <= MAX_STORED_TRACK_ID_LENGTH }
                val ownerFingerprint = pObj.optString("ownerFingerprint", "")
                    .takeIf { it.isNotBlank() }
                    ?.take(MAX_STORED_TRACK_ID_LENGTH)
                /* A synced playlist must never surface for an account it
                   does not belong to, even if a logout clear did not reach
                   disk before process death. That includes untagged rows
                   (finding 44): a remoteId means the row came from some
                   account, and with no owner tag there is no account it
                   can be safely attributed to -- the owning account's
                   next sync re-creates it, tagged. Local playlists
                   (no remoteId) are never dropped here. */
                if (remoteId != null && (dropAllSynced ||
                        ownerFingerprint == null ||
                        ownerFingerprint != currentAccountFingerprint())
                ) {
                    droppedOtherAccount = true
                    continue
                }

                val tracksArr = pObj.optJSONArray("tracks") ?: JSONArray()
                val tracks = mutableListOf<Track>()
                for (j in 0 until tracksArr.length()) {
                    val tObj = tracksArr.optJSONObject(j) ?: continue
                    /* Run-3 #12: field caps on load as well; a track
                       with a blank/over-long id is dropped. */
                    cappedStoredTrack(
                        Track(
                            id = tObj.optString("id"),
                            /* Reviewer B3 L2: a legacy signed googlevideo
                               URL stored by an older build is replaced by
                               the watch URL (or empty) on load, so it is
                               neither used nor re-persisted on save. */
                            url = sanitizedPersistedTrackUrl(
                                tObj.optString("url"), tObj.optString("id")
                            ),
                            title = tObj.optString("title"),
                            artist = tObj.optString("artist"),
                            thumbnailUrl = tObj.optString("thumbnailUrl"),
                            durationSeconds = tObj.optLong("durationSeconds", 0L)
                        )
                    )?.let { tracks.add(it) }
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
                    if (droppedOtherAccount || dropAllSynced) {
                        /* The clear has now been applied to disk rows;
                           purge them and retire the tombstone. */
                        pendingSyncedClearForLoad = false
                        syncedClearTombstone = false
                        savePlaylists(migratedList, flushCommit = true)
                    } else {
                        savePlaylists(migratedList)
                    }
                    return
                }
            }
            _playlists.value = mergeInMemoryPlaylists(list)
            if (droppedOtherAccount || dropAllSynced) {
                /* Purge the dropped rows from disk too, not just from
                   memory, and retire the tombstone now that the clear
                   has been applied to the loaded snapshot. Flush
                   immediately with commit: this is the same security
                   boundary as the logout clear. (Async writeNow is safe
                   here: if the process dies first, the tombstone /
                   fingerprint filter re-applies on the next load.) */
                pendingSyncedClearForLoad = false
                syncedClearTombstone = false
                savePlaylists(_playlists.value, flushCommit = true)
            }
        } catch (_: Exception) {
            quarantineCorruptValue(KEY_PLAYLISTS_BACKUP, raw)
            _playlists.value = mergeInMemoryPlaylists(emptyList())
            if (pendingSyncedClearForLoad || syncedClearTombstone) {
                pendingSyncedClearForLoad = false
                syncedClearTombstone = false
                savePlaylists(_playlists.value, flushCommit = true)
            }
        } finally {
            /* Persist the merged list if anything mutated while this load
               was in flight (those mutations deliberately did not write
               their pre-load snapshot). No-op on a plain cold start. */
            if (playlistsDirtyBeforeLoad) {
                playlistsDirtyBeforeLoad = false
                playlistsWriter.schedule(ArrayList(_playlists.value))
            }
            _isLoaded.value = true
        }
    }

    /* Playlists created (or synced) while the initial disk read was in flight are
       not part of the parsed snapshot yet; keep them ahead of the loaded rows
       instead of replacing the live list with the stale disk copy. */
    @Synchronized
    private fun mergeInMemoryPlaylists(loaded: List<Playlist>): List<Playlist> {
        /* Live rows created/synced while the load was in flight survive
           the merge, but a live synced row that is untagged or belongs
           to another account (e.g. synced just before a switch whose
           clear has not run yet) must not. Rows synced after a clear
           are tagged with the current account and pass. */
        val currentFingerprint = currentAccountFingerprint()
        val live = _playlists.value.filter { playlist ->
            playlist.remoteId.isNullOrBlank() ||
                (playlist.ownerFingerprint != null &&
                    playlist.ownerFingerprint == currentFingerprint)
        }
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
        if (!_isLoaded.value && !flushCommit) {
            playlistsDirtyBeforeLoad = true
            return
        }
        val snapshot = ArrayList(list)
        if (flushCommit) {
            /* Purge flush point: write now with commit, superseding any
               coalesced snapshot that still contains synced rows. Runs
               on ioScope like every other write, so callers on the main
               thread never serialize the library inline. */
            playlistsWriter.writeNow(snapshot, commit = true)
        } else {
            playlistsWriter.schedule(snapshot)
        }
    }

    /* Finding 25 residual: every name entering the whole-library store
       is capped in the manager, whatever the caller (dialog, rename,
       browse save, remote sync title) already enforced. */
    private fun cappedPlaylistName(name: String, fallback: String): String =
        name.trim().take(MAX_PLAYLIST_NAME_LENGTH)
            .ifBlank { fallback.trim().take(MAX_PLAYLIST_NAME_LENGTH) }
            .ifBlank { "Playlist" }

    /* Run-3 #12 write-side library budget. The load guard
       (parseLocalJsonArray) rejects over MAX_LOCAL_JSON_NODES, about
       38k stored tracks, and quarantines the whole library; writes
       therefore stop safely below it: at most
       MAX_TOTAL_STORED_TRACKS tracks across all playlists (13 JSON
       nodes each, ~390k nodes) plus a playlist-count cap for the
       per-playlist overhead and an estimated serialized-size cap so
       bloated fields cannot bloat SharedPreferences either. Field
       caps mirror MusicRepository.sanitizeTrack. Mutations that
       would exceed the budget are refused/truncated without
       touching the existing library (see each mutation); a legacy
       library already over budget is grandfathered dimension by
       dimension -- non-growing mutations still apply, growing ones
       do not -- so it can shrink back under the budget instead of
       being frozen or dropped. No new UI: refusals reuse the
       existing return values. */
    private fun cappedStoredTrack(track: Track): Track? {
        if (track.id.isBlank() || track.id.length > MAX_STORED_TRACK_ID_LENGTH) {
            return null
        }
        val cappedUrl = if (track.url.length <= MAX_STORED_TRACK_URL_LENGTH) {
            track.url
        } else {
            "https://www.youtube.com/watch?v=${track.id}"
        }
        val cappedTitle = track.title.take(MAX_STORED_TRACK_TITLE_LENGTH)
        val cappedArtist = track.artist.take(MAX_STORED_TRACK_ARTIST_LENGTH)
        val cappedThumbnailUrl = if (
            track.thumbnailUrl.length <= MAX_STORED_TRACK_URL_LENGTH
        ) {
            track.thumbnailUrl
        } else {
            ""
        }
        /* The common case (already within every cap) returns the same
           instance instead of an identical copy; serialization of the
           whole library calls this per track. Values are unchanged,
           including fields copy() would have carried over verbatim. */
        if (cappedUrl == track.url && cappedTitle == track.title &&
            cappedArtist == track.artist &&
            cappedThumbnailUrl == track.thumbnailUrl
        ) {
            return track
        }
        return track.copy(
            url = cappedUrl,
            title = cappedTitle,
            artist = cappedArtist,
            thumbnailUrl = cappedThumbnailUrl
        )
    }

    private fun cappedStoredTracks(tracks: List<Track>): List<Track> =
        tracks.mapNotNull { cappedStoredTrack(it) }

    /* Upper-bound JSON node count of serializePlaylists output:
       root array + 13 per playlist (object, up to 6 keys, up to 6
       values including the tracks array) + 13 per track (object,
       6 keys, 6 values). */
    private fun estimatedLibraryNodes(playlists: List<Playlist>): Long =
        1L + playlists.sumOf { 13L + 13L * it.tracks.size }

    private fun estimatedTrackChars(track: Track): Long =
        128L + track.id.length + track.url.length + track.title.length +
            track.artist.length + track.thumbnailUrl.length

    /* Estimated serialized size: field lengths plus fixed JSON
       overhead per playlist/track. Escaping can expand individual
       characters, so this bounds bloat approximately; the node
       estimate above is the exact loadability bound. */
    private fun estimatedLibraryChars(playlists: List<Playlist>): Long =
        playlists.sumOf { playlist ->
            256L + playlist.id.length + playlist.name.length +
                (playlist.remoteId?.length ?: 0) +
                (playlist.ownerFingerprint?.length ?: 0) +
                playlist.tracks.sumOf { estimatedTrackChars(it) }
        }

    private fun libraryWithinBudget(
        candidate: List<Playlist>,
        current: List<Playlist>
    ): Boolean {
        val candidateTracks = candidate.sumOf { it.tracks.size }
        val currentTracks = current.sumOf { it.tracks.size }
        return candidateTracks <= maxOf(MAX_TOTAL_STORED_TRACKS, currentTracks) &&
            candidate.size <= maxOf(MAX_STORED_PLAYLISTS, current.size) &&
            estimatedLibraryNodes(candidate) <=
                maxOf(MAX_LIBRARY_NODE_BUDGET, estimatedLibraryNodes(current)) &&
            estimatedLibraryChars(candidate) <=
                maxOf(MAX_LIBRARY_ESTIMATED_CHARS, estimatedLibraryChars(current))
    }

    private fun watchLaterWithinBudget(
        candidate: List<Track>,
        current: List<Track>
    ): Boolean =
        candidate.size <= maxOf(MAX_TOTAL_STORED_TRACKS, current.size) &&
            candidate.sumOf { estimatedTrackChars(it) } <= maxOf(
                MAX_LIBRARY_ESTIMATED_CHARS,
                current.sumOf { estimatedTrackChars(it) }
            )

    private fun serializePlaylists(snapshot: List<Playlist>): String {
        /* Run-3 #12 last-resort guard: never persist a library the
           load guard would quarantine as corrupt. Throwing makes
           the coalesced writer skip this snapshot and keep the
           previous on-disk library; mutation budgets keep this
           unreachable except for a legacy library already near the
           load cap, which writes again once it shrinks. */
        require(estimatedLibraryNodes(snapshot) <= MAX_SERIALIZABLE_NODES) {
            "Playlist library exceeds the loadable size budget"
        }
        val arr = JSONArray()
        for (p in snapshot) {
            val remoteId = p.remoteId?.takeIf {
                it.isNotBlank() && it.length <= MAX_STORED_TRACK_ID_LENGTH
            }
            val ownerFingerprint = p.ownerFingerprint
                ?.takeIf { it.isNotBlank() }
                ?.take(MAX_STORED_TRACK_ID_LENGTH)
            val pObj = JSONObject().apply {
                put("id", p.id.take(MAX_STORED_TRACK_ID_LENGTH))
                put("name", p.name.take(MAX_PLAYLIST_NAME_LENGTH))
                put("createdAt", p.createdAt)
                if (remoteId != null) {
                    put("remoteId", remoteId)
                }
                if (ownerFingerprint != null) {
                    put("ownerFingerprint", ownerFingerprint)
                }
                val tArr = JSONArray()
                for (rawTrack in p.tracks) {
                    /* Run-3 #12: field caps at the write boundary
                       too, whatever path produced the snapshot. */
                    val t = cappedStoredTrack(rawTrack) ?: continue
                    val tObj = JSONObject().apply {
                        put("id", t.id)
                        /* Reviewer B3 L2: never write a signed
                           googlevideo URL back to disk, even if an
                           in-memory track still carries one. */
                        put("url", sanitizedPersistedTrackUrl(t.url, t.id))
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
            /* Same guard + quarantine routing as loadPlaylists. */
            val arr = parseLocalJsonArray(raw)
                ?: throw JSONException("Stored Watch Later rejected by JSON guard")
            val list = mutableListOf<Track>()
            for (i in 0 until arr.length()) {
                val tObj = arr.optJSONObject(i) ?: continue
                /* Run-3 #12: same field caps as loadPlaylists. */
                cappedStoredTrack(
                    Track(
                        id = tObj.optString("id"),
                        /* Reviewer B3 L2: same legacy signed-URL
                           sanitization as loadPlaylists. */
                        url = sanitizedPersistedTrackUrl(
                            tObj.optString("url"), tObj.optString("id")
                        ),
                        title = tObj.optString("title"),
                        artist = tObj.optString("artist"),
                        thumbnailUrl = tObj.optString("thumbnailUrl"),
                        durationSeconds = tObj.optLong("durationSeconds", 0L)
                    )
                )?.let { list.add(it) }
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
        /* Run-3 #12: same last-resort loadability guard as
           serializePlaylists (13 nodes per track + root array). */
        require(1L + 13L * snapshot.size <= MAX_SERIALIZABLE_NODES) {
            "Watch Later exceeds the loadable size budget"
        }
        val arr = JSONArray()
        for (rawTrack in snapshot) {
            val t = cappedStoredTrack(rawTrack) ?: continue
            arr.put(
                JSONObject().apply {
                    put("id", t.id)
                    /* Reviewer B3 L2: see serializePlaylists. */
                    put("url", sanitizedPersistedTrackUrl(t.url, t.id))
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
            /* Run-3 #12: field-capped, and refused (existing list
               untouched) when Watch Later is at its budget. False
               here means "not added"; callers already ignore the
               distinction and no new UI is invented. */
            val capped = cappedStoredTrack(track) ?: return false
            val candidate = ArrayList<Track>(current.size + 1).apply {
                add(capped)
                addAll(current)
            }
            if (!watchLaterWithinBudget(candidate, current)) return false
            saveWatchLater(candidate)
            true
        }
    }

    @Synchronized
    fun removeFromWatchLater(trackId: String) {
        /* No-op guard: target absent, so skip the list rebuild, the
           StateFlow emission and the scheduled persist. Final state
           is identical. */
        if (_watchLaterTracks.value.none { it.id == trackId }) return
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
        /* Synced rows must always carry an owner (finding 44): without a
           signed-in account there is nobody to attribute them to, and an
           untagged row would be dropped on the next load anyway. */
        if (currentAccountFingerprint() == null) return
        val current = _playlists.value.toMutableList()
        applySyncedUpserts(current, remotePlaylists)
        retireTombstoneIfLoaded()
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
        if (currentAccountFingerprint() == null) return
        val remoteIds = remotePlaylists.mapTo(HashSet()) { it.first }
        val current = _playlists.value
            .filter { it.remoteId.isNullOrBlank() || it.remoteId in remoteIds }
            .toMutableList()
        applySyncedUpserts(current, remotePlaylists)
        retireTombstoneIfLoaded()
        savePlaylists(current)
    }

    /* A sync landing after the initial load supersedes an earlier clear:
       the rows it writes are the current account's, so the tombstone can
       retire with that write. Before the load, the tombstone must stay
       until the load has applied the clear to the disk rows; retiring it
       early would let those rows resurrect if the process died. */
    private fun retireTombstoneIfLoaded() {
        if (_isLoaded.value) {
            pendingSyncedClearForLoad = false
            syncedClearTombstone = false
        }
    }

    /* Logout / account switch: drop every synced playlist. Local playlists
       the user created on this device and Watch Later stay.
       Durable and load-aware (finding 44):
       - the tombstone is committed first, so even process death before
         anything else lands makes the next load drop synced disk rows;
       - if the initial load has not finished, the in-memory list is not
         the whole library, so playlist_data is NOT overwritten here
         (that would delete not-yet-loaded local playlists); the load
         applies the clear to the disk rows and purge-commits;
       - once loaded, the filtered list is commit()ed synchronously
         (awaited) before this returns, superseding any coalesced
         snapshot still holding synced rows. The snapshot and the
         writer enqueue (generation bump + pending supersede) happen
         under this monitor -- the same monitor every playlist
         mutation holds while scheduling its write -- so the two are
         atomic against mutations (run-2 M2): a pending write at
         enqueue time predates the snapshot and is contained in it,
         and a mutation after the enqueue schedules on the new
         generation, so this clear can never supersede a newer local
         mutation and drop it from disk. Only the await happens
         outside the monitor (below). */
    fun clearSyncedPlaylists() {
        val writeLatch: CountDownLatch? = synchronized(this) {
            syncedClearTombstone = true
            runCatching {
                prefs.edit().putBoolean(KEY_SYNCED_CLEAR_TOMBSTONE, true).commit()
            }
            if (!_isLoaded.value) {
                pendingSyncedClearForLoad = true
                _playlists.value = _playlists.value.filter { it.remoteId.isNullOrBlank() }
                null
            } else {
                val current = _playlists.value.filter { it.remoteId.isNullOrBlank() }
                _playlists.value = current
                playlistsWriter.enqueueWriteNow(ArrayList(current), commit = true)
            }
        }
        /* Await outside the monitor: the writer runs on the single-thread
           ioScope, whose init coroutine may still need this monitor for
           loadWatchLater -- holding it while awaiting would deadlock.
           Enqueueing under the monitor above cannot deadlock the same
           way: it only queues the write, and the queued write itself
           never needs this monitor. */
        if (writeLatch != null) {
            playlistsWriter.awaitWrite(writeLatch)
        }
    }

    private fun applySyncedUpserts(
        current: MutableList<Playlist>,
        remotePlaylists: List<Triple<String, String, List<Track>>>
    ) {
        val owner = currentAccountFingerprint()
            ?.take(MAX_STORED_TRACK_ID_LENGTH)
        for ((remoteId, title, tracks) in remotePlaylists) {
            /* Run-3 #12: an over-long remoteId cannot be stored
               faithfully, so that playlist is skipped entirely
               rather than recorded under a truncated id that would
               never match again. */
            if (remoteId.isBlank() ||
                remoteId.length > MAX_STORED_TRACK_ID_LENGTH
            ) {
                continue
            }
            val cappedTracks = cappedStoredTracks(tracks)
            val existingIdx = current.indexOfFirst { it.remoteId == remoteId }
            val candidate = ArrayList(current)
            if (existingIdx != -1) {
                val existing = current[existingIdx]
                candidate[existingIdx] = existing.copy(
                    name = cappedPlaylistName(title, existing.name),
                    tracks = cappedTracks,
                    ownerFingerprint = owner ?: existing.ownerFingerprint
                )
            } else {
                candidate.add(
                    Playlist(
                        id = UUID.randomUUID().toString(),
                        name = cappedPlaylistName(title, "YouTube Music Playlist"),
                        createdAt = System.currentTimeMillis(),
                        tracks = cappedTracks,
                        remoteId = remoteId,
                        ownerFingerprint = owner
                    )
                )
            }
            /* Run-3 #12: all-or-nothing per synced playlist. One
               that would push the library over budget is skipped
               whole -- never truncated into a partial copy that
               looks like server truth, and an existing local copy
               is preserved untouched -- while the remaining
               playlists in the same sync still apply. The next
               sync retries it once the library has room. */
            if (libraryWithinBudget(candidate, current)) {
                current.clear()
                current.addAll(candidate)
            }
        }
    }

    @Synchronized
    fun createPlaylist(name: String): Playlist {
        val trimmed = cappedPlaylistName(name, "Playlist Baru")
        val newPlaylist = Playlist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            createdAt = System.currentTimeMillis(),
            tracks = emptyList()
        )
        val current = _playlists.value.toMutableList()
        val candidate = ArrayList<Playlist>(current.size + 1).apply {
            add(newPlaylist)
            addAll(current)
        }
        /* Run-3 #12: at the playlist/node/size budget the new
           playlist is returned unstored instead of pushing the
           library past what load can read back; existing playlists
           are untouched. Only reachable with thousands of
           playlists or a library already at budget. */
        if (libraryWithinBudget(candidate, current)) {
            savePlaylists(candidate)
        }
        return newPlaylist
    }

    /* Creates a playlist with all tracks in one mutation and one persist
       (finding 25). Saving a large browse playlist previously called
       addTrackToPlaylist per track, queueing a full-library serialization
       per track. Duplicate ids (within the batch) are dropped, matching
       addTrackToPlaylist's per-track dedupe. */
    @Synchronized
    fun createPlaylistWithTracks(name: String, tracks: List<Track>): Playlist {
        val trimmed = cappedPlaylistName(name, "Playlist Baru")
        val current = _playlists.value
        /* Run-3 #12: tracks are field-capped/deduped, then taken
           in order only while the whole library stays within
           budget (truncated save, existing library untouched).
           Running totals keep this linear instead of re-measuring
           the library per track. If even the empty playlist would
           exceed the budget, it is returned unstored, matching
           createPlaylist. */
        val trackLimit = maxOf(
            MAX_TOTAL_STORED_TRACKS,
            current.sumOf { it.tracks.size }
        )
        val nodeLimit = maxOf(
            MAX_LIBRARY_NODE_BUDGET,
            estimatedLibraryNodes(current)
        )
        val charLimit = maxOf(
            MAX_LIBRARY_ESTIMATED_CHARS,
            estimatedLibraryChars(current)
        )
        var totalTracks = current.sumOf { it.tracks.size }
        var totalNodes = estimatedLibraryNodes(current) + 13L
        var totalChars = estimatedLibraryChars(current) + 256L +
            trimmed.length + 36L
        val seenIds = HashSet<String>()
        val keptTracks = ArrayList<Track>()
        if (current.size + 1 <= maxOf(MAX_STORED_PLAYLISTS, current.size) &&
            totalNodes <= nodeLimit && totalChars <= charLimit
        ) {
            for (track in tracks) {
                val capped = cappedStoredTrack(track) ?: continue
                if (!seenIds.add(capped.id)) continue
                val trackChars = estimatedTrackChars(capped)
                if (totalTracks + 1 > trackLimit ||
                    totalNodes + 13L > nodeLimit ||
                    totalChars + trackChars > charLimit
                ) {
                    break
                }
                keptTracks.add(capped)
                totalTracks++
                totalNodes += 13L
                totalChars += trackChars
            }
            val newPlaylist = Playlist(
                id = UUID.randomUUID().toString(),
                name = trimmed,
                createdAt = System.currentTimeMillis(),
                tracks = keptTracks
            )
            val candidate = ArrayList<Playlist>(current.size + 1).apply {
                add(newPlaylist)
                addAll(current)
            }
            savePlaylists(candidate)
            return newPlaylist
        }
        return Playlist(
            id = UUID.randomUUID().toString(),
            name = trimmed,
            createdAt = System.currentTimeMillis(),
            tracks = emptyList()
        )
    }

    @Synchronized
    fun deletePlaylist(playlistId: String) {
        /* No-op guard: unknown id leaves the library untouched
           instead of re-emitting and re-persisting it unchanged. */
        if (_playlists.value.none { it.id == playlistId }) return
        val current = _playlists.value.filter { it.id != playlistId }
        savePlaylists(current)
    }

    @Synchronized
    fun renamePlaylist(playlistId: String, newName: String) {
        val existing = _playlists.value.firstOrNull { it.id == playlistId }
            ?: return
        val trimmed = cappedPlaylistName(newName, "Playlist")
        if (existing.name == trimmed) return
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

        /* Run-3 #12: field-capped, and refused (false, library
           untouched) when the library is at budget. */
        val capped = cappedStoredTrack(track) ?: return false
        val newTracks = p.tracks.toMutableList().apply { add(capped) }
        val candidate = ArrayList(current)
        candidate[index] = p.copy(tracks = newTracks)
        if (!libraryWithinBudget(candidate, current)) return false
        savePlaylists(candidate)
        return true
    }

    @Synchronized
    fun removeTrackFromPlaylist(playlistId: String, trackId: String) {
        val current = _playlists.value.toMutableList()
        val index = current.indexOfFirst { it.id == playlistId }
        if (index == -1) return

        val p = current[index]
        if (p.tracks.none { it.id == trackId }) return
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
        private const val KEY_SYNCED_CLEAR_TOMBSTONE = "synced_clear_tombstone"
        private const val MAX_PLAYLIST_NAME_LENGTH = 100
        /* Local-JSON guard caps (see parseLocalJsonArray). Depth 32 is
           8x the real format's nesting; the JsonGuard node cap is half
           the old structural-token budget (nodes run at roughly half
           the token count) and, at ~13 nodes per stored track, still
           admits ~38k tracks -- far beyond a realistic library --
           while bounding DOM growth from a corrupt/tampered value. */
        private const val MAX_LOCAL_JSON_DEPTH = 32
        private const val MAX_LOCAL_JSON_NODES = 500_000
        /* Run-3 #12 write-side budget (see libraryWithinBudget):
           30,000 tracks + 2,000 playlists is at most ~416k JSON
           nodes, safely under the 500,000-node load guard, and the
           estimated-size cap bounds field bloat. The serialize
           hard bound sits just under the load guard so a legacy
           over-budget library still writes until it would become
           unloadable. */
        private const val MAX_TOTAL_STORED_TRACKS = 30_000
        private const val MAX_STORED_PLAYLISTS = 2_000
        private const val MAX_LIBRARY_NODE_BUDGET = 450_000L
        private const val MAX_LIBRARY_ESTIMATED_CHARS = 16L * 1024 * 1024
        private const val MAX_SERIALIZABLE_NODES = 490_000L
        /* Stored-track field caps, mirroring
           MusicRepository.sanitizeTrack. */
        private const val MAX_STORED_TRACK_ID_LENGTH = 256
        private const val MAX_STORED_TRACK_TITLE_LENGTH = 512
        private const val MAX_STORED_TRACK_ARTIST_LENGTH = 256
        private const val MAX_STORED_TRACK_URL_LENGTH = 2_048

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

    /* Like writeNow, but returns a latch the caller can await (see
       awaitWrite) until the write has landed or been superseded by a
       newer write, which then owns durability. Split into enqueue +
       await so a caller can make the enqueue -- the generation bump
       and pending-snapshot supersede -- atomic with its own lock
       (clearSyncedPlaylists holds the manager monitor, which every
       playlist mutation also needs before it can schedule, so no
       newer pending write can slip in and be superseded), then await
       outside that lock. Enqueue itself never blocks on the writer
       scope: scope.launch only queues the write. */
    fun enqueueWriteNow(snapshot: T, commit: Boolean): CountDownLatch {
        val gen: Long
        synchronized(lock) {
            generation++
            gen = generation
            pending = null
            job?.cancel()
            job = null
        }
        val latch = CountDownLatch(1)
        scope.launch {
            try {
                writeIfCurrent(snapshot, gen, commit)
            } finally {
                latch.countDown()
            }
        }
        return latch
    }

    /* Blocks until an enqueueWriteNow write has landed. Must not be
       called from the writer scope itself, nor while holding a lock
       the writer scope may need (see clearSyncedPlaylists). */
    fun awaitWrite(latch: CountDownLatch) {
        runCatching { latch.await() }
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
