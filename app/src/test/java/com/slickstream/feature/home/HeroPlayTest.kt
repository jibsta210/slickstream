package com.slickstream.feature.home

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.WatchHistoryItem
import org.junit.Assert.assertEquals
import org.junit.Test

class HeroPlayTest {

    @Test
    fun aShowNeverWatchedStartsAtTheBeginning() {
        assertEquals(HeroPlay.FromStart, heroPlayFor(show(1), emptyList()))
        assertEquals(HeroPlay.FromStart, heroPlayFor(show(1), listOf(row(show(2), 1, 3, 40))))
    }

    @Test
    fun aShowPartwayThroughResumesTheLatestEpisode() {
        val older = row(show(1), 1, 1, 99, updatedAt = 1_000)
        val latest = row(show(1), 2, 4, 40, updatedAt = 900_000)

        assertEquals(HeroPlay.Resume(latest), heroPlayFor(show(1), listOf(older, latest)))
    }

    @Test
    fun aFinishedEpisodeOpensDetailsInsteadOfRestartingTheShow() {
        assertEquals(HeroPlay.OpenDetails, heroPlayFor(show(1), listOf(row(show(1), 3, 10, 99))))
    }

    @Test
    fun aFilmWithTheSameIdIsNotMistakenForTheShow() {
        val film = show(1).copy(mediaType = MediaType.MOVIE)

        assertEquals(HeroPlay.FromStart, heroPlayFor(show(1), listOf(row(film, null, null, 40))))
        assertEquals(HeroPlay.FromStart, heroPlayFor(film, listOf(row(show(1), 1, 3, 40))))
    }

    private fun show(id: Int) = MediaItem(
        id = id,
        mediaType = MediaType.TV,
        title = "Title $id",
        overview = "",
        posterUrl = null,
        backdropUrl = null,
        voteAverage = 0.0,
        releaseDate = null,
    )

    private fun row(media: MediaItem, season: Int?, episode: Int?, percent: Long, updatedAt: Long = 1_000) =
        WatchHistoryItem(
            media = media,
            progress = PlaybackProgress(
                mediaId = media.id,
                mediaType = media.mediaType,
                season = season,
                episode = episode,
                positionMs = percent,
                durationMs = 100,
                updatedAt = updatedAt,
            ),
        )
}
