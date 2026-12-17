package com.ayashii.kuro.data.player

import androidx.media3.common.Player
import com.ayashii.kuro.data.model.Track
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PlayerQueueManagerTest {
    private val queue = PlayerQueueManager
    private fun songs(n: Int) = List(n) { Track("$it", "", "Song $it", "", "") }

    @After fun reset() {
        queue.setQueue(emptyList())
        queue.setShuffle(false)
        queue.setRepeatMode(Player.REPEAT_MODE_OFF)
        queue.setEndTimer(false)
    }

    @Test fun lastSongHasNoUpcomingUntilShuffled() {
        queue.setQueue(songs(3), 2)
        assertTrue(queue.upcoming.value.isEmpty())
        queue.setShuffle(true)
        assertEquals(2, queue.upcoming.value.size)
        val expected = queue.upcoming.value.first()
        assertEquals(expected.value, queue.getNextTrack(true))
        assertEquals(expected.index, queue.currentIndex.value)
        queue.getPreviousTrack()
        assertEquals(expected, queue.upcoming.value.first())
    }

    @Test fun clearRemovesEarlierShuffleSlotsAndPreservesCurrent() {
        val tracks = songs(3)
        queue.setShuffle(true)
        queue.setQueue(tracks, 1)
        queue.clearUpcomingQueue()
        assertEquals(listOf(tracks[1]), queue.queueState.value)
        assertEquals(tracks[1], queue.currentTrack.value)
        assertTrue(queue.upcoming.value.isEmpty())
        assertFalse(queue.hasNext())
        assertNull(queue.getNextTrack(true))
    }

    @Test fun reorderAndUndoFollowTheVisibleOrder() {
        for (shuffle in listOf(false, true)) {
            queue.setShuffle(shuffle)
            queue.setQueue(songs(6))
            val before = queue.upcoming.value
            queue.reorderUpcoming(before, before.reversed().map { it.index })
            val reordered = queue.upcoming.value
            assertEquals(before.reversed().map { it.value }, reordered.map { it.value })
            val entry = reordered[1]
            assertTrue(queue.removeFromQueue(entry.index))
            queue.restoreUpcoming(entry.index, 1, entry.value)
            assertEquals(reordered, queue.upcoming.value)
            assertEquals(reordered.first().value, queue.getNextTrack(true))
        }
    }

    @Test fun shuffleRadioCannotExceedCapacityOrDiscardPending() {
        queue.setShuffle(true)
        queue.setQueue(songs(1000), 999)
        val before = queue.upcoming.value
        assertEquals(0, queue.addAllToQueue(songs(20)))
        assertEquals(before, queue.upcoming.value)
        for (i in 998 downTo 0) queue.playTrackAtIndex(i)
        val current = queue.currentTrack.value
        assertEquals(20, queue.addAllToQueue(songs(20), 200, 50))
        assertTrue(queue.queueState.value.size <= 200)
        assertEquals(current, queue.currentTrack.value)
        assertEquals(20, queue.upcoming.value.size)
    }

    @Test fun endTimerIsConsumedOnlyOnceEvenWithRepeatOne() {
        queue.setRepeatMode(Player.REPEAT_MODE_ONE)
        queue.setEndTimer(true)
        assertTrue(queue.consumeSleepTimerEndOfTrack())
        assertFalse(queue.sleepTimerEndOfTrack.value)
        assertFalse(queue.consumeSleepTimerEndOfTrack())
        assertEquals(Player.REPEAT_MODE_ONE, queue.repeatMode.value)
    }
}
