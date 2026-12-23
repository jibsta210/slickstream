package com.slickstream.feature.home

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HomeSnapshotStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val folder by lazy { File(temp.root, "home") }
    private val store by lazy { HomeSnapshotStore({ folder }, Json { ignoreUnknownKeys = true; explicitNulls = false }) }

    private val show = MediaItem(id = 7, mediaType = MediaType.TV, title = "Show", overview = "o", posterUrl = "p",
        backdropUrl = null, voteAverage = 8.5, releaseDate = "2026-01-02", genreIds = listOf(18, 35),
        originalLanguage = "en")
    private val snapshot = HomeSnapshot(pageOf(listOf(MediaRowUi("Row", listOf(show)))), listOf(newEpisodeItem(show, 2, 3)))

    @Test
    fun `a snapshot comes back as it was`() = runBlocking {
        store.write("me", false, snapshot)
        assertEquals(snapshot, store.read("me", false))
    }

    @Test
    fun `never shown to another profile or after the kids flag changed`() = runBlocking {
        store.write("me", false, snapshot)
        assertNull(store.read("me", true))
        assertNull(store.read("kid", true))
        // Two ids that share a file name still don't share a Home.
        store.write("a/b", false, snapshot)
        assertNull(store.read("a_b", false))
    }

    @Test
    fun `a damaged file is ignored`() = runBlocking {
        store.write("me", false, snapshot)
        folder.listFiles()!!.forEach { it.writeText("{\"profileId\":") }
        assertNull(store.read("me", false))
        assertEquals(emptyMap<String, NextEpisode>(), store.readNextEpisodes())
    }

    @Test
    fun `next episodes survive, including none yet`() = runBlocking {
        val answers = mapOf("1:1:1" to NextEpisode(1, 2, 5), "2:1:9" to NextEpisode(resolvedAt = 6))
        store.writeNextEpisodes(answers)
        assertEquals(answers, store.readNextEpisodes())
    }
}
