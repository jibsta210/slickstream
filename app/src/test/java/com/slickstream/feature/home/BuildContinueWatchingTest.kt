package com.slickstream.feature.home

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.WatchHistoryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildContinueWatchingTest {

    private fun row(id: Int, type: MediaType, percent: Int, season: Int? = null, episode: Int? = null) =
        WatchHistoryItem(
            media = MediaItem(id = id, mediaType = type, title = "t$id", overview = "", posterUrl = null,
                backdropUrl = null, voteAverage = 0.0, releaseDate = null),
            progress = PlaybackProgress(id, type, season, episode, positionMs = percent.toLong(), durationMs = 100,
                updatedAt = 1_000L - id),
        )

    private val history = listOf(
        row(1, MediaType.MOVIE, percent = 40),
        row(2, MediaType.MOVIE, percent = 99),
        row(3, MediaType.TV, percent = 20, season = 1, episode = 2),
        row(4, MediaType.TV, percent = 99, season = 1, episode = 5),
        row(5, MediaType.TV, percent = 99, season = 2, episode = 8),
    )

    private fun build(next: Map<String, NextEpisode>) = buildContinueWatching(history, 0.95f, 0.9f, next)

    @Test
    fun `without any answer the stored rows show and finished films do not`() {
        val rail = build(emptyMap())
        assertEquals(listOf(1, 3, 4, 5), rail.map { it.media.id })
        assertEquals(5, rail[2].progress.episode)
    }

    @Test
    fun `answers roll a show forward in place or take it off the rail`() {
        val rail = build(mapOf("4:1:5" to NextEpisode(2, 1, 0), "5:2:8" to NextEpisode(resolvedAt = 0)))
        assertEquals(listOf(1, 3, 4), rail.map { it.media.id })
        assertEquals(2 to 1, rail[2].progress.season to rail[2].progress.episode)
        assertEquals(0f, rail[2].progress.percent)
    }

    @Test
    fun `only finished episodes need an answer`() {
        assertEquals(setOf("4:1:5", "5:2:8"), finishedEpisodes(history, 0.95f).map { it.key }.toSet())
    }

    @Test
    fun `none yet is asked again the same day, a known episode is not`() {
        val hours = 60 * 60 * 1000L
        assertTrue(NextEpisode(resolvedAt = 0).isStale(7 * hours))
        assertFalse(NextEpisode(resolvedAt = 0).isStale(5 * hours))
        assertFalse(NextEpisode(1, 2, resolvedAt = 0).isStale(24 * hours))
    }
}
