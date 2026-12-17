package com.ayashii.kuro.ui.screens

import com.ayashii.kuro.data.model.HomeSection
import com.ayashii.kuro.data.model.HomeSectionType
import com.ayashii.kuro.data.model.Track

internal data class HomeRecommendation(val track: Track, val queue: List<Track>)

/** Respect the feed order, preferring songs outside the first page of shortcuts and quick picks. */
internal fun recommendForHome(sections: List<HomeSection>): HomeRecommendation? {
    val shortcuts = sections.firstOrNull { it.layoutType == HomeSectionType.SPEED_DIAL }
    val picks = sections.firstOrNull { it.layoutType == HomeSectionType.COMPACT_COLUMNS }
    val visibleIds = (shortcuts?.tracks.orEmpty().take(6) + picks?.tracks.orEmpty().take(4))
        .mapTo(mutableSetOf()) { it.id }
    val candidates = listOfNotNull(picks) + sections.filter { it !== picks }
    var fallback: HomeRecommendation? = null
    for (section in candidates) {
        val songs = section.tracks.filter {
            it.id.isNotBlank() && it.title.isNotBlank() && it.browseId.isNullOrBlank() && it.playlistId.isNullOrBlank()
        }
        if (songs.isEmpty()) continue
        if (fallback == null) fallback = HomeRecommendation(songs.first(), songs)
        val pick = songs.firstOrNull { it.id !in visibleIds }
        if (pick != null) return HomeRecommendation(pick, songs)
    }
    return fallback
}
