package com.slickstream.core.catalog

import com.slickstream.core.model.DataResult
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShelfLoaderTest {

    private fun items(ids: IntRange) = ids.map {
        MediaItem(id = it, mediaType = MediaType.MOVIE, title = "t$it", overview = "", posterUrl = null,
            backdropUrl = null, voteAverage = 0.0, releaseDate = null)
    }

    private fun part(title: String, ids: IntRange, afterMs: Long): suspend () -> ShelfLoader.Loaded? = {
        delay(afterMs)
        ShelfLoader.Loaded(Shelf(title, title, Shelf.Source.TRENDING_DAY, null), items(ids))
    }

    private fun ShelfLoader.Result.titles() = rows.map { it.first.title }

    @Test
    fun `rows are only ever added at the bottom, whatever order they arrive in`() = runTest {
        val seen = ArrayList<List<String>>()
        val result = ShelfLoader.load(
            listOf(part("A", 1..10, 100), part("B", 11..20, 300), part("C", 21..30, 50), part("D", 31..40, 400)),
            onProgress = { seen += it.titles() },
        )
        assertEquals(listOf(listOf("A"), listOf("A", "B", "C")), seen)
        assertEquals(listOf("A", "B", "C", "D"), result.titles())
    }

    @Test
    fun `titles are de-duplicated in page order, not arrival order`() = runTest {
        val result = ShelfLoader.load(listOf(part("A", 1..10, 100), part("B", 5..20, 10)))
        assertEquals((11..20).toList(), result.rows[1].second.map { it.id })
    }

    @Test
    fun `empty parts and repeated titles leave no row`() = runTest {
        val result = ShelfLoader.load(listOf(part("A", 1..10, 0), { null }, part("A", 11..20, 0)))
        assertEquals(listOf("A"), result.titles())
    }

    @Test
    fun `a stalled request becomes an error`() = runTest {
        val result = ShelfLoader.limited(ShelfLoader.newGate()) { awaitCancellation() }
        assertTrue(result is DataResult.Error)
    }
}
