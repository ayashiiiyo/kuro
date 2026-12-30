package com.ayashii.kuro.data.cache

import android.content.Context
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.widget.sanitizedPersistedTrackUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class UiSnapshot(
    val lastPage: Int = 0,
    val isPlayerExpanded: Boolean = false,
    val homeSections: List<HomeSection> = emptyList(),
    val trendingTracks: List<Track> = emptyList(),
    val savedAtMs: Long = 0L,
    /* Fingerprint of the account whose personalized home this is;
       null = anonymous session. Captured by the caller when the
       snapshot is taken, persisted with it, and checked on load. */
    val accountFingerprint: String? = null
)

object UiStateCache {

    private const val SNAPSHOT_FILE = "kuro_ui_snapshot.json"
    private const val MAX_SECTIONS = 12
    private const val MAX_TRACKS_PER_SECTION = 20
    private const val MAX_TRENDING = 40
    /* Load/save bounds (finding 33): counts alone did not bound the file,
       because server-supplied string fields were persisted verbatim and
       the whole file was readText()'d and parsed on every startup. With
       the string caps below a maximal legitimate snapshot (12x20 + 40
       tracks) stays well under the file cap. */
    private const val MAX_SNAPSHOT_BYTES = 2 * 1024 * 1024
    private const val MAX_ID_LENGTH = 512
    private const val MAX_TEXT_LENGTH = 512
    private const val MAX_URL_LENGTH = 2048
    private const val MAX_JSON_DEPTH = 32
    /* JsonGuard node budget for the snapshot DOM, on top of the
       byte and depth caps: the byte cap alone admits hundreds of
       thousands of tiny objects/arrays inside 2 MB, which
       JSONObject would materialize before the section/track count
       caps can apply. Half the old { [ , : token budget, which
       keeps the empty-object flood bound unchanged; a maximal
       legitimate snapshot (12 sections x 20 tracks + 40 trending,
       at the field caps) is roughly 5k nodes, below this. */
    private const val MAX_SNAPSHOT_JSON_NODES = 10_000
    /* Minimum interval between disk writes when events arrive in bursts.*/
    private const val MIN_SAVE_INTERVAL_MS = 2_000L

    private val saveLock = Any()
    private var lastSavedAtMs: Long = 0L
    /* Serialized pending save: null when no save is queued.*/
    private var pendingSave: UiSnapshot? = null
    private var pendingEpoch: Long = 0L
    private var pendingSeq: Long = 0L
    /* True while the flush thread owns pendingSave (sleeping until
       the throttle window ends, or writing). Guarded by saveLock and
       only cleared under it together with the pendingSave == null
       check, so a save can never land in a window where nobody is
       scheduled to flush it. */
    private var flushActive: Boolean = false
    /* Monotonic save sequence: a slower older write (immediate or
       flushed) can never overwrite a newer snapshot that already
       reached disk. nextSaveSeq is guarded by saveLock,
       lastWrittenSeq by this object's monitor (the file lock). */
    private var nextSaveSeq: Long = 0L
    private var lastWrittenSeq: Long = 0L
    /* Dirty-check: hash isi snapshot terakhir yang benar-benar
       ditulis (tanpa savedAtMs); snapshot identik tidak ditulis ulang. */
    private var lastWrittenContentHash: Int? = null
    /* Bumped when the snapshot is cleared (logout / account switch) or
       checked against a new account on login. Saves captured under an
       older epoch are dropped instead of writing the previous account's
       personalized home back to disk after the delete. */
    @Volatile
    private var epoch: Long = 0L

    fun clearSnapshot(context: Context) {
        synchronized(saveLock) {
            epoch += 1
            pendingSave = null
            lastSavedAtMs = 0L
        }
        synchronized(this) { lastWrittenContentHash = null }
        runCatching {
            synchronized(this) {
                File(context.cacheDir, SNAPSHOT_FILE).delete()
                File(context.cacheDir, "$SNAPSHOT_FILE.tmp").delete()
            }
        }
    }

    /* On login, only a snapshot already tagged with this exact account
       survives. An empty accountFp is never re-tagged to the account
       signing in: empty means "anonymous" but also "fingerprint capture
       failed while a previous account was signed in", and the two cannot
       be told apart, so inheriting it could hand the previous session's
       personalized home to the next account and then bless it as theirs.
       It is deleted instead; the home simply refetches. A snapshot
       tagged with a different account, or a legacy untagged one, is
       likewise deleted. Pending saves from before the login are
       invalidated via the epoch bump. */
    fun bindSnapshotToCurrentAccount(context: Context) {
        val currentFingerprint = currentAccountFingerprint() ?: return
        synchronized(saveLock) {
            epoch += 1
            pendingSave = null
        }
        runCatching {
            synchronized(this) {
                val file = File(context.cacheDir, SNAPSHOT_FILE)
                if (!file.exists()) return@runCatching
                val root = readSnapshotJson(file)
                val storedFingerprint = root?.let {
                    if (it.has("accountFp")) it.optString("accountFp", "") else null
                }
                if (storedFingerprint != currentFingerprint) {
                    file.delete()
                }
            }
        }
    }

    fun saveSnapshot(context: Context, snapshot: UiSnapshot) {
        val saveEpoch = epoch
        val immediateSeq: Long?
        synchronized(saveLock) {
            /* Throttle: inside the window (or while a flush is already
               scheduled/writing) every save coalesces into the single
               pending slot and the flush thread writes the latest one
               when the window ends. The old condition let the second
               save of a burst write immediately -- pendingSave != null
               fell into the immediate branch -- defeating the throttle
               and dropping the queued snapshot. Immediate writes now
               happen only outside the window with nothing pending. */
            val now = System.currentTimeMillis()
            if (flushActive || pendingSave != null ||
                now - lastSavedAtMs < MIN_SAVE_INTERVAL_MS
            ) {
                pendingSave = snapshot
                pendingEpoch = saveEpoch
                pendingSeq = ++nextSaveSeq
                enqueueFlushLocked(context)
                immediateSeq = null
            } else {
                /* Reserve the window before writing outside the lock,
                   so a concurrent save coalesces into pending instead
                   of also writing immediately and racing this one. */
                lastSavedAtMs = now
                immediateSeq = ++nextSaveSeq
            }
        }
        if (immediateSeq != null) {
            writeSnapshotNow(context, snapshot, saveEpoch, immediateSeq)
        }
    }

    /* Caller must hold saveLock. Starts the flush thread unless one
       already owns the pending slot; that thread loops until the
       slot is empty, so a save arriving while it writes is picked
       up after the next window instead of being lost. */
    private fun enqueueFlushLocked(context: Context) {
        if (flushActive) return
        flushActive = true
        Thread {
            try {
                var done = false
                while (!done) {
                    var waitMs = 0L
                    var toWrite: Triple<UiSnapshot, Long, Long>? = null
                    synchronized(saveLock) {
                        val pending = pendingSave
                        if (pending == null) {
                            flushActive = false
                            done = true
                        } else {
                            waitMs = lastSavedAtMs + MIN_SAVE_INTERVAL_MS -
                                System.currentTimeMillis()
                            if (waitMs <= 0L) {
                                toWrite = Triple(pending, pendingEpoch, pendingSeq)
                                pendingSave = null
                            }
                        }
                    }
                    if (done) break
                    if (waitMs > 0L) {
                        Thread.sleep(waitMs)
                        continue
                    }
                    val write = toWrite ?: continue
                    writeSnapshotNow(context, write.first, write.second, write.third)
                    synchronized(saveLock) {
                        lastSavedAtMs = System.currentTimeMillis()
                    }
                }
            } catch (_: InterruptedException) {
                synchronized(saveLock) { flushActive = false }
            } catch (_: Exception) {
                synchronized(saveLock) { flushActive = false }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun writeSnapshotNow(
        context: Context,
        snapshot: UiSnapshot,
        saveEpoch: Long,
        saveSeq: Long
    ) {
        if (saveEpoch != epoch) return
        runCatching {
            val root = JSONObject().apply {
                put("lastPage", snapshot.lastPage)
                put("isPlayerExpanded", snapshot.isPlayerExpanded)
                put("savedAtMs", System.currentTimeMillis())
                /* "" = anonymous; the key is always written so an absent
                   key unambiguously means a pre-binding legacy file. */
                put("accountFp", snapshot.accountFingerprint.orEmpty())

                val secArr = JSONArray()
                for (sec in snapshot.homeSections.take(MAX_SECTIONS)) {
                    secArr.put(JSONObject().apply {
                        put("title", sec.title.take(MAX_TEXT_LENGTH))
                        put("subtitle", sec.subtitle.take(MAX_TEXT_LENGTH))
                        put("layoutType", sec.layoutType.name)
                        if (!sec.headerAvatarUrl.isNullOrBlank()) {
                            put("headerAvatarUrl", sec.headerAvatarUrl.take(MAX_URL_LENGTH))
                        }
                        if (!sec.browseId.isNullOrBlank()) {
                            put("browseId", sec.browseId.take(MAX_ID_LENGTH))
                        }
                        put("tracks", tracksToJson(sec.tracks.take(MAX_TRACKS_PER_SECTION)))
                    })
                }
                put("homeSections", secArr)
                put("trendingTracks", tracksToJson(snapshot.trendingTracks.take(MAX_TRENDING)))
            }
            synchronized(this) {
                if (saveEpoch != epoch) return@runCatching
                if (saveSeq <= lastWrittenSeq) return@runCatching
                /* Recheck attribution at write time, under the same file
                   lock clearSnapshot deletes under: a snapshot captured
                   for a session that has since logged out or switched
                   (or captured with an empty fingerprint while an
                   account is in fact signed in) must not land on disk
                   after the clear, where a later load could inherit it. */
                if (snapshot.accountFingerprint.orEmpty() !=
                    currentAccountFingerprint().orEmpty()
                ) {
                    return@runCatching
                }
                val savedAt = root.remove("savedAtMs")
                val contentHash = root.toString().hashCode()
                root.put("savedAtMs", savedAt)
                if (contentHash == lastWrittenContentHash) {
                    lastWrittenSeq = saveSeq
                    return@runCatching
                }
                writeSnapshotFile(context, root.toString())
                lastWrittenContentHash = contentHash
                lastWrittenSeq = saveSeq
            }
        }
    }

    /* Caller must hold this object's monitor (file lock). */
    private fun writeSnapshotFile(context: Context, raw: String) {
        val file = File(context.cacheDir, SNAPSHOT_FILE)
        val tmp = File(context.cacheDir, "$SNAPSHOT_FILE.tmp")
        tmp.writeText(raw)
        if (!tmp.renameTo(file)) {
            file.writeText(raw)
            tmp.delete()
        }
    }

    fun loadSnapshot(context: Context): UiSnapshot? {
        return runCatching {
            val file = File(context.cacheDir, SNAPSHOT_FILE)
            if (!file.exists()) return null
            synchronized(this) {
                val root = readSnapshotJson(file) ?: run {
                    /* Oversized/corrupt: delete so it cannot crash or
                       bloat every subsequent startup. */
                    file.delete()
                    return null
                }
                /* Account binding (finding 28): a snapshot is shown only
                   when its tag exactly matches the current session --
                   the same account fingerprint, or empty while genuinely
                   signed out. Anything else is dropped, never shown and
                   never re-tagged: another account's snapshot (e.g. a
                   switch interrupted by process death before the clear
                   ran), a legacy untagged one, and an empty-tagged one
                   while an account is signed in (empty can mean the
                   fingerprint capture failed for a previous account, so
                   it must not be inherited by, or blessed as, this one). */
                val currentFingerprint = currentAccountFingerprint()
                val storedFingerprint =
                    if (root.has("accountFp")) root.optString("accountFp", "") else null
                val attributable = storedFingerprint != null &&
                    storedFingerprint == currentFingerprint.orEmpty()
                if (!attributable) {
                    file.delete()
                    return null
                }
                val secArr = root.optJSONArray("homeSections") ?: JSONArray()
                val sections = ArrayList<HomeSection>(
                    minOf(secArr.length(), MAX_SECTIONS)
                )
                /* Duplicate sections/tracks from a corrupt snapshot
                   crash keyed LazyColumns on every cold start; first
                   copy wins, matching the ViewModel's own
                   layout+title section dedupe. Scan past the cap so
                   dropped duplicates do not shrink the snapshot. */
                val seenSections = HashSet<String>()
                for (i in 0 until secArr.length()) {
                    if (sections.size >= MAX_SECTIONS) break
                    val obj = secArr.optJSONObject(i) ?: continue
                    val layoutName = obj.optString("layoutType", "")
                    val layoutType = runCatching {
                        com.ayashii.kuro.data.model.HomeSectionType.valueOf(layoutName)
                    }.getOrDefault(com.ayashii.kuro.data.model.HomeSectionType.SQUARE_CAROUSEL)
                    val sectionKey = layoutType.name + "\u0000" +
                        obj.optString("title", "").take(MAX_TEXT_LENGTH)
                            .trim().lowercase(Locale.ROOT)
                    if (!seenSections.add(sectionKey)) continue
                    sections.add(
                        HomeSection(
                            title = obj.optString("title", "").take(MAX_TEXT_LENGTH),
                            subtitle = obj.optString("subtitle", "").take(MAX_TEXT_LENGTH),
                            tracks = jsonToTracks(
                                obj.optJSONArray("tracks"), MAX_TRACKS_PER_SECTION
                            ),
                            layoutType = layoutType,
                            headerAvatarUrl = obj.optString("headerAvatarUrl", "")
                                .take(MAX_URL_LENGTH).takeIf { it.isNotBlank() },
                            browseId = obj.optString("browseId", "")
                                .take(MAX_ID_LENGTH).takeIf { it.isNotBlank() }
                        )
                    )
                }
                UiSnapshot(
                    lastPage = root.optInt("lastPage", 0),
                    isPlayerExpanded = root.optBoolean("isPlayerExpanded", false),
                    homeSections = sections,
                    trendingTracks = jsonToTracks(
                        root.optJSONArray("trendingTracks"), MAX_TRENDING
                    ),
                    /* A future timestamp (clock rollback / corrupt
                       value) reads as stale, not fresh until the
                       clock catches up. */
                    savedAtMs = root.optLong("savedAtMs", 0L)
                        .takeIf { it in 1..System.currentTimeMillis() } ?: 0L,
                    accountFingerprint = currentFingerprint
                )
            }
        }.getOrNull()
    }

    /* Bounded read + depth/node checks before parsing (finding 33).
       Caller must hold this object's monitor. Returns null for
       oversized, over-deep, over-budget, or unparseable files. */
    private fun readSnapshotJson(file: File): JSONObject? {
        if (file.length() > MAX_SNAPSHOT_BYTES) return null
        val raw = file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_SNAPSHOT_BYTES) return null
                out.write(buffer, 0, read)
            }
            out.toString(Charsets.UTF_8.name())
        }
        /* JsonGuard's scan, not a double-quote-only one: org.json also
           accepts single-quoted strings and comments, and a quote
           inside either could otherwise flip a naive scanner's state
           and hide real nesting/tokens from both checks. */
        if (JsonGuard.exceeds(raw, MAX_JSON_DEPTH, MAX_SNAPSHOT_JSON_NODES)) return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        } catch (_: StackOverflowError) {
            /* Defense in depth: the depth scan above should already
               have rejected anything deep enough to overflow. */
            null
        }
    }

    private fun currentAccountFingerprint(): String? = runCatching {
        com.ayashii.kuro.data.auth.AuthManager.getInstance().currentAccountFingerprint()
    }.getOrNull()

    private fun tracksToJson(tracks: List<Track>): JSONArray {
        val arr = JSONArray()
        for (t in tracks.filter { it.id.isNotBlank() && it.id != "null" }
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
                if (!t.browseId.isNullOrBlank()) put("browseId", t.browseId.take(MAX_ID_LENGTH))
                if (!t.playlistId.isNullOrBlank()) put("playlistId", t.playlistId.take(MAX_ID_LENGTH))
            })
        }
        return arr
    }

    private fun jsonToTracks(arr: JSONArray?, maxTracks: Int): List<Track> {
        if (arr == null) return emptyList()
        val list = ArrayList<Track>(minOf(arr.length(), maxTracks))
        val seenIds = HashSet<String>()
        for (i in 0 until arr.length()) {
            if (list.size >= maxTracks) break
            val obj = arr.optJSONObject(i) ?: continue
            val trackId = obj.optString("id").take(MAX_ID_LENGTH)
            /* Blank/"null" (JSON null coerced) and duplicate ids
               crash keyed LazyColumns; first copy wins. */
            if (trackId.isBlank() || trackId == "null" ||
                !seenIds.add(trackId)
            ) {
                continue
            }
            list.add(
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
                    durationSeconds = obj.optLong("durationSeconds", 0L),
                    browseId = obj.optString("browseId", "")
                        .take(MAX_ID_LENGTH).takeIf { it.isNotBlank() },
                    playlistId = obj.optString("playlistId", "")
                        .take(MAX_ID_LENGTH).takeIf { it.isNotBlank() }
                )
            )
        }
        return list
    }
}
