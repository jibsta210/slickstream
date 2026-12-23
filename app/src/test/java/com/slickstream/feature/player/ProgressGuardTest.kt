package com.slickstream.feature.player

import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressGuardTest {

    @Test
    fun nothingIsSavedUntilTheStoredRowIsKnown() {
        val guard = ProgressGuard()
        assertFalse(guard.accept(at(30_000)))
        guard.begin(null)
        assertTrue(guard.accept(at(30_000)))
        guard.reset()
        assertFalse(guard.accept(at(50_000)))
    }

    @Test
    fun pausedPlayerDoesNotSaveTheSamePositionAgain() {
        val guard = ProgressGuard().apply { begin(null) }
        assertTrue(guard.accept(at(30_000)))
        assertFalse(guard.accept(at(30_400)))
        assertTrue(guard.accept(at(45_000)))   // a seek while paused still counts
        assertTrue(guard.accept(at(10_000)))
    }

    @Test
    fun sittingAtTheResumePointDoesNotRestampIt() {
        val guard = ProgressGuard().apply { begin(at(600_000)) }
        assertFalse(guard.accept(at(600_200)))
        assertTrue(guard.accept(at(602_000)))
    }

    @Test
    fun aNewlyKnownDurationIsSavedEvenWithoutMovement() {
        val guard = ProgressGuard().apply { begin(null) }
        assertTrue(guard.accept(at(30_000, duration = 0)))
        assertTrue(guard.accept(at(30_000)))
        assertFalse(guard.accept(at(30_000, duration = 0)))
    }

    @Test
    fun aBriefLookKeepsTheWatchedState() {
        val guard = ProgressGuard().apply { begin(at(1, duration = 1)) }
        assertFalse(guard.accept(at(5_000)))
        assertFalse(guard.accept(at(59_999)))
        // 2% of a three-hour film is well past a minute.
        assertFalse(guard.accept(at(90_000, duration = 10_800_000)))
        assertTrue(guard.accept(at(61_000)))
        // From here on it is a normal rewatch.
        assertTrue(guard.accept(at(20_000)))
    }

    @Test
    fun stampsAlwaysMoveForwardAndPassTheStoredRow() {
        val guard = ProgressGuard().apply { begin(at(5_000).copy(updatedAt = 9_000)) }
        val first = guard.stamp(1_000)
        assertTrue(first > 9_000)
        assertTrue(guard.stamp(1_000) > first + 1)
        assertEquals(50_000L, guard.stamp(50_000))
    }

    @Test
    fun hoppingKeepsAnUnfinishedPosition() {
        val row = EpisodeHop.targetRow(at(1_800_000).copy(infoHash = "old"), started(infoHash = null))
        assertEquals(1_800_000L, row?.positionMs)
        assertEquals("old", row?.infoHash)
        assertEquals(777L, row?.updatedAt)
        assertEquals("new", EpisodeHop.targetRow(at(1_800_000), started(infoHash = "new"))?.infoHash)
    }

    @Test
    fun hoppingOntoAWatchedEpisodeWritesNothing() {
        assertNull(EpisodeHop.targetRow(at(1, duration = 1), started()))
    }

    @Test
    fun hoppingOntoANewEpisodeMarksItStarted() {
        assertEquals(started(), EpisodeHop.targetRow(null, started()))
        assertEquals(started(), EpisodeHop.targetRow(at(0, duration = 0), started()))
    }

    @Test
    fun downloadedSeasonAdvancesWithoutSkippingGaps() {
        val have = listOf(1 to 1, 1 to 2, 1 to 4, 2 to 1, 4 to 1)
        assertEquals(1 to 2, EpisodeHop.nextDownloaded(have, 1, 1))
        assertNull(EpisodeHop.nextDownloaded(have, 1, 2))
        assertEquals(2 to 1, EpisodeHop.nextDownloaded(have, 1, 4))
        assertNull(EpisodeHop.nextDownloaded(have, 2, 1))
        assertEquals(1 to 1, EpisodeHop.previousDownloaded(have, 1, 2))
        assertNull(EpisodeHop.previousDownloaded(have, 1, 4))
        assertEquals(1 to 4, EpisodeHop.previousDownloaded(have, 2, 1))
        assertNull(EpisodeHop.previousDownloaded(have, 1, 1))
    }

    @Test
    fun foreignAudioPolicy() {
        fun advance(original: String?, picked: Boolean = false, soFar: Int = 0) =
            ForeignAudioPolicy.shouldAdvance(listOf("ko"), original, picked, soFar)
        assertFalse(advance("ko", picked = true))
        assertTrue(advance("ko"))
        assertFalse(advance("ko", soFar = 2))
        assertTrue(advance("en", soFar = 4))
        assertTrue(advance(null, soFar = 4))
    }

    private fun at(position: Long, duration: Long = 3_000_000) = PlaybackProgress(
        mediaId = 1, mediaType = MediaType.TV, season = 1, episode = 2,
        positionMs = position, durationMs = duration, updatedAt = 100,
    )

    private fun started(infoHash: String? = null) =
        at(0, duration = 0).copy(updatedAt = 777, infoHash = infoHash)
}
