package com.ayashii.kuro.ui.screens

import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.HomeSectionType
import com.ayashii.kuro.data.model.Track
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HomeRecommendationsTest {
    private val songs = List(8) { Track("id$it", "", "Track $it", "Artist", "") }
    private val picks = HomeSection("Picks", tracks = songs, layoutType = HomeSectionType.COMPACT_COLUMNS)

    @Test fun prefersAnUnseenSongAndKeepsTheQueueInOrder() {
        val shortcuts = HomeSection("Shortcuts", tracks = songs.take(6), layoutType = HomeSectionType.SPEED_DIAL)
        val result = recommendForHome(listOf(shortcuts, picks))
        assertEquals(songs[6], result?.track)
        assertEquals(songs, result?.queue)
    }

    @Test fun shortFeedUsesFirstPlayableSong() {
        val artist = songs[0].copy(browseId = "UC123")
        val playlist = songs[1].copy(playlistId = "PL123")
        val shelf = picks.copy(tracks = listOf(artist, playlist, songs[2]))
        assertEquals(HomeRecommendation(songs[2], listOf(songs[2])), recommendForHome(listOf(shelf)))
    }

    @Test fun missingOrUnplayableContentOmitsTheCard() {
        assertNull(recommendForHome(emptyList()))
        val invalid = listOf(songs[0].copy(id = ""), songs[1].copy(title = " "), songs[2].copy(browseId = "VL123"))
        assertNull(recommendForHome(listOf(picks.copy(tracks = invalid))))
    }
}
