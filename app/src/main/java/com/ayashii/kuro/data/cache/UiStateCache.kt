package com.ayashii.kuro.data.cache

import android.content.Context
import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.Track
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class UiSnapshot(
    val lastPage: Int = 0,
    val isPlayerExpanded: Boolean = false,
    val homeSections: List<HomeSection> = emptyList(),
    val trendingTracks: List<Track> = emptyList(),
    val savedAtMs: Long = 0L
)

object UiStateCache {

    private const val SNAPSHOT_FILE = "kuro_ui_snapshot.json"
    private const val MAX_SECTIONS = 12
    private const val MAX_TRACKS_PER_SECTION = 20
    private const val MAX_TRENDING = 40
    /* Minimum interval between disk writes when events arrive in bursts.*/
    private const val MIN_SAVE_INTERVAL_MS = 2_000L

    private val saveLock = Any()
    private var lastSavedAtMs: Long = 0L
    /* Serialized pending save: null when no save is queued.*/
    private var pendingSave: UiSnapshot? = null
    private var pendingEpoch: Long = 0L
    private var flushThread: Thread? = null
    /* Bumped when the snapshot is cleared (logout / account switch). Saves
       captured under an older epoch are dropped instead of writing the
       previous account's personalized home back to disk after the delete. */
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

                val secArr = JSONArray()
                for (sec in snapshot.homeSections.take(MAX_SECTIONS)) {
                    secArr.put(JSONObject().apply {
                        put("title", sec.title)
                        put("subtitle", sec.subtitle)
                        put("layoutType", sec.layoutType.name)
                        if (!sec.headerAvatarUrl.isNullOrBlank()) put("headerAvatarUrl", sec.headerAvatarUrl)
                        if (!sec.browseId.isNullOrBlank()) put("browseId", sec.browseId)
                        put("tracks", tracksToJson(sec.tracks.take(MAX_TRACKS_PER_SECTION)))
                    })
                }
                put("homeSections", secArr)
                put("trendingTracks", tracksToJson(snapshot.trendingTracks.take(MAX_TRENDING)))
            }
            val file = File(context.cacheDir, SNAPSHOT_FILE)
            val tmp = File(context.cacheDir, "$SNAPSHOT_FILE.tmp")
            synchronized(this) {
                if (saveEpoch != epoch) return@runCatching
                tmp.writeText(root.toString())
                if (!tmp.renameTo(file)) {
                    file.writeText(root.toString())
                    tmp.delete()
                }
            }
        }
    }

    fun loadSnapshot(context: Context): UiSnapshot? {
        return runCatching {
            val file = File(context.cacheDir, SNAPSHOT_FILE)
            if (!file.exists()) return null
            val raw = synchronized(this) { file.readText() }
            val root = JSONObject(raw)
            val secArr = root.optJSONArray("homeSections") ?: JSONArray()
            val sections = ArrayList<HomeSection>(secArr.length())
            for (i in 0 until secArr.length()) {
                val obj = secArr.optJSONObject(i) ?: continue
                val layoutName = obj.optString("layoutType", "")
                val layoutType = runCatching {
                    com.ayashii.kuro.data.model.HomeSectionType.valueOf(layoutName)
                }.getOrDefault(com.ayashii.kuro.data.model.HomeSectionType.SQUARE_CAROUSEL)
                sections.add(
                    HomeSection(
                        title = obj.optString("title", ""),
                        subtitle = obj.optString("subtitle", ""),
                        tracks = jsonToTracks(obj.optJSONArray("tracks")),
                        layoutType = layoutType,
                        headerAvatarUrl = obj.optString("headerAvatarUrl", "").takeIf { it.isNotBlank() },
                        browseId = obj.optString("browseId", "").takeIf { it.isNotBlank() }
                    )
                )
            }
            val trending = jsonToTracks(root.optJSONArray("trendingTracks"))
            UiSnapshot(
                lastPage = root.optInt("lastPage", 0),
                isPlayerExpanded = root.optBoolean("isPlayerExpanded", false),
                homeSections = sections,
                trendingTracks = trending,
                savedAtMs = root.optLong("savedAtMs", 0L)
            )
        }.getOrNull()
    }

    private fun tracksToJson(tracks: List<Track>): JSONArray {
        val arr = JSONArray()
        for (t in tracks) {
            arr.put(JSONObject().apply {
                put("id", t.id)
                put("url", t.url)
                put("title", t.title)
                put("artist", t.artist)
                put("thumbnailUrl", t.thumbnailUrl)
                put("durationSeconds", t.durationSeconds)
                if (!t.browseId.isNullOrBlank()) put("browseId", t.browseId)
                if (!t.playlistId.isNullOrBlank()) put("playlistId", t.playlistId)
            })
        }
        return arr
    }

    private fun jsonToTracks(arr: JSONArray?): List<Track> {
        if (arr == null) return emptyList()
        val list = ArrayList<Track>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            list.add(
                Track(
                    id = obj.optString("id"),
                    url = obj.optString("url"),
                    title = obj.optString("title"),
                    artist = obj.optString("artist"),
                    thumbnailUrl = obj.optString("thumbnailUrl"),
                    durationSeconds = obj.optLong("durationSeconds", 0L),
                    browseId = obj.optString("browseId", "").takeIf { it.isNotBlank() },
                    playlistId = obj.optString("playlistId", "").takeIf { it.isNotBlank() }
                )
            )
        }
        return list
    }
}
