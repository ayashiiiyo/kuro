package com.ayashii.kuro.data.player

import androidx.media3.common.Player
import com.ayashii.kuro.data.model.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.ArrayList

interface IPlayerQueueManager {
    val queueState: StateFlow<List<Track>>
    val currentIndex: StateFlow<Int>
    val currentTrack: StateFlow<Track?>
    val repeatMode: StateFlow<Int>
    val isShuffle: StateFlow<Boolean>
    val consecutiveErrors: StateFlow<Int>

    fun setQueue(tracks: List<Track>, startIndex: Int = 0)
    fun playTrack(track: Track, newQueue: List<Track> = emptyList())
    fun playTrackAtIndex(index: Int)
    fun addToQueue(track: Track)
    fun addAllToQueue(
        tracks: List<Track>,
        maxQueueSize: Int = 200,
        minHistoryKeep: Int = 50
    ): Int
    fun removeFromQueue(index: Int): Boolean
    fun moveQueueItem(fromIndex: Int, toIndex: Int): Boolean
    fun clearUpcomingQueue()
    fun getNextTrack(userInitiated: Boolean, isErrorRecovery: Boolean = false): Track?
    fun getPreviousTrack(): Track?
    fun hasNext(): Boolean
    fun hasPrevious(): Boolean
    fun toggleShuffle()
    fun toggleRepeat()
    fun recordPlaybackSuccess()
    fun recordPlaybackFailure(): Int
    fun resetErrorCount()
}

object PlayerQueueManager : IPlayerQueueManager {

    /* Hard queue bound (audit run-2 #43): a remote/synced playlist is
       installed as a window of at most this many tracks around the track
       being played, keeping up to QUEUE_HISTORY_KEEP tracks before it and
       the upcoming side as far as the bound allows — the same window the
       persisted-queue restore already applies, so playing and cold-start
       restore behave identically. Queues at or under the bound (every
       realistic user playlist) are installed whole, untouched. */
    private const val MAX_QUEUE_SIZE = 1_000
    private const val QUEUE_HISTORY_KEEP = 50

    private val lock = Any()
    private val queue = ArrayList<Track>()
    private val playbackHistory = ArrayDeque<Int>()
    private val shuffleDeck = ArrayList<Int>()
    /* Shared random source for shuffle (guarded by `lock` at all call sites).*/
    private val rng = java.security.SecureRandom()
    @Volatile
    var sleepTimerEndOfTrack: Boolean = false

    /* Batch 2: the minute sleep timer lives here, not in the
       ViewModel. Swiping the app from recents clears the ViewModel
       while the foreground service keeps playing, which used to kill
       the timer and let music run all night. This object and the
       service share the process lifetime that actually matters.
       The service registers how to pause and how to tell whether
       playback is really playing; the UI only observes the flows. */
    private val sleepTimerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sleepTimerJob: Job? = null
    private var sleepTimerGeneration = 0L
    private val _sleepTimerMinutes = MutableStateFlow<Int?>(null)
    val sleepTimerMinutes: StateFlow<Int?> = _sleepTimerMinutes.asStateFlow()
    private val _sleepTimerEndOfTrackState = MutableStateFlow(false)
    val sleepTimerEndOfTrackState: StateFlow<Boolean> =
        _sleepTimerEndOfTrackState.asStateFlow()
    @Volatile
    private var sleepTimerExpiredListener: (() -> Unit)? = null
    @Volatile
    private var sleepTimerIsPlayingProvider: (() -> Boolean)? = null

    fun setSleepTimerHooks(
        isPlaying: (() -> Boolean)?,
        onExpired: (() -> Unit)?
    ) {
        sleepTimerIsPlayingProvider = isPlaying
        sleepTimerExpiredListener = onExpired
    }

    fun setSleepTimer(minutes: Int?, pauseAtEndOfTrack: Boolean = false) {
        synchronized(lock) {
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            val timerGeneration = ++sleepTimerGeneration
            sleepTimerEndOfTrack = pauseAtEndOfTrack
            _sleepTimerEndOfTrackState.value = pauseAtEndOfTrack
            if (pauseAtEndOfTrack || minutes == null || minutes <= 0) {
                _sleepTimerMinutes.value = null
                return
            }
            _sleepTimerMinutes.value = minutes
            sleepTimerJob = sleepTimerScope.launch {
                var remaining = minutes
                var consecutivePausedTicks = 0
                while (remaining > 0) {
                    delay(60_000L)
                    /* Cancel/re-set at the minute boundary must not
                       let this stale tick write minutes or expire. */
                    if (timerGeneration != sleepTimerGeneration) return@launch
                    /* A brief manual pause must not silently kill the
                       timer. Only two consecutive paused ticks
                       (2 minutes) release it, and a resume within
                       that grace period resets the counter. With no
                       provider registered (service not created yet)
                       assume playing rather than releasing early. */
                    val playing = sleepTimerIsPlayingProvider?.invoke() ?: true
                    if (!playing) {
                        consecutivePausedTicks += 1
                        if (consecutivePausedTicks >= 2) {
                            _sleepTimerMinutes.value = null
                            return@launch
                        }
                        continue
                    }
                    consecutivePausedTicks = 0
                    remaining -= 1
                    if (remaining > 0) {
                        _sleepTimerMinutes.value = remaining
                    } else {
                        _sleepTimerMinutes.value = null
                        _sleepTimerEndOfTrackState.value = false
                        sleepTimerEndOfTrack = false
                        sleepTimerExpiredListener?.invoke()
                    }
                }
            }
        }
    }

    fun cancelSleepTimer() {
        synchronized(lock) {
            sleepTimerGeneration += 1
            sleepTimerJob?.cancel()
            sleepTimerJob = null
            _sleepTimerMinutes.value = null
            _sleepTimerEndOfTrackState.value = false
            sleepTimerEndOfTrack = false
        }
    }

    private val _queueState = MutableStateFlow<List<Track>>(emptyList())
    override val queueState: StateFlow<List<Track>> = _queueState.asStateFlow()

    private val _currentIndex = MutableStateFlow<Int>(-1)
    override val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _currentTrack = MutableStateFlow<Track?>(null)
    override val currentTrack: StateFlow<Track?> = _currentTrack.asStateFlow()

    private val _repeatMode = MutableStateFlow<Int>(Player.REPEAT_MODE_OFF)
    override val repeatMode: StateFlow<Int> = _repeatMode.asStateFlow()

    private val _isShuffle = MutableStateFlow<Boolean>(false)
    override val isShuffle: StateFlow<Boolean> = _isShuffle.asStateFlow()

    private val _consecutiveErrors = MutableStateFlow<Int>(0)
    override val consecutiveErrors: StateFlow<Int> = _consecutiveErrors.asStateFlow()

    /* Invoked with the *new* current track (or null) right after the currently*/
    /* playing item is removed from the queue, so the service can restart*/
    /* playback immediately instead of leaving the removed audio running.*/
    @Volatile
    private var currentTrackRemovedListener: ((Track?) -> Unit)? = null

    fun setCurrentTrackRemovedListener(listener: ((Track?) -> Unit)?) {
        currentTrackRemovedListener = listener
    }

    fun getInstance(): PlayerQueueManager = this

    /**
     * Consistent multi-field snapshot (queue + index + current track) read under
     * `lock`, for callers that need the three values to correspond to the same
     * mutation. Individual StateFlow reads elsewhere remain atomic per-field
     * (StateFlow.value is a single atomic write), but are NOT consistent across
     * fields — use this method when cross-field consistency matters.
     */
    fun snapshotQueueConsistent(): Triple<List<Track>, Int, Track?> {
        synchronized(lock) {
            return Triple(_queueState.value, _currentIndex.value, _currentTrack.value)
        }
    }

    fun consumeSleepTimerEndOfTrack(): Boolean {
        synchronized(lock) {
            if (sleepTimerEndOfTrack) {
                sleepTimerEndOfTrack = false
                _sleepTimerEndOfTrackState.value = false
                return true
            }
            return false
        }
    }

    /**
     * Window [tracks] to at most [maxSize] entries around [anchorIndex]:
     * history before the anchor is trimmed first (keeping up to
     * [QUEUE_HISTORY_KEEP] previous tracks), the upcoming side is kept as
     * far as the bound allows. Returns the window and the anchor's index
     * inside it. Lists at or under the bound pass through whole.
     */
    private fun windowedQueue(
        tracks: List<Track>,
        anchorIndex: Int,
        maxSize: Int = MAX_QUEUE_SIZE
    ): Pair<List<Track>, Int> {
        if (tracks.isEmpty()) return tracks to -1
        val anchor = anchorIndex.coerceIn(0, tracks.size - 1)
        if (tracks.size <= maxSize) return tracks to anchor
        val windowStart = (anchor - QUEUE_HISTORY_KEEP)
            .coerceIn(0, tracks.size - maxSize)
        val window = tracks.subList(windowStart, windowStart + maxSize).toList()
        return window to (anchor - windowStart)
    }

    /**
     * Free one slot when the queue is at [MAX_QUEUE_SIZE] so a single
     * user-added/inserted track still fits without growing past the bound.
     * The oldest already-played track goes first; only when there is no
     * played history (current is first) is the farthest upcoming track
     * dropped instead. History/deck indices are remapped. Caller holds
     * `lock` and has checked the queue is non-empty.
     */
    private fun makeRoomForOneLocked() {
        if (queue.size < MAX_QUEUE_SIZE) return
        val current = _currentIndex.value
        val dropIndex = if (current > 0) 0 else queue.size - 1
        if (dropIndex == current) return
        queue.removeAt(dropIndex)
        if (dropIndex < current) {
            _currentIndex.value = current - 1
        }
        val remappedHistory = playbackHistory
            .filter { it != dropIndex }
            .map { if (it > dropIndex) it - 1 else it }
        playbackHistory.clear()
        playbackHistory.addAll(remappedHistory.compactValidIndices())
        val remappedDeck = shuffleDeck
            .filter { it != dropIndex }
            .map { if (it > dropIndex) it - 1 else it }
        shuffleDeck.clear()
        shuffleDeck.addAll(remappedDeck.compactValidIndices())
    }

    override fun setQueue(tracks: List<Track>, startIndex: Int) {
        synchronized(lock) {
            val (window, validIndex) = windowedQueue(tracks, startIndex)
            queue.clear()
            queue.addAll(window)
            playbackHistory.clear()
            _consecutiveErrors.value = 0
            if (queue.isEmpty()) {
                _currentIndex.value = -1
                _currentTrack.value = null
                shuffleDeck.clear()
            } else {
                _currentIndex.value = validIndex
                _currentTrack.value = queue[validIndex]
                shuffleDeck.clear()
                if (_isShuffle.value) {
                    shuffleDeck.addAll(generateFisherYatesDeck(queue.size, validIndex))
                }
            }
            _queueState.value = queue.toList()
        }
    }

    override fun playTrack(track: Track, newQueue: List<Track>) {
        synchronized(lock) {
            _consecutiveErrors.value = 0
            val isDifferentQueue = newQueue.size != queue.size ||
                newQueue.indices.any { newQueue[it].id != queue[it].id }
            if (newQueue.isNotEmpty() && isDifferentQueue) {
                /* Same bound as setQueue: an oversized remote/synced
                   playlist installs as a window around the played track.
                   If the track is not in the list it is appended after
                   the window, so the window leaves one slot for it. */
                /* Duplicate ids: prefer the exact instance the caller
                   picked, then the occurrence already current, and
                   only then the first match. indexOfFirst alone
                   always jumped to the first copy. */
                val exactAnchor = newQueue.indexOfFirst { it === track }
                val anchor = if (exactAnchor != -1) exactAnchor else {
                    val currentIdx = _currentIndex.value
                    if (currentIdx in newQueue.indices &&
                        newQueue[currentIdx].id == track.id &&
                        queue.getOrNull(currentIdx)?.id == track.id
                    ) currentIdx else newQueue.indexOfFirst { it.id == track.id }
                }
                val (window, windowAnchor) = if (anchor != -1) {
                    windowedQueue(newQueue, anchor)
                } else {
                    windowedQueue(newQueue, 0, MAX_QUEUE_SIZE - 1)
                }
                queue.clear()
                queue.addAll(window)
                playbackHistory.clear()
                if (anchor != -1) {
                    _currentIndex.value = windowAnchor
                    _currentTrack.value = queue[windowAnchor]
                } else {
                    queue.add(track)
                    _currentIndex.value = queue.size - 1
                    _currentTrack.value = track
                }
                shuffleDeck.clear()
                if (_isShuffle.value) {
                    shuffleDeck.addAll(generateFisherYatesDeck(queue.size, _currentIndex.value))
                }
            } else {
                val exactIdx = queue.indexOfFirst { it === track }
                val idx = if (exactIdx != -1) exactIdx else {
                    val currentIdx = _currentIndex.value
                    if (currentIdx in queue.indices &&
                        queue[currentIdx].id == track.id
                    ) currentIdx else queue.indexOfFirst { it.id == track.id }
                }
                if (idx != -1) {
                    jumpToIndexLocked(idx)
                } else if (queue.isEmpty()) {
                    queue.add(track)
                    _currentIndex.value = 0
                    _currentTrack.value = track
                    shuffleDeck.clear()
                } else {
                    /* At the bound, free a slot first (oldest played
                       track, else farthest upcoming) so repeated
                       insert-plays cannot grow the queue past it. */
                    makeRoomForOneLocked()
                    val insertIdx = (_currentIndex.value + 1).coerceIn(0, queue.size)
                    queue.add(insertIdx, track)
                    val remappedHistory = playbackHistory.map { if (it >= insertIdx) it + 1 else it }
                    playbackHistory.clear()
                    playbackHistory.addAll(remappedHistory)
                    if (_currentIndex.value in queue.indices) {
                        playbackHistory.addLast(_currentIndex.value)
                        if (playbackHistory.size > 200) playbackHistory.removeFirst()
                    }
                    val interrupted = _currentIndex.value
                    _currentIndex.value = insertIdx
                    _currentTrack.value = track
                    if (_isShuffle.value) {
                        /* Remap, never regenerate: regenerating reset
                           the cycle and resurrected played tracks. */
                        val remappedDeck = shuffleDeck.map {
                            if (it >= insertIdx) it + 1 else it
                        }
                        shuffleDeck.clear()
                        shuffleDeck.addAll(remappedDeck)
                        if (interrupted in queue.indices &&
                            interrupted != insertIdx
                        ) {
                            val shiftedInterrupted =
                                if (interrupted >= insertIdx) {
                                    interrupted + 1
                                } else {
                                    interrupted
                                }
                            shuffleDeck.remove(shiftedInterrupted)
                            shuffleDeck.add(
                                rng.nextInt(shuffleDeck.size + 1),
                                shiftedInterrupted
                            )
                        }
                    }
                }
            }
            _queueState.value = queue.toList()
        }
    }

    /* Manual jump: target leaves the deck and the interrupted
       track re-enters it at a random position, so neither leaves
       the shuffle cycle. Caller holds lock, index valid. */
    private fun jumpToIndexLocked(index: Int) {
        val old = _currentIndex.value
        if (old in queue.indices && old != index) {
            playbackHistory.addLast(old)
            if (playbackHistory.size > 200) playbackHistory.removeFirst()
            if (_isShuffle.value) {
                shuffleDeck.remove(old)
                shuffleDeck.add(rng.nextInt(shuffleDeck.size + 1), old)
            }
        }
        _currentIndex.value = index
        _currentTrack.value = queue[index]
        shuffleDeck.remove(index)
    }

    override fun playTrackAtIndex(index: Int) {
        synchronized(lock) {
            if (index !in queue.indices) return
            jumpToIndexLocked(index)
            _consecutiveErrors.value = 0
        }
    }

    /* Atomic play-next: insert right after current and, under
       shuffle, at the deck head so it really is next. No
       indexOfFirst, so duplicates stay honest copies. */
    fun addPlayNext(track: Track) {
        synchronized(lock) {
            makeRoomForOneLocked()
            val insertIdx = (_currentIndex.value + 1).coerceIn(0, queue.size)
            queue.add(insertIdx, track)
            val remappedHistory = playbackHistory.map {
                if (it >= insertIdx) it + 1 else it
            }
            playbackHistory.clear()
            playbackHistory.addAll(remappedHistory)
            val remappedDeck = shuffleDeck.map {
                if (it >= insertIdx) it + 1 else it
            }
            shuffleDeck.clear()
            shuffleDeck.addAll(remappedDeck)
            if (_currentIndex.value == -1) {
                _currentIndex.value = insertIdx
                _currentTrack.value = track
            } else if (_isShuffle.value) {
                shuffleDeck.add(0, insertIdx)
            }
            _queueState.value = queue.toList()
        }
    }

    fun upcomingIndicesSnapshot(): List<Int> {
        synchronized(lock) {
            if (queue.isEmpty()) return emptyList()
            return if (_isShuffle.value) {
                shuffleDeck.filter {
                    it in queue.indices && it != _currentIndex.value
                }
            } else {
                ((_currentIndex.value + 1).coerceAtLeast(0) until queue.size)
                    .toList()
            }
        }
    }

    override fun addToQueue(track: Track) {
        synchronized(lock) {
            /* Same bound: at the cap the oldest played track (else the
               farthest upcoming) makes room for the user's addition. */
            makeRoomForOneLocked()
            queue.add(track)
            val newIndex = queue.size - 1
            if (_queueState.value.isEmpty() || _currentIndex.value == -1) {
                _currentIndex.value = newIndex
                _currentTrack.value = track
            } else if (_isShuffle.value) {
                if (shuffleDeck.isEmpty()) {
                    shuffleDeck.add(newIndex)
                } else {
                    /* Shared rng: a per-call Random() can produce correlated sequences*/
                    /* when constructed at nearly identical times.*/
                    val randomPos = rng.nextInt(shuffleDeck.size + 1)
                    shuffleDeck.add(randomPos, newIndex)
                }
            }
            _queueState.value = queue.toList()
        }
    }

    /**
     * Append [tracks] (radio continuation) as ONE queue emission,
     * preserving playbackHistory and the existing shuffle deck order —
     * unlike setQueue, which clears history and regenerates the deck.
     *
     * The [maxQueueSize] cap only ever trims played history from the
     * front (always keeping [minHistoryKeep] previous tracks) and
     * limits how many of [tracks] are appended; upcoming user tracks
     * are never dropped. One exception: when nothing is upcoming any
     * more — current is the last index, or shuffle is on and its deck
     * is exhausted even though the current index sits near the front
     * of a large user queue — the cap is counted from the kept
     * history plus the current track instead of the raw queue size,
     * so radio can still be appended past the cap rather than
     * autoplay stalling with room 0. Repeat-all still counts as
     * having a next track (it loops), so it gets no such allowance.
     * History/deck indices are remapped by the trim, and each
     * appended index is inserted at a random deck position when
     * shuffle is on (same as [addToQueue]). Returns how many tracks
     * were appended.
     */
    override fun addAllToQueue(
        tracks: List<Track>,
        maxQueueSize: Int,
        minHistoryKeep: Int
    ): Int {
        if (tracks.isEmpty() || maxQueueSize <= 0) return 0
        /* A caller-supplied cap can only tighten the hard queue bound,
           never raise it. */
        val effectiveMaxQueueSize = minOf(maxQueueSize, MAX_QUEUE_SIZE)
        synchronized(lock) {
            val current = _currentIndex.value
            if (queue.isEmpty() || current !in queue.indices) {
                /* No live position to preserve: append up to the cap
                   and point at the first appended track, mirroring
                   addToQueue on an empty queue. Existing entries (a
                   stale queue with no current) are kept, not replaced. */
                val room = (effectiveMaxQueueSize - queue.size).coerceAtLeast(0)
                val additions = tracks.take(room)
                if (additions.isEmpty()) return 0
                val firstNewIndex = queue.size
                queue.addAll(additions)
                _currentIndex.value = firstNewIndex
                _currentTrack.value = queue[firstNewIndex]
                shuffleDeck.clear()
                if (_isShuffle.value) {
                    shuffleDeck.addAll(
                        generateFisherYatesDeck(queue.size, firstNewIndex)
                    )
                }
                _queueState.value = queue.toList()
                return additions.size
            }

            val historyKeep = minHistoryKeep.coerceAtLeast(0)
            val overflow = queue.size + tracks.size - effectiveMaxQueueSize
            val droppableHistory = (current - historyKeep).coerceAtLeast(0)
            val dropCount = if (overflow > 0) minOf(overflow, droppableHistory) else 0
            val cappedRoom = (effectiveMaxQueueSize - (queue.size - dropCount)).coerceAtLeast(0)
            /* No upcoming track (mirrors hasNext/getNextTrack): with
               shuffle the deck decides, not the index — a large user
               queue can be fully played with current near the front,
               leaving droppableHistory 0 and cappedRoom 0 forever.
               Count the cap from kept history + current then, so the
               append may pass maxQueueSize (bounded by that count,
               at least one track so playback can always continue)
               without dropping any user track. */
            val hasUpcoming = when {
                _repeatMode.value == Player.REPEAT_MODE_ALL -> true
                _isShuffle.value -> shuffleDeck.any {
                    it in queue.indices && it != current
                }
                else -> current + 1 < queue.size
            }
            val room = if (hasUpcoming) {
                cappedRoom
            } else {
                maxOf(
                    cappedRoom,
                    (effectiveMaxQueueSize - historyKeep - 1).coerceAtLeast(1)
                )
            }
            val boundedRoom = minOf(
                room,
                (MAX_QUEUE_SIZE - (queue.size - dropCount)).coerceAtLeast(0)
            )
            val additions = tracks.take(boundedRoom)
            if (additions.isEmpty()) return 0

            if (dropCount > 0) {
                /* Trim played history only; indices at/after the
                   current track (current + upcoming user tracks)
                   shift down by dropCount but are all retained. */
                queue.subList(0, dropCount).clear()
                _currentIndex.value = current - dropCount
                val remappedHistory = playbackHistory
                    .filter { it >= dropCount }
                    .map { it - dropCount }
                playbackHistory.clear()
                playbackHistory.addAll(remappedHistory.compactValidIndices())
                val remappedDeck = shuffleDeck
                    .filter { it >= dropCount }
                    .map { it - dropCount }
                shuffleDeck.clear()
                shuffleDeck.addAll(remappedDeck.compactValidIndices())
            }

            val firstNewIndex = queue.size
            queue.addAll(additions)
            if (_isShuffle.value) {
                for (offset in additions.indices) {
                    val newIndex = firstNewIndex + offset
                    if (shuffleDeck.isEmpty()) {
                        shuffleDeck.add(newIndex)
                    } else {
                        shuffleDeck.add(rng.nextInt(shuffleDeck.size + 1), newIndex)
                    }
                }
            }
            _queueState.value = queue.toList()
            return additions.size
        }
    }

    override fun removeFromQueue(index: Int): Boolean {
        var removedCurrentTrack = false
        var nowCurrent: Track? = null
        synchronized(lock) {
            if (index !in queue.indices) return false
            queue.removeAt(index)
            val current = _currentIndex.value
            when {
                index < current -> {
                    _currentIndex.value = current - 1
                }
                index == current -> {
                    removedCurrentTrack = true
                    if (queue.isEmpty()) {
                        _currentIndex.value = -1
                        _currentTrack.value = null
                        nowCurrent = null
                    } else {
                        val newIdx = if (current >= queue.size) queue.size - 1 else current
                        _currentIndex.value = newIdx
                        _currentTrack.value = queue[newIdx]
                        nowCurrent = _currentTrack.value
                    }
                }
            }
            val remappedHistory = playbackHistory.filter { it != index }.map { if (it > index) it - 1 else it }
            playbackHistory.clear()
            playbackHistory.addAll(remappedHistory.compactValidIndices())

            val remappedDeck = shuffleDeck.filter { it != index }.map { if (it > index) it - 1 else it }
            shuffleDeck.clear()
            shuffleDeck.addAll(remappedDeck.compactValidIndices())
            /* Batch 2: when the current track was removed, its
               replacement starts playing immediately, so it must
               leave the shuffle deck or it plays again as "next". */
            if (removedCurrentTrack && _currentIndex.value in queue.indices) {
                shuffleDeck.remove(_currentIndex.value)
            }

            _queueState.value = queue.toList()
        }
        /* Notify outside the lock: the listener starts playback, which re-enters*/
        /* the manager and would otherwise self-deadlock on the monitor.*/
        if (removedCurrentTrack) {
            val listener = currentTrackRemovedListener
            if (listener != null) {
                try {
                    listener.invoke(nowCurrent)
                } catch (_: Throwable) {}
            }
        }
        return true
    }

    override fun moveQueueItem(fromIndex: Int, toIndex: Int): Boolean {
        synchronized(lock) {
            if (fromIndex !in queue.indices || toIndex !in queue.indices) return false
            if (fromIndex == toIndex) return true
            val item = queue.removeAt(fromIndex)
            queue.add(toIndex, item)

            val current = _currentIndex.value
            _currentIndex.value = remapIndex(current, fromIndex, toIndex)
            if (_currentIndex.value in queue.indices) {
                _currentTrack.value = queue[_currentIndex.value]
            }

            val remappedHistory = playbackHistory.map { remapIndex(it, fromIndex, toIndex) }
            playbackHistory.clear()
            playbackHistory.addAll(remappedHistory.compactValidIndices())

            val remappedDeck = shuffleDeck.map { remapIndex(it, fromIndex, toIndex) }
            shuffleDeck.clear()
            shuffleDeck.addAll(remappedDeck.compactValidIndices())

            _queueState.value = queue.toList()
            return true
        }
    }

    override fun clearUpcomingQueue() {
        synchronized(lock) {
            val current = _currentIndex.value
            if (_isShuffle.value && current in queue.indices) {
                /* Shuffle upcoming is the deck, wherever those tracks
                   sit in queue order. Remove exactly that set. */
                val remove = shuffleDeck
                    .filter { it in queue.indices && it != current }
                    .toSet()
                if (remove.isEmpty()) return
                val kept = queue.filterIndexed { i, _ -> i !in remove }
                fun shift(i: Int) = i - remove.count { it < i }
                val remappedHistory = playbackHistory
                    .filter { it !in remove }
                    .map { shift(it) }
                queue.clear()
                queue.addAll(kept)
                _currentIndex.value = shift(current)
                _currentTrack.value = queue.getOrNull(_currentIndex.value)
                playbackHistory.clear()
                playbackHistory.addAll(remappedHistory.compactValidIndices())
                shuffleDeck.clear()
                _queueState.value = queue.toList()
                return
            }
            if (current in queue.indices) {
                val retainCount = current + 1
                while (queue.size > retainCount) {
                    queue.removeAt(queue.size - 1)
                }
                shuffleDeck.removeAll { it >= retainCount || it == current }
                playbackHistory.removeAll { it >= retainCount }
                _queueState.value = queue.toList()
            }
        }
    }

    override fun getNextTrack(userInitiated: Boolean, isErrorRecovery: Boolean): Track? {
        synchronized(lock) {
            if (queue.isEmpty()) return null

            if (_repeatMode.value == Player.REPEAT_MODE_ONE && !userInitiated && !isErrorRecovery) {
                return _currentTrack.value ?: queue.getOrNull(_currentIndex.value)
            }

            val nextIndex: Int
            if (_isShuffle.value) {
                /* Batch 2: never let a stale deck entry (current
                   track, out of range, duplicate of current) become
                   "next"; drop such entries and keep looking. */
                var deckNext = -1
                while (shuffleDeck.isNotEmpty()) {
                    val candidate = shuffleDeck.removeAt(0)
                    if (candidate in queue.indices &&
                        candidate != _currentIndex.value
                    ) {
                        deckNext = candidate
                        break
                    }
                }
                if (deckNext != -1) {
                    nextIndex = deckNext
                } else if (_repeatMode.value == Player.REPEAT_MODE_ALL && queue.size > 1) {
                    val newDeck = generateFisherYatesDeck(queue.size, _currentIndex.value)
                    shuffleDeck.clear()
                    shuffleDeck.addAll(newDeck)
                    nextIndex = if (shuffleDeck.isNotEmpty()) shuffleDeck.removeAt(0) else -1
                } else if (_repeatMode.value == Player.REPEAT_MODE_ALL && queue.size == 1) {
                    nextIndex = 0
                } else {
                    nextIndex = -1
                }
            } else {
                if (_currentIndex.value + 1 < queue.size) {
                    nextIndex = _currentIndex.value + 1
                } else if (_repeatMode.value == Player.REPEAT_MODE_ALL && queue.isNotEmpty()) {
                    nextIndex = 0
                } else {
                    nextIndex = -1
                }
            }

            return if (nextIndex in queue.indices) {
                if (_currentIndex.value in queue.indices && _currentIndex.value != nextIndex) {
                    playbackHistory.addLast(_currentIndex.value)
                    if (playbackHistory.size > 200) playbackHistory.removeFirst()
                }
                _currentIndex.value = nextIndex
                val track = queue[nextIndex]
                _currentTrack.value = track
                track
            } else {
                null
            }
        }
    }

    override fun getPreviousTrack(): Track? {
        synchronized(lock) {
            if (queue.isEmpty()) return null

            while (playbackHistory.isNotEmpty()) {
                val prevIndex = playbackHistory.removeLast()
                if (prevIndex in queue.indices &&
                    prevIndex != _currentIndex.value
                ) {
                    if (_isShuffle.value && _currentIndex.value in queue.indices) {
                        shuffleDeck.remove(_currentIndex.value)
                        shuffleDeck.add(0, _currentIndex.value)
                    }
                    shuffleDeck.remove(prevIndex)
                    _currentIndex.value = prevIndex
                    val track = queue[prevIndex]
                    _currentTrack.value = track
                    return track
                }
            }

            val prevIndex = if (!_isShuffle.value) {
                if (_currentIndex.value - 1 >= 0) {
                    _currentIndex.value - 1
                } else if (_repeatMode.value == Player.REPEAT_MODE_ALL && queue.isNotEmpty()) {
                    queue.size - 1
                } else {
                    -1
                }
            } else if (_repeatMode.value == Player.REPEAT_MODE_ALL && queue.isNotEmpty()) {
                queue.size - 1
            } else {
                -1
            }

            return if (prevIndex in queue.indices &&
                prevIndex != _currentIndex.value
            ) {
                /* Batch 2: same deck hygiene as the history path —
                   the track we leave becomes the next shuffle pick,
                   and the track we land on leaves the deck. */
                if (_isShuffle.value && _currentIndex.value in queue.indices) {
                    shuffleDeck.remove(_currentIndex.value)
                    shuffleDeck.add(0, _currentIndex.value)
                }
                shuffleDeck.remove(prevIndex)
                _currentIndex.value = prevIndex
                val track = queue[prevIndex]
                _currentTrack.value = track
                track
            } else {
                null
            }
        }
    }

    override fun hasNext(): Boolean {
        synchronized(lock) {
            if (queue.isEmpty()) return false
            return when {
                _repeatMode.value == Player.REPEAT_MODE_ALL -> true
                _isShuffle.value -> shuffleDeck.any {
                    it in queue.indices && it != _currentIndex.value
                }
                else -> _currentIndex.value + 1 < queue.size
            }
        }
    }

    override fun hasPrevious(): Boolean {
        synchronized(lock) {
            return queue.isNotEmpty() || _currentTrack.value != null
        }
    }

    override fun toggleShuffle() {
        synchronized(lock) {
            val newShuffle = !_isShuffle.value
            _isShuffle.value = newShuffle
            shuffleDeck.clear()
            if (newShuffle && queue.isNotEmpty()) {
                shuffleDeck.addAll(generateFisherYatesDeck(queue.size, _currentIndex.value))
            }
        }
    }

    override fun toggleRepeat() {
        synchronized(lock) {
            _repeatMode.value = when (_repeatMode.value) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }

    override fun recordPlaybackSuccess() {
        synchronized(lock) {
            _consecutiveErrors.value = 0
        }
    }

    override fun recordPlaybackFailure(): Int {
        synchronized(lock) {
            val current = _consecutiveErrors.value + 1
            _consecutiveErrors.value = current
            return current
        }
    }

    override fun resetErrorCount() {
        synchronized(lock) {
            _consecutiveErrors.value = 0
        }
    }

    fun updateCurrentTrack(track: Track) {
        synchronized(lock) {
            val activeId = _currentTrack.value?.id
            /* Batch 2: no current track means nothing to update; a
               late async metadata write must not resurrect a ghost
               current after stop/clear/logout. */
            if (activeId == null || activeId != track.id) return
            _currentTrack.value = track
            val idx = _currentIndex.value
            if (idx in queue.indices && queue[idx].id == track.id) {
                queue[idx] = track
                _queueState.value = queue.toList()
            }
        }
    }

    fun setRepeatMode(mode: Int) {
        synchronized(lock) {
            _repeatMode.value = when (mode) {
                Player.REPEAT_MODE_ALL,
                Player.REPEAT_MODE_ONE -> mode
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }

    /* Atomic persist snapshot: queue+index+repeat+shuffle under one
       lock, so a persist on IO cannot tear across a main-thread
       mutation. */
    fun snapshotPersistState(): Quadruple {
        synchronized(lock) {
            return Quadruple(
                queue.toList(),
                _currentIndex.value,
                _repeatMode.value,
                _isShuffle.value
            )
        }
    }

    data class Quadruple(
        val tracks: List<Track>,
        val index: Int,
        val repeatMode: Int,
        val shuffle: Boolean
    )

    fun setShuffle(shuffle: Boolean) {
        synchronized(lock) {
            if (_isShuffle.value != shuffle) {
                _isShuffle.value = shuffle
                shuffleDeck.clear()
                if (shuffle && queue.isNotEmpty()) {
                    shuffleDeck.addAll(generateFisherYatesDeck(queue.size, _currentIndex.value))
                }
            }
        }
    }

    private fun generateFisherYatesDeck(size: Int, excludeIndex: Int): List<Int> {
        if (size <= 1) return emptyList()
        val deck = ArrayList<Int>(size - 1)
        for (i in 0 until size) {
            if (i != excludeIndex) {
                deck.add(i)
            }
        }
        for (i in deck.size - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val temp = deck[i]
            deck[i] = deck[j]
            deck[j] = temp
        }
        return deck
    }

    private fun remapIndex(index: Int, from: Int, to: Int): Int {
        return when {
            index == from -> to
            from < to && index in (from + 1)..to -> index - 1
            from > to && index in to until from -> index + 1
            else -> index
        }
    }

    /**
     * Drops stale indices (>= current queue size, < -1) and consecutive duplicates
     * from a remapped history/deck so reads never encounter dead entries.
     * Must be called while holding `lock` (call sites already do).
     */
    private fun List<Int>.compactValidIndices(): List<Int> {
        val out = ArrayList<Int>(size)
        for (idx in this) {
            if (idx < 0 || idx >= queue.size) continue
            if (out.isNotEmpty() && out.last() == idx) continue
            out.add(idx)
        }
        return out
    }
}
