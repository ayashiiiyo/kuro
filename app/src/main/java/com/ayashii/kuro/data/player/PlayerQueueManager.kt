package com.ayashii.kuro.data.player

import androidx.media3.common.Player
import com.ayashii.kuro.data.model.Track
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
    private val _sleepTimerEndOfTrack = MutableStateFlow(false)
    val sleepTimerEndOfTrack = _sleepTimerEndOfTrack.asStateFlow()

    fun setEndTimer(enabled: Boolean) {
        _sleepTimerEndOfTrack.value = enabled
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

    fun consumeSleepTimerEndOfTrack(): Boolean =
        _sleepTimerEndOfTrack.compareAndSet(true, false)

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

    private val _upcoming = MutableStateFlow<List<IndexedValue<Track>>>(emptyList())
    val upcoming = _upcoming.asStateFlow()

    private fun publishUpcomingLocked() {
        val indices = if (_isShuffle.value) shuffleDeck else (_currentIndex.value + 1 until queue.size)
        _upcoming.value = indices.map { IndexedValue(it, queue[it]) }
    }

    private fun publishQueueLocked() {
        _queueState.value = queue.toList()
        publishUpcomingLocked()
    }

    fun reorderUpcoming(expected: List<IndexedValue<Track>>, order: List<Int>) {
        synchronized(lock) {
            if (expected != _upcoming.value || order.size != expected.size ||
                order.toSet() != expected.map { it.index }.toSet()) return
            if (_isShuffle.value) {
                shuffleDeck.clear()
                shuffleDeck.addAll(order)
                publishUpcomingLocked()
            } else {
                val reordered = order.map { queue[it] }
                val remap = order.withIndex().associate { it.value to expected[it.index].index }
                val history = playbackHistory.map { remap[it] ?: it }
                playbackHistory.clear()
                playbackHistory.addAll(history)
                expected.forEachIndexed { i, entry -> queue[entry.index] = reordered[i] }
                publishQueueLocked()
            }
        }
    }

    fun restoreUpcoming(index: Int, position: Int, track: Track) {
        synchronized(lock) {
            addToQueue(track)
            val last = queue.lastIndex
            val target = index.coerceIn(0, last)
            moveQueueItem(last, target)
            if (_isShuffle.value && shuffleDeck.remove(target)) {
                shuffleDeck.add(position.coerceIn(0, shuffleDeck.size), target)
                publishUpcomingLocked()
            }
        }
    }

    /* Keep the current item and remap history when pruning arbitrary shuffle slots. */
    private fun dropIndicesLocked(drop: Set<Int>) {
        if (drop.isEmpty()) return
        val map = IntArray(queue.size) { -1 }
        val kept = queue.filterIndexed { i, _ -> i !in drop }
        var next = 0
        for (i in queue.indices) if (i !in drop) map[i] = next++
        _currentIndex.value = map[_currentIndex.value]
        val history = playbackHistory.map { map[it] }.filter { it >= 0 }
        playbackHistory.clear()
        playbackHistory.addAll(history)
        val pending = shuffleDeck.map { map[it] }.filter { it >= 0 }
        shuffleDeck.clear()
        shuffleDeck.addAll(pending)
        queue.clear()
        queue.addAll(kept)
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
            publishQueueLocked()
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
                val anchor = newQueue.indexOfFirst { it.id == track.id }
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
                val idx = queue.indexOfFirst { it.id == track.id }
                if (idx != -1) {
                    if (_currentIndex.value in queue.indices && _currentIndex.value != idx) {
                        playbackHistory.addLast(_currentIndex.value)
                        if (playbackHistory.size > 200) playbackHistory.removeFirst()
                    }
                    _currentIndex.value = idx
                    _currentTrack.value = queue[idx]
                    shuffleDeck.remove(idx)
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
                    _currentIndex.value = insertIdx
                    _currentTrack.value = track
                    if (_isShuffle.value) {
                        shuffleDeck.clear()
                        shuffleDeck.addAll(generateFisherYatesDeck(queue.size, insertIdx))
                    }
                }
            }
            publishQueueLocked()
        }
    }

    override fun playTrackAtIndex(index: Int) {
        synchronized(lock) {
            if (index !in queue.indices) return
            if (_currentIndex.value in queue.indices && _currentIndex.value != index) {
                playbackHistory.addLast(_currentIndex.value)
                if (playbackHistory.size > 200) playbackHistory.removeFirst()
            }
            _currentIndex.value = index
            _currentTrack.value = queue[index]
            shuffleDeck.remove(index)
            publishUpcomingLocked()
            _consecutiveErrors.value = 0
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
            publishQueueLocked()
        }
    }

    /** Append a radio batch in one emission, trimming played slots only.
     * During shuffle the deck identifies pending slots regardless of index.
     * Reserve space for the current track and, at exhaustion, a continuation.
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
                publishQueueLocked()
                return additions.size
            }

            val pending = if (_isShuffle.value) shuffleDeck.toHashSet() else emptySet<Int>()
            val exhausted = !hasNext()
            val reserve = if (exhausted) 2 else 1
            val historyKeep = minHistoryKeep.coerceIn(0, (effectiveMaxQueueSize - reserve).coerceAtLeast(0))
            val history = if (_isShuffle.value) {
                val recent = playbackHistory.toSet()
                queue.indices.filter { it != current && it !in pending && it !in recent } +
                    recent.filter { it != current && it !in pending }
            } else (0 until current).toList()
            val desired = tracks.size.coerceAtMost(effectiveMaxQueueSize)
            val overflow = (queue.size + desired - effectiveMaxQueueSize).coerceAtLeast(0)
            val dropCount = minOf(overflow, (history.size - historyKeep).coerceAtLeast(0))
            val room = (effectiveMaxQueueSize - queue.size + dropCount).coerceAtLeast(0)
            val additions = tracks.take(room)
            if (additions.isEmpty() || queue.size - dropCount + additions.size > MAX_QUEUE_SIZE) return 0
            dropIndicesLocked(history.take(dropCount).toSet())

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
            publishQueueLocked()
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
            shuffleDeck.remove(_currentIndex.value)

            publishQueueLocked()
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

            publishQueueLocked()
            return true
        }
    }

    override fun clearUpcomingQueue() {
        synchronized(lock) {
            val current = _currentIndex.value
            if (current in queue.indices) {
                if (_isShuffle.value) {
                    dropIndicesLocked(shuffleDeck.toSet())
                    publishQueueLocked()
                    return
                }
                val retainCount = current + 1
                while (queue.size > retainCount) {
                    queue.removeAt(queue.size - 1)
                }
                shuffleDeck.removeAll { it >= retainCount }
                playbackHistory.removeAll { it >= retainCount }
                publishQueueLocked()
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
                if (shuffleDeck.isNotEmpty()) {
                    nextIndex = shuffleDeck.removeAt(0)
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
                publishUpcomingLocked()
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
                if (prevIndex in queue.indices) {
                    if (_isShuffle.value && _currentIndex.value in queue.indices) {
                        shuffleDeck.remove(_currentIndex.value)
                        shuffleDeck.add(0, _currentIndex.value)
                    }
                    _currentIndex.value = prevIndex
                    val track = queue[prevIndex]
                    _currentTrack.value = track
                    shuffleDeck.remove(prevIndex)
                    publishUpcomingLocked()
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

            return if (prevIndex in queue.indices) {
                _currentIndex.value = prevIndex
                val track = queue[prevIndex]
                _currentTrack.value = track
                shuffleDeck.remove(_currentIndex.value)
                publishUpcomingLocked()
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
                _isShuffle.value -> shuffleDeck.isNotEmpty()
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
            publishUpcomingLocked()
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
            if (activeId != null && activeId != track.id) return
            _currentTrack.value = track
            val idx = _currentIndex.value
            if (idx in queue.indices && queue[idx].id == track.id) {
                queue[idx] = track
                publishQueueLocked()
            }
        }
    }

    fun setRepeatMode(mode: Int) {
        synchronized(lock) {
            _repeatMode.value = mode
        }
    }

    fun setShuffle(shuffle: Boolean) {
        synchronized(lock) {
            if (_isShuffle.value != shuffle) {
                _isShuffle.value = shuffle
                shuffleDeck.clear()
                if (shuffle && queue.isNotEmpty()) {
                    shuffleDeck.addAll(generateFisherYatesDeck(queue.size, _currentIndex.value))
                }
            }
            publishUpcomingLocked()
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
