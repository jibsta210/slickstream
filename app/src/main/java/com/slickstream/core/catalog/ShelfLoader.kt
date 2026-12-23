package com.slickstream.core.catalog

import com.slickstream.core.model.DataResult
import com.slickstream.core.model.MediaItem
import com.slickstream.core.repository.CatalogRepository
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

/** Fetches a page plan of [Shelf]s concurrently and hands back rows in plan order as they arrive. */
object ShelfLoader {

    /** What one shelf's requests brought back, before de-duplication. */
    class Loaded(val shelf: Shelf, val items: List<MediaItem>, val error: String? = null)

    data class Result(val rows: List<Pair<Shelf, List<MediaItem>>>, val firstError: String?)

    /** One per page load. Just under the TMDB client's own limit, so a request's time limit is never
     *  spent waiting in OkHttp's queue. */
    fun newGate() = Semaphore(14)

    /** One list request with a time limit, so a stalled connection costs a row and not the page. */
    suspend fun limited(
        gate: Semaphore,
        request: suspend () -> DataResult<List<MediaItem>>,
    ): DataResult<List<MediaItem>> = gate.withPermit {
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) { request() }
            ?: DataResult.Error("TMDB is slow to respond. Try again.")
    }

    suspend fun fetch(
        catalog: CatalogRepository,
        shelf: Shelf,
        today: Shelves.Date,
        salt: Int,
        gate: Semaphore,
    ): Loaded = coroutineScope {
        // Two consecutive pages: de-duplication eats the head of later rows, so each shelf
        // needs depth to still fill a row with titles you haven't already scrolled past.
        val page = Shelves.pageFor(shelf, today, salt)
        val pages = listOf(page, page + 1).map { p ->
            async { limited(gate) { catalog.getShelf(shelf, p) } }
        }.awaitAll()
        Loaded(
            shelf = shelf,
            items = pages.flatMap { (it as? DataResult.Success)?.data.orEmpty() }.distinctBy(Shelves::key),
            error = pages.filterIsInstance<DataResult.Error>().firstOrNull()?.message,
        )
    }

    /**
     * Run every part of a page at once. [onProgress] gets the finished rows from the top down to the
     * first part still loading, so rows are only ever added at the bottom and nothing on screen moves.
     * A null part has nothing to show. [dedupe] keeps each title once per page (see [Shelves.dedupe]).
     */
    suspend fun load(
        parts: List<suspend () -> Loaded?>,
        dedupe: Boolean = true,
        onProgress: suspend (Result) -> Unit = {},
    ): Result = coroutineScope {
        val running = parts.map { part -> async { part() } }
        val page = Shelves.Deduper()
        val rows = ArrayList<Pair<Shelf, List<MediaItem>>>()
        val titles = HashSet<String>()
        var firstError: String? = null
        running.forEachIndexed { i, part ->
            part.await()?.let { loaded ->
                if (firstError == null) firstError = loaded.error
                val items = if (dedupe) page.fresh(loaded.items) else loaded.items.ifEmpty { null }
                // The screens key rows by title, so a title may appear only once.
                if (items != null && titles.add(loaded.shelf.title)) rows += loaded.shelf to items
            }
            // Several parts ready together are one update.
            if (rows.isNotEmpty() && running.getOrNull(i + 1)?.isCompleted == false) {
                onProgress(Result(rows.toList(), firstError))
            }
        }
        Result(rows.toList(), firstError)
    }

    private const val REQUEST_TIMEOUT_MS = 10_000L
}
