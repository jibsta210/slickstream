package com.slickstream.feature.sports

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SportsRefreshTest {

    private fun event(id: String, live: Boolean = true) =
        SportEvent(id, id, "nhl", 0L, null, live, emptyList())

    private fun sport(id: String) = SportCategory(id, id)

    @Test fun endedGamesDropOffAndDuplicatesAreRemoved() {
        val merged = SportsRefresh.events(
            shown = listOf(event("a"), event("b")),
            fresh = listOf(event("b"), event("c"), event("c")),
            focusedId = null,
        )
        assertEquals(listOf("b", "c"), merged.map { it.id })
    }

    @Test fun focusedGameStaysInPlaceButIsNoLongerLive() {
        val merged = SportsRefresh.events(
            shown = listOf(event("a"), event("b"), event("c")),
            fresh = listOf(event("a"), event("c")),
            focusedId = "b",
        )
        assertEquals(listOf("a", "b", "c"), merged.map { it.id })
        assertFalse(merged[1].isLive)
        assertEquals(listOf("b"), SportsRefresh.events(merged, emptyList(), "b").map { it.id })
    }

    @Test fun selectedSportKeepsItsChip() {
        val shown = listOf(sport("live"), sport("nhl"), sport("nba"))
        val fresh = listOf(sport("live"), sport("nba"))
        assertEquals(shown, SportsRefresh.categories(shown, fresh, "nhl"))
        assertEquals(fresh, SportsRefresh.categories(shown, fresh, "nba"))
    }
}
