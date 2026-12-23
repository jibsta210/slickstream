package com.slickstream.feature.details

import com.slickstream.core.model.Episode
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.core.model.Season
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlayTargetsTest {

    private fun ep(season: Int, number: Int, airDate: String? = "2020-01-01") =
        Episode(season, number, "E$number", "", null, airDate, null)

    private fun season(number: Int, episodes: Int) = Season(number, "S$number", episodes, null)

    private fun watched(season: Int, episode: Int, percent: Int = 100) = PlaybackProgress(
        mediaId = 1, mediaType = MediaType.TV, season = season, episode = episode,
        positionMs = percent * 1_000L, durationMs = 100_000L, updatedAt = 0L,
    )

    private fun target(latest: PlaybackProgress?, aired: Episode?, vararg seasons: Season) =
        resumeTargetFor(MediaType.TV, latest, seasons.toList(), aired)

    @Test fun nextEpisodeIsOfferedOnceItIsOut() {
        assertEquals(
            ResumeTarget(3, 8, "Play S3E8"),
            target(watched(3, 7), ep(3, 8), season(3, 10)),
        )
    }

    @Test fun caughtUpViewerGetsReplayNotAnUnairedEpisode() {
        assertEquals(
            ResumeTarget(3, 7, "Replay S3E7"),
            target(watched(3, 7), ep(3, 7), season(3, 10)),
        )
    }

    @Test fun nextSeasonIsOfferedOnlyOnceItHasStarted() {
        val seasons = arrayOf(season(1, 8), season(2, 8))
        assertEquals(ResumeTarget(1, 8, "Replay S1E8"), target(watched(1, 8), ep(1, 8), *seasons))
        assertEquals(ResumeTarget(2, 1, "Play S2E1"), target(watched(1, 8), ep(2, 1), *seasons))
    }

    @Test fun unknownAirDatesDoNotBlockTheNextEpisode() {
        assertEquals(ResumeTarget(3, 8, "Play S3E8"), target(watched(3, 7), null, season(3, 10)))
        // A special is not a position in the real seasons.
        assertEquals(ResumeTarget(3, 8, "Play S3E8"), target(watched(3, 7), ep(0, 4), season(3, 10)))
    }

    @Test fun partWatchedEpisodeResumes() {
        assertEquals(ResumeTarget(3, 7, "Resume S3E7"), target(watched(3, 7, percent = 40), ep(3, 7), season(3, 10)))
    }

    @Test fun warmsTheEpisodePlayWillOpen() {
        val episodes = (1..5).map { ep(1, it) }
        // Episodes 1-2 were skipped; Play goes to 4.
        assertEquals(4, warmEpisodeFor(1, episodes, mapOf(3 to 1f), ResumeTarget(1, 4, "")))
        // Browsing a season Play won't open: its first unwatched episode.
        assertEquals(2, warmEpisodeFor(1, episodes, mapOf(1 to 1f), ResumeTarget(2, 1, "")))
    }

    @Test fun neverWarmsAnUnairedEpisode() {
        val episodes = listOf(ep(1, 1), ep(1, 2, airDate = "2999-01-01"))
        assertNull(warmEpisodeFor(1, episodes, mapOf(1 to 1f), null))
        assertNull(warmEpisodeFor(1, episodes, mapOf(1 to 1f), ResumeTarget(1, 2, "")))
        // No date is not the same as not out.
        assertEquals(2, warmEpisodeFor(1, listOf(ep(1, 1), ep(1, 2, airDate = null)), mapOf(1 to 1f), null))
    }

    @Test fun previewsAreKeyedByTypeAndBounded() {
        fun item(id: Int, type: MediaType) = MediaItem(id, type, "$type $id", "", null, null, 0.0, null)
        MediaPreviews.put(item(1, MediaType.MOVIE))
        assertNull(MediaPreviews.get(1, MediaType.TV))
        assertEquals("MOVIE 1", MediaPreviews.get(1, MediaType.MOVIE)?.title)
        for (id in 2..40) MediaPreviews.put(item(id, MediaType.MOVIE))
        assertNull(MediaPreviews.get(1, MediaType.MOVIE))
    }
}
