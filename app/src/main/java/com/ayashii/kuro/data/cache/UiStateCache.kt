package com.ayashii.kuro.data.cache

import android.content.Context
import com.ayashii.kuro.data.JsonGuard
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.Track
import com.ayashii.kuro.widget.sanitizedPersistedTrackUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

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
    private var flushThread: Thread? = null
    /* Bumped when the snapshot is cleared (logout / account switch) or
       re-bound to a new account on login. Saves captured under an older
       epoch are dropped instead of writing the previous account's
       personalized home back to disk after the delete/re-tag. */
    @Volatile
    private var epoch: Long = 0L

    fun clearSnapshot(context: Context) {
        synchronized(saveLock) {
            epoch += 1
            pendingSave = null
            lastSavedAtMs = 0L
        }
        runCatching {
            synchronized(this) {
                File(context.cacheDir, SNAPSHOT_FILE).delete()
                File(context.cacheDir, "$SNAPSHOT_FILE.tmp").delete()
            }
        }
    }

    /* Login from an anonymous session keeps the cached home; durably
       re-tag an anonymous snapshot to the current account (without
       clearing it) so a later switch -- even one interrupted by process
       death -- drops it as that account's data. A snapshot tagged with
       a different account, or a legacy untagged one that cannot be
       attributed, is deleted instead. Pending saves from before the
       login are invalidated via the epoch bump. */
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
                when {
                    root == null || storedFingerprint == null ->
                        file.delete()
                    storedFingerprint == currentFingerprint -> Unit
                    storedFingerprint.isEmpty() -> {
                        root?.put("accountFp", currentFingerprint)
                        if (root != null) {
                            /* Reviewer B3 L2: this re-tag rewrites the
                               stored JSON verbatim, so strip any legacy
                               signed googlevideo track URL first instead
                               of re-persisting it. */
                            sanitizeSnapshotTrackUrls(root)
                            writeSnapshotFile(context, root.toString())
                        }
                    }
                    else -> file.delete()
                }
            }
        }
    }

    fun saveSnapshot(context: Context, snapshot: UiSnapshot) {
        val saveEpoch = epoch
        val enqueued: Boolean
        synchronized(saveLock) {
            /* Throttle: skip writing when a snapshot was persisted very recently and*/
            /* nothing newer is queued; otherwise coalesce into a single pending save.*/
            val now = System.currentTimeMillis()
            if (pendingSave == null && now - lastSavedAtMs < MIN_SAVE_INTERVAL_MS) {
                pendingSave = snapshot
                pendingEpoch = saveEpoch
                enqueueFlushLocked(context)
                enqueued = false
            } else {
                enqueued = true
            }
        }
        if (enqueued) {
            writeSnapshotNow(context, snapshot, saveEpoch)
            synchronized(saveLock) {
                lastSavedAtMs = System.currentTimeMillis()
                pendingSave = null
            }
        }
    }

    private fun enqueueFlushLocked(context: Context) {
        if (flushThread?.isAlive == true) return
        val wakeAtMs = lastSavedAtMs + MIN_SAVE_INTERVAL_MS
        flushThread = Thread {
            try {
                val waitMs = wakeAtMs - System.currentTimeMillis()
                if (waitMs > 0) Thread.sleep(waitMs)
                val pendingWithEpoch = synchronized(saveLock) {
                    val p = pendingSave
                    val e = pendingEpoch
                    pendingSave = null
                    if (p == null) null else Pair(p, e)
                } ?: return@Thread
                writeSnapshotNow(context, pendingWithEpoch.first, pendingWithEpoch.second)
                synchronized(saveLock) { lastSavedAtMs = System.currentTimeMillis() }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            }
        }.also { it.isDaemon = true; it.start() }
    }

    private fun writeSnapshotNow(context: Context, snapshot: UiSnapshot, saveEpoch: Long) {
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
                writeSnapshotFile(context, root.toString())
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
                /* Account binding (finding 28): a snapshot tagged with
                   another account -- e.g. a switch interrupted by
                   process death before the clear ran -- or a legacy
                   untagged one is dropped, never shown. An anonymous
                   snapshot carries into the first login and is
                   re-tagged to that account here. */
                val currentFingerprint = currentAccountFingerprint()
                val storedFingerprint =
                    if (root.has("accountFp")) root.optString("accountFp", "") else null
                val attributable = when {
                    storedFingerprint == null -> false
                    storedFingerprint.isEmpty() -> true
                    else -> storedFingerprint == currentFingerprint
                }
                if (!attributable) {
                    file.delete()
                    return null
                }
                if (storedFingerprint != currentFingerprint.orEmpty()) {
                    runCatching {
                        root.put("accountFp", currentFingerprint.orEmpty())
                        /* Reviewer B3 L2: this re-tag rewrites the
                           stored JSON verbatim, so strip any legacy
                           signed googlevideo track URL first instead
                           of re-persisting it. */
                        sanitizeSnapshotTrackUrls(root)
                        writeSnapshotFile(context, root.toString())
                    }
                }
                val secArr = root.optJSONArray("homeSections") ?: JSONArray()
                val sections = ArrayList<HomeSection>(
                    minOf(secArr.length(), MAX_SECTIONS)
                )
                for (i in 0 until minOf(secArr.length(), MAX_SECTIONS)) {
                    val obj = secArr.optJSONObject(i) ?: continue
                    val layoutName = obj.optString("layoutType", "")
                    val layoutType = runCatching {
                        com.ayashii.kuro.data.model.HomeSectionType.valueOf(layoutName)
                    }.getOrDefault(com.ayashii.kuro.data.model.HomeSectionType.SQUARE_CAROUSEL)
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
                    savedAtMs = root.optLong("savedAtMs", 0L),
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
        if (JsonGuard.depthExceeds(raw, MAX_JSON_DEPTH)) return null
        if (JsonGuard.nodeCountExceeds(raw, MAX_SNAPSHOT_JSON_NODES)) return null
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

    /* Reviewer B3 L2: sanitize the url field of every track entry in a
       stored snapshot that is about to be rewritten verbatim (account
       re-tag), mirroring jsonToTracks/tracksToJson. Non-object entries
       are left untouched rather than dropped, since this only edits
       the copy being re-persisted. */
    private fun sanitizeSnapshotTrackUrls(root: JSONObject) {
        fun sanitizeArray(arr: JSONArray?) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                obj.put(
                    "url",
                    sanitizedPersistedTrackUrl(
                        obj.optString("url"),
                        obj.optString("id").take(MAX_ID_LENGTH)
                    ).take(MAX_URL_LENGTH)
                )
            }
        }
        sanitizeArray(root.optJSONArray("trendingTracks"))
        val secArr = root.optJSONArray("homeSections") ?: return
        for (i in 0 until secArr.length()) {
            sanitizeArray(secArr.optJSONObject(i)?.optJSONArray("tracks"))
        }
    }

    private fun tracksToJson(tracks: List<Track>): JSONArray {
        val arr = JSONArray()
        for (t in tracks) {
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
        val count = minOf(arr.length(), maxTracks)
        val list = ArrayList<Track>(count)
        for (i in 0 until count) {
            val obj = arr.optJSONObject(i) ?: continue
            val trackId = obj.optString("id").take(MAX_ID_LENGTH)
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
