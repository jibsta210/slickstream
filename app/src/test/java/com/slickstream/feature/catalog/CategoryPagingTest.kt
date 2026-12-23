package com.slickstream.feature.catalog

import com.slickstream.core.model.DataResult
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.repository.CatalogPage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CategoryPagingTest {

    @Test
    fun aFullyFilteredPageIsSkippedInsteadOfEndingTheList() = runTest {
        val run = loadUntilNew(listOf(film(1)), page = 1) { n ->
            result(if (n < 4) emptyList() else listOf(film(2)))
        }

        assertEquals(listOf(1, 2), run.items.map { it.id })
        assertEquals(4, run.page)
        assertFalse(run.endReached)
    }

    @Test
    fun aPageOfRepeatsIsSkippedToo() = runTest {
        val run = loadUntilNew(listOf(film(1)), page = 1) { n ->
            result(if (n == 2) listOf(film(1)) else listOf(film(1), film(3)))
        }

        assertEquals(listOf(1, 3), run.items.map { it.id })
        assertEquals(3, run.page)
    }

    @Test
    fun itGivesUpAfterThreeExtraPages() = runTest {
        var calls = 0
        val run = loadUntilNew(listOf(film(1)), page = 1) { calls++; result(emptyList()) }

        assertEquals(4, calls)
        assertEquals(5, run.page)
        assertFalse(run.endReached)
    }

    @Test
    fun theLastPageEndsTheListEvenWhenEmpty() = runTest {
        val run = loadUntilNew(listOf(film(1)), page = 1) { result(emptyList(), hasMore = false) }

        assertTrue(run.endReached)
        assertEquals(1, run.items.size)
    }

    @Test
    fun anErrorKeepsTheTitlesAndTheNextTryAsksForTheSamePage() = runTest {
        val run = loadUntilNew(listOf(film(1)), page = 3) { DataResult.Error("offline") }

        assertEquals(1, run.items.size)
        assertEquals(3, run.page)
        assertEquals("offline", run.error)
        assertFalse(run.endReached)
    }

    private fun result(items: List<MediaItem>, hasMore: Boolean = true) =
        DataResult.Success(CatalogPage(items, hasMore))

    private fun film(id: Int) = MediaItem(
        id = id,
        mediaType = MediaType.MOVIE,
        title = "Title $id",
        overview = "",
        posterUrl = null,
        backdropUrl = null,
        voteAverage = 0.0,
        releaseDate = null,
    )
}
