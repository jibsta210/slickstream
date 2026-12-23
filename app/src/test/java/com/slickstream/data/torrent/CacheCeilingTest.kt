package com.slickstream.data.torrent

import org.junit.Assert.assertEquals
import org.junit.Test

class CacheCeilingTest {
    private val gb = 1024L * 1024 * 1024
    private val floor = TorrentCacheManager.MIN_FREE_SPACE_BYTES

    private fun ceiling(total: Long, usable: Long?, budget: Long = 4 * gb, reserve: Long = 0L) =
        TorrentCacheManager.cacheCeiling(total, usable, budget, reserve)

    @Test
    fun `the chosen budget applies when the disk has room`() = assertEquals(4 * gb, ceiling(3 * gb, 50 * gb))

    @Test
    fun `an incoming file bigger than the free space lowers the ceiling`() {
        // 3 GB cached, 3 GB free, 5 GB coming: 2 GB plus the floor has to go.
        assertEquals(gb - floor, ceiling(3 * gb, 3 * gb, reserve = 5 * gb))
    }

    @Test
    fun `a file that can never fit asks for everything`() = assertEquals(0L, ceiling(3 * gb, 3 * gb, reserve = 80 * gb))

    @Test
    fun `a full disk still evicts and an unreadable one does not`() {
        assertEquals(3 * gb - floor, ceiling(3 * gb, 0L))
        assertEquals(4 * gb, ceiling(3 * gb, null))
    }
}
