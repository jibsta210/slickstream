package com.slickstream.data.torrent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BandwidthPolicyTest {
    private fun yields(download: String?, playing: Set<String>, finished: Set<String> = emptySet()) =
        BandwidthPolicy.playbackNeedsBandwidth(download, playing, finished)

    @Test
    fun `a download yields to another title being watched`() = assertTrue(yields("a", setOf("b")))

    @Test
    fun `a download runs free when nothing is playing`() = assertFalse(yields("a", emptySet()))

    @Test
    fun `a download of the title being watched is never slowed`() {
        assertFalse(yields("a", setOf("a")))
        assertFalse(yields("a", setOf("a", "b")))
    }

    @Test
    fun `a title already fully on disk needs no bandwidth`() {
        assertFalse(yields("a", setOf("b"), finished = setOf("b")))
        assertTrue(yields("a", setOf("b", "c"), finished = setOf("b")))
    }

    @Test
    fun `a direct download has no torrent of its own`() = assertTrue(yields(null, setOf("b")))
}
