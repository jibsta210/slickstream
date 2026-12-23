package com.slickstream.data.source

import com.slickstream.core.model.MediaType
import com.slickstream.data.local.entity.SourceStatusEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceVerdictTest {

    @Test fun explicitResolutionWinsOverLooseWords() {
        assertEquals("1080p", parseQuality("Movie.2019.1080p.UHD.BluRay.x265"))
        assertEquals("1080p", parseQuality("Movie 4K Remaster 1080p"))
        assertEquals("480p", parseQuality("Show.S01E01.480p.HDTV"))
        assertEquals("480p", parseQuality("Show.S01E01.576p.HDTV"))
        assertEquals("4K", parseQuality("Movie.2160p.WEB-DL"))
        assertEquals("4K", parseQuality("Torrentio\n4k HDR"))
        assertEquals("4K", parseQuality("Movie.UHD.BluRay"))
        assertEquals("720p", parseQuality("Movie.720p.HDTV"))
        assertEquals("720p", parseQuality("Movie.HDTV"))
        assertEquals("SD", parseQuality("Movie.DVDRip"))
    }

    @Test fun oneMissingEpisodeSaysNothingAboutTheShow() {
        assertNull(availabilityOf(MediaType.TV, 3, 8, hasSources = false, camOnly = false))
        assertNull(availabilityOf(MediaType.TV, null, null, hasSources = false, camOnly = false))
        assertEquals(Availability(false, false), availabilityOf(MediaType.TV, 1, 1, false, false))
        assertEquals(Availability(false, false), availabilityOf(MediaType.MOVIE, null, null, false, false))
    }

    @Test fun anyEpisodeCanProveAShowHasSources() {
        assertEquals(Availability(true, false), availabilityOf(MediaType.TV, 3, 8, true, true))
        assertEquals(Availability(true, true), availabilityOf(MediaType.TV, 1, 1, true, true))
        assertEquals(Availability(true, true), availabilityOf(MediaType.MOVIE, null, null, true, true))
    }

    @Test fun camVerdictExpiresAndIsCheckedAgain() {
        val cam = SourceStatusEntity(1, MediaType.MOVIE, hasSources = true, camOnly = true, checkedAt = 0L)
        assertTrue(cam.isCurrentCam(SOURCE_CAM_TTL_MS - 1))
        assertFalse(cam.isDueForProbe(SOURCE_CAM_TTL_MS - 1))
        assertFalse(cam.isCurrentCam(SOURCE_CAM_TTL_MS))
        assertTrue(cam.isDueForProbe(SOURCE_CAM_TTL_MS))
        assertFalse(cam.copy(camOnly = false).isDueForProbe(Long.MAX_VALUE))
        assertTrue(cam.copy(hasSources = false, camOnly = false).isDueForProbe(SOURCE_EMPTY_TTL_MS))
    }

    @Test fun silentHostsAreNotAVerdictOnTheAddons() {
        val none = AddonCheck.NO_ANSWER
        val bad = AddonCheck.UNUSABLE
        assertTrue(mostlyUnanswered(listOf(none, none, bad)))
        assertFalse(mostlyUnanswered(listOf(none, bad, bad)))
        assertFalse(mostlyUnanswered(emptyList()))
    }
}
