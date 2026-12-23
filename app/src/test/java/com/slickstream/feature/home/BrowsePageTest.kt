package com.slickstream.feature.home

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BrowsePageTest {

    private var onScreen = true

    private fun TestScope.page() = BrowsePage(this) { onScreen }

    private fun content(vararg titles: String) = pageOf(
        titles.mapIndexed { i, title ->
            MediaRowUi(
                title,
                listOf(
                    MediaItem(id = i, mediaType = MediaType.MOVIE, title = title, overview = "", posterUrl = null,
                        backdropUrl = "b$title", voteAverage = 0.0, releaseDate = null),
                ),
            )
        },
    )

    private fun BrowsePage.titles() = state.value.content.rows.map { it.title }

    @Test
    fun `an empty page fills row by row`() = runTest {
        val page = page()
        page.begin(isRefresh = false)
        assertTrue(page.state.value.isLoading)
        page.progress(content("A"))
        assertFalse(page.state.value.isLoading)
        page.finish(content("A", "B"), null, day = 1)
        assertEquals(listOf("A", "B"), page.titles())
        assertEquals(1L, page.loadedDay)
    }

    @Test
    fun `restored rows stay until the new set is complete`() = runTest {
        val page = page()
        page.begin(isRefresh = false)
        page.restore(content("Old"))
        assertFalse(page.state.value.isLoading)
        page.progress(content("A"))
        assertEquals(listOf("Old"), page.titles())
        page.finish(content("A", "B"), null, day = 1)
        assertEquals(listOf("A", "B"), page.titles())
    }

    @Test
    fun `a failed reload keeps the rows and is tried again`() = runTest {
        val page = page()
        page.begin(isRefresh = false)
        page.restore(content("Old", "Older", "Oldest"))
        page.finish(PageContent(), "offline", day = 1)
        page.finish(content("A"), "slow", day = 1)
        assertEquals(listOf("Old", "Older", "Oldest"), page.titles())
        assertNull(page.state.value.errorMessage)
        assertNull(page.loadedDay)
    }

    @Test
    fun `retry on the error screen shows loading, not an empty page`() = runTest {
        val page = page()
        page.begin(isRefresh = false)
        page.finish(PageContent(), "offline", day = 1)
        assertEquals("offline", page.state.value.errorMessage)
        page.begin(isRefresh = true)
        assertTrue(page.state.value.isLoading)
        assertFalse(page.state.value.isRefreshing)
        assertNull(page.state.value.errorMessage)
    }

    @Test
    fun `new rows wait until focus has left`() = runTest {
        val page = page()
        page.begin(isRefresh = false)
        page.restore(content("Old"))
        page.onFocusChanged(true)
        page.finish(content("New"), null, day = 1)
        assertEquals(listOf("Old"), page.titles())
        assertEquals("New", page.latest.rows.single().title)

        // Into Details: focus goes, but the page is off screen by the time that counts.
        page.onFocusChanged(false)
        onScreen = false
        advanceTimeBy(2_000)
        assertEquals(listOf("Old"), page.titles())

        // Back again: a moment without focus, then the poster has it once more.
        onScreen = true
        page.onFocusChanged(false)
        advanceTimeBy(300)
        page.onFocusChanged(true)
        advanceTimeBy(2_000)
        assertEquals(listOf("Old"), page.titles())

        page.onFocusChanged(false)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("New"), page.titles())
    }

    @Test
    fun `an unplayable title leaves the hero and its row`() = runTest {
        val page = page()
        page.begin(isRefresh = false)
        page.finish(content("A", "B"), null, day = 1)
        page.filterItems { items -> items.filterNot { it.title == "A" } }
        assertEquals(listOf("B"), page.titles())
        assertEquals("B", page.state.value.content.featured?.title)
    }
}
