package com.slickstream.feature.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.slickstream.core.catalog.Shelf
import com.slickstream.core.catalog.ShelfLoader
import com.slickstream.core.catalog.Shelves
import com.slickstream.core.model.DataResult
import com.slickstream.core.model.Genre
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.Profile
import com.slickstream.core.repository.CatalogRepository
import com.slickstream.feature.home.BrowsePage
import com.slickstream.feature.home.HomeUiState
import com.slickstream.feature.home.MediaRowUi
import com.slickstream.feature.home.pageOf
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Backs the dedicated Movies / TV tabs. Same shape as the Home screen ([HomeUiState] +
 * [MediaRowUi]) but scoped to a single [MediaType], with Trending / Popular / Top-Rated / New
 * rows plus a few genre carousels so each tab feels like a full catalog.
 */
@HiltViewModel
class CatalogViewModel @Inject constructor(
    private val catalog: CatalogRepository,
    private val profileRepository: com.slickstream.core.repository.ProfileRepository,
) : ViewModel() {

    /** Bumped by retry so it rotates in different shelves. */
    private var salt = 0

    private val _state = MutableStateFlow(HomeUiState())
    val state: StateFlow<HomeUiState> = _state.asStateFlow()

    private val page = BrowsePage(viewModelScope) { _state.subscriptionCount.value > 0 }

    /** The full genre list for the current tab, surfaced as browseable category chips. */
    private val _genres = MutableStateFlow<List<Genre>>(emptyList())
    val genres: StateFlow<List<Genre>> = _genres.asStateFlow()

    private var loadedType: MediaType? = null

    /** The in-flight load. Each fetch cancels the previous one, so an adult load can never finish on top
     *  of a kids profile's rows. */
    private var loadJob: Job? = null

    init {
        page.state
            .onEach {
                _state.value = HomeUiState(
                    isLoading = it.isLoading,
                    isRefreshing = it.isRefreshing,
                    errorMessage = it.errorMessage,
                    featured = it.content.featured,
                    rows = it.content.rows,
                )
            }
            .launchIn(viewModelScope)

        // Re-fetch on a profile identity/kids change: the repository gates content by the ACTIVE
        // profile, so rows loaded for an adult profile must not survive a switch to a kids profile
        // (this VM outlives the screen on the nav back stack). drop(1) skips the profile the screen's
        // own load() already waits for.
        profileRepository.activeProfile
            .filterNotNull()
            .map { it.id to it.isKids }
            .distinctUntilChanged()
            .drop(1)
            .onEach { loadedType?.let(::startOver) }
            .launchIn(viewModelScope)

        // Back on screen: rows from an earlier day are replaced once the new ones are complete.
        _state.subscriptionCount
            .map { it > 0 }
            .distinctUntilChanged()
            .filter { it }
            .onEach {
                val type = loadedType
                val today = Shelves.Date.today().epochDay
                if (type != null && loadJob?.isActive != true && page.loadedDay != today) fetch(type)
            }
            .launchIn(viewModelScope)
    }

    /** Idempotent: the screen calls this with its [MediaType]; re-loads only on a type change. */
    fun load(mediaType: MediaType) {
        if (loadedType == mediaType) return
        loadedType = mediaType
        startOver(mediaType)
    }

    fun retry() {
        salt++
        loadedType?.let { fetch(it, isRefresh = true) }
    }

    /** D-pad focus entered or left the page (TV). New rows wait for it to leave. */
    fun onContentFocusChanged(focused: Boolean) = page.onFocusChanged(focused)

    private fun startOver(mediaType: MediaType) {
        loadJob?.cancel()
        page.reset()
        _genres.value = emptyList()
        fetch(mediaType)
    }

    private fun fetch(mediaType: MediaType, isRefresh: Boolean = false) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            page.begin(isRefresh)
            // Never decided on "not known yet": that would start an adult load for a kids profile.
            val profile = profileRepository.activeProfile.filterNotNull().first()
            val day = Shelves.Date.today()
            val result = coroutineScope {
                val genres = async { loadGenres(mediaType) }
                ShelfLoader.load(
                    parts = if (profile.isKids) kidsParts(mediaType, genres) else shelfParts(mediaType, day, genres),
                    dedupe = !profile.isKids,
                    onProgress = { if (isCurrent(profile)) page.progress(pageOf(it.toRows())) },
                )
            }
            if (isCurrent(profile)) page.finish(pageOf(result.toRows()), result.firstError, day.epochDay)
        }
    }

    private fun isCurrent(profile: Profile): Boolean =
        profileRepository.activeProfile.value?.let { it.id == profile.id && it.isKids == profile.isKids } == true

    private fun ShelfLoader.Result.toRows(): List<MediaRowUi> =
        rows.map { (shelf, items) -> MediaRowUi(shelf.title, items) }

    private suspend fun loadGenres(mediaType: MediaType): List<Genre> {
        val all = withTimeoutOrNull(GENRES_TIMEOUT_MS) { catalog.getGenres(mediaType) }?.getOrNull().orEmpty()
        if (all.isNotEmpty()) _genres.value = all
        return all
    }

    /** The first row briefly waits for the category chips above it, so they don't push it down. */
    private suspend fun withChips(
        genres: Deferred<List<Genre>>,
        row: suspend () -> ShelfLoader.Loaded,
    ): ShelfLoader.Loaded = coroutineScope {
        val loading = async { row() }
        withTimeoutOrNull(CHIPS_WAIT_MS) { genres.join() }
        loading.await()
    }

    /** Adult Movies/TV tab: its own new releases, a rotating set of shelves, then genre carousels on
     *  rotating pages — all de-duplicated against each other (core/catalog/Shelves). */
    private fun shelfParts(
        mediaType: MediaType,
        day: Shelves.Date,
        genres: Deferred<List<Genre>>,
    ): List<suspend () -> ShelfLoader.Loaded?> {
        val gate = ShelfLoader.newGate()
        val rotation = salt
        return buildList<suspend () -> ShelfLoader.Loaded?> {
            Shelves.tab(mediaType, day, rotation).forEachIndexed { i, shelf ->
                if (i == 0) add { withChips(genres) { ShelfLoader.fetch(catalog, shelf, day, rotation, gate) } }
                else add { ShelfLoader.fetch(catalog, shelf, day, rotation, gate) }
            }
            repeat(GENRE_ROWS) { n ->
                add {
                    Shelves.rotate(genres.await(), GENRE_ROWS, day.epochDay + rotation + mediaType.ordinal)
                        .getOrNull(n)
                        ?.let { ShelfLoader.fetch(catalog, Shelves.genre(mediaType, it.id, it.name), day, rotation, gate) }
                }
            }
        }
    }

    /** Kids profile: the kid-safe rows (the repository caps every call by rating). */
    private fun kidsParts(
        mediaType: MediaType,
        genres: Deferred<List<Genre>>,
    ): List<suspend () -> ShelfLoader.Loaded?> {
        val gate = ShelfLoader.newGate()
        val isMovie = mediaType == MediaType.MOVIE
        suspend fun row(title: String, request: suspend () -> DataResult<List<MediaItem>>): ShelfLoader.Loaded {
            val result = ShelfLoader.limited(gate, request)
            return ShelfLoader.Loaded(
                shelf = Shelf("kids-$title", title, Shelf.Source.DISCOVER, mediaType),
                items = result.getOrNull().orEmpty(),
                error = (result as? DataResult.Error)?.message,
            )
        }
        return buildList<suspend () -> ShelfLoader.Loaded?> {
            add {
                withChips(genres) {
                    row(if (isMovie) "Trending Movies" else "Trending Shows") { catalog.getTrending(mediaType) }
                }
            }
            add { row("Popular") { catalog.getPopular(mediaType) } }
            add { row("Top Rated") { catalog.getTopRated(mediaType) } }
            add { row(if (isMovie) "Now Playing" else "On The Air") { catalog.getNewAndUpcoming(mediaType) } }
            repeat(KIDS_GENRE_ROWS) { n ->
                add {
                    genres.await().getOrNull(n)?.let { g -> row(g.name) { catalog.getByGenre(mediaType, g.id) } }
                }
            }
        }
    }

    private companion object {
        const val GENRE_ROWS = 5
        const val KIDS_GENRE_ROWS = 4
        const val GENRES_TIMEOUT_MS = 10_000L
        const val CHIPS_WAIT_MS = 1_500L
    }
}
