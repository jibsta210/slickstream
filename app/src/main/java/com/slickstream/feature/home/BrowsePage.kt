package com.slickstream.feature.home

import com.slickstream.core.model.MediaItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The catalog part of a browse page: the hero and the rows under it. */
internal data class PageContent(
    val rows: List<MediaRowUi> = emptyList(),
    val featured: MediaItem? = null,
)

internal data class PageState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val content: PageContent = PageContent(),
)

/** The hero: the first title with a backdrop, looking at the top row first. */
internal fun heroOf(rows: List<MediaRowUi>): MediaItem? =
    rows.asSequence().flatMap { it.items.asSequence() }.firstOrNull { !it.backdropUrl.isNullOrBlank() }
        ?: rows.firstOrNull()?.items?.firstOrNull()

internal fun pageOf(rows: List<MediaRowUi>) = PageContent(rows, heroOf(rows))

/** This page with only the titles [keep] lets through. */
internal fun PageContent.keeping(keep: (List<MediaItem>) -> List<MediaItem>): PageContent {
    val kept = rows.map { it.copy(items = keep(it.items)) }.filter { it.items.isNotEmpty() }
    return PageContent(kept, featured?.takeIf { keep(listOf(it)).isNotEmpty() } ?: heroOf(kept))
}

/**
 * What a browse page shows while it loads and reloads (Home, Movies, TV). The rules:
 *  - an empty page fills from the top down, one row after another;
 *  - a page that already has rows keeps them until the new set is complete, then swaps once;
 *  - a failed reload never takes working rows away;
 *  - while D-pad focus is inside the rows the swap waits, so focus is never pulled from under the user.
 *
 * Main thread only.
 */
internal class BrowsePage(
    private val scope: CoroutineScope,
    private val isOnScreen: () -> Boolean,
) {
    private val _state = MutableStateFlow(PageState())
    val state: StateFlow<PageState> = _state.asStateFlow()

    /** The day the current rows were loaded for; null until a load succeeds. */
    var loadedDay: Long? = null
        private set

    private var filling = true
    private var pending: PageContent? = null
    private var hasFocus = false
    private var focusLeft: Job? = null

    /** The newest rows, shown or still waiting for focus to leave. */
    val latest: PageContent get() = pending ?: _state.value.content

    /** Forget everything (another profile or another tab). */
    fun reset() {
        pending = null
        loadedDay = null
        filling = true
        _state.value = PageState()
    }

    fun begin(isRefresh: Boolean) {
        filling = _state.value.content.rows.isEmpty()
        _state.update { it.copy(isLoading = filling, isRefreshing = isRefresh && !filling, errorMessage = null) }
    }

    /** Show last session's rows while the load runs. */
    fun restore(content: PageContent) {
        if (!filling || content.rows.isEmpty()) return
        filling = false
        _state.update { it.copy(isLoading = false, content = content) }
    }

    fun progress(content: PageContent) {
        if (filling && content.rows.isNotEmpty()) _state.update { it.copy(isLoading = false, content = content) }
    }

    fun finish(content: PageContent, error: String?, day: Long) {
        val current = _state.value.content
        if (!filling && !isUsableReload(current, content, error)) {
            _state.update { it.copy(isLoading = false, isRefreshing = false) }
            return
        }
        if (content.rows.isEmpty()) {
            _state.update {
                it.copy(
                    isLoading = false,
                    isRefreshing = false,
                    errorMessage = error ?: "Couldn't load content. Check your connection and try again.",
                )
            }
            return
        }
        loadedDay = day
        if (!filling && hasFocus) {
            pending = content.takeIf { it != current }
            _state.update { it.copy(isLoading = false, isRefreshing = false) }
        } else {
            pending = null
            _state.value = PageState(isLoading = false, content = content)
        }
        filling = false
    }

    /** Drop titles found unplayable after the rows were shown. */
    fun filterItems(keep: (List<MediaItem>) -> List<MediaItem>) {
        pending = pending?.keeping(keep)
        _state.update { it.copy(content = it.content.keeping(keep)) }
    }

    /**
     * D-pad focus entered or left the page. Focus also drops out for a moment when Details opens over
     * the page and when it comes back, so leaving only counts once it has lasted, on screen.
     */
    fun onFocusChanged(focused: Boolean) {
        focusLeft?.cancel()
        if (focused) {
            hasFocus = true
        } else if (hasFocus) {
            focusLeft = scope.launch {
                delay(FOCUS_SETTLE_MS)
                if (!isOnScreen()) return@launch
                hasFocus = false
                pending?.let { next -> _state.update { it.copy(content = next) } }
                pending = null
            }
        }
    }

    private companion object {
        const val FOCUS_SETTLE_MS = 1_000L
    }
}

/** A reload that lost most of the page to errors is worse than the rows already on screen. */
internal fun isUsableReload(current: PageContent, next: PageContent, error: String?): Boolean =
    next.rows.isNotEmpty() && (error == null || next.rows.size * 2 >= current.rows.size)
