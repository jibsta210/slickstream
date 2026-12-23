package com.slickstream.tv.screen

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.feature.home.MediaRowUi
import org.junit.Assert.assertEquals
import org.junit.Test

class HeroItemsTest {

    private fun item(id: Int, backdrop: String? = "b$id") = MediaItem(
        id = id,
        mediaType = MediaType.MOVIE,
        title = "t$id",
        overview = "",
        posterUrl = null,
        backdropUrl = backdrop,
        voteAverage = 0.0,
        releaseDate = null,
    )

    @Test
    fun `the hero rotates through the renamed trending row`() {
        val rows = listOf(
            MediaRowUi("New Releases", listOf(item(1))),
            MediaRowUi("Trending Today", (10..19).map { item(it) }),
        )
        assertEquals(listOf(10, 11, 12, 13), heroItems(rows, item(10)).map { it.id })
    }

    @Test
    fun `without a trending row the first row is used`() {
        val rows = listOf(MediaRowUi("Family Movies", listOf(item(1), item(2, backdrop = null), item(3))))
        assertEquals(listOf(1, 3), heroItems(rows, null).map { it.id })
    }

    @Test
    fun `no usable artwork falls back to the featured title`() {
        val rows = listOf(MediaRowUi("Trending Today", listOf(item(1, backdrop = null))))
        assertEquals(listOf(9), heroItems(rows, item(9)).map { it.id })
        assertEquals(emptyList<Int>(), heroItems(emptyList(), null).map { it.id })
    }
}
