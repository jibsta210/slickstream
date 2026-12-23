package com.slickstream.feature.catalog

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.slickstream.core.model.DataResult
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.repository.CatalogPage
import com.slickstream.core.repository.CatalogRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Backs the full-screen "browse one genre" grid (e.g. Kids, Action) reached from the category
 * chips on the Movies / TV tabs. Pages through TMDB discover-by-genre, appending as the user
 * scrolls. Used by both the phone [CategoryScreen] and the TV TvCategoryScreen.
 */
@HiltViewModel
class CategoryViewModel @Inject constructor(
    private val catalog: CatalogRepository,
) : ViewModel() {

    data class State(
        val items: List<MediaItem> = emptyList(),
        val isLoading: Boolean = false,
        val isPaging: Boolean = false,
        val error: String? = null,
        val endReached: Boolean = false,
        /** The last attempt to load more added nothing, so the grid offers a retry. */
        val pagingFailed: Boolean = false,
    ) {
        val isEmpty: Boolean get() = items.isEmpty()
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** In-grid search text. Filtering is purely client-side over already-loaded pages. */
    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    /**
     * Items to render: when [query] is non-blank, the loaded items whose title contains the query
     * (case-insensitive); otherwise the full loaded list. Note: this filters loaded results only —
     * paging via [loadMore] still walks the complete genre list, not the filtered subset.
     *
     * The query is debounced (~200ms) so the whole grid isn't re-filtered/recomposed on every
     * keystroke; [setQuery] still updates the text field instantly. [onStart] re-emits the current
     * query so the first filtered list isn't delayed by the debounce on initial subscription.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    val visibleItems: StateFlow<List<MediaItem>> = combine(
        _state,
        _query.debounce(200).onStart { emit(_query.value) },
    ) { state, query ->
        val q = query.trim()
        if (q.isBlank()) state.items
        else state.items.filter { it.title.contains(q, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun setQuery(text: String) {
        _query.value = text
    }

    private var mediaType: MediaType? = null
    private var genreId: Int = -1
    private var page = 0
    private var loading = false

    /** Idempotent: re-fetches only when the (type, genre) pair changes. */
    fun init(type: MediaType, genreId: Int) {
        if (this.mediaType == type && this.genreId == genreId && _state.value.items.isNotEmpty()) return
        this.mediaType = type
        this.genreId = genreId
        _query.value = ""
        page = 0
        _state.value = State(isLoading = true)
        loadNext()
    }

    fun loadMore() {
        if (!loading && !_state.value.endReached && !_state.value.isLoading) loadNext()
    }

    fun retry() {
        page = 0
        _state.value = State(isLoading = true)
        loadNext()
    }

    private fun loadNext() {
        val type = mediaType ?: return
        if (loading) return
        loading = true
        viewModelScope.launch {
            val before = _state.value.items
            if (before.isNotEmpty()) _state.update { it.copy(isPaging = true, pagingFailed = false) }
            val run = loadUntilNew(before, page) { catalog.getGenrePage(type, genreId, it) }
            page = run.page
            _state.update {
                it.copy(
                    items = run.items,
                    isLoading = false,
                    isPaging = false,
                    error = if (run.items.isEmpty()) run.error else null,
                    endReached = run.endReached,
                    pagingFailed = run.items.size == before.size && !run.endReached,
                )
            }
            loading = false
        }
    }
}

/** Where the grid stands after one "load more". */
internal data class PagingRun(
    val items: List<MediaItem>,
    val page: Int,
    val endReached: Boolean,
    val error: String? = null,
)

/**
 * Load the page after [page], continuing past pages that add nothing new (all filtered out, or all
 * repeats) so the grid doesn't stop at one. Gives up after [MAX_PAGES_PER_RUN] pages.
 */
internal suspend fun loadUntilNew(
    items: List<MediaItem>,
    page: Int,
    load: suspend (Int) -> DataResult<CatalogPage>,
): PagingRun {
    var last = page
    repeat(MAX_PAGES_PER_RUN) {
        when (val result = load(last + 1)) {
            is DataResult.Error -> return PagingRun(items, last, endReached = false, error = result.message)
            is DataResult.Success -> {
                last++
                val merged = (items + result.data.items).distinctBy { "${it.mediaType.name}-${it.id}" }
                val end = !result.data.hasMore
                if (merged.size > items.size || end) return PagingRun(merged, last, endReached = end)
            }
        }
    }
    return PagingRun(items, last, endReached = false)
}

/** The page asked for, plus up to 3 more when it adds nothing. */
private const val MAX_PAGES_PER_RUN = 4
