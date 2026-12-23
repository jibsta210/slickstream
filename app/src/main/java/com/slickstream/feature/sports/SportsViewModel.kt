package com.slickstream.feature.sports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.slickstream.core.model.DataResult
import com.slickstream.feature.live.LivePlaybackHolder
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Drives the Live Sports tab: a category chip rail (sport / league + a pinned "Live now") over a
 * list of events. Tapping an event resolves its feeds into a picker; choosing one stashes it for
 * the live player. All keyless, via [SportsRepository].
 */
@HiltViewModel
class SportsViewModel @Inject constructor(
    private val repo: SportsRepository,
    private val playbackHolder: LivePlaybackHolder,
    private val diagnostics: com.slickstream.core.diagnostics.Diagnostics,
) : ViewModel() {

    data class State(
        val enabled: Boolean = true,
        val categories: List<SportCategory> = emptyList(),
        val selectedId: String? = null,
        val events: List<SportEvent> = emptyList(),
        val loadingCategories: Boolean = true,
        val loadingEvents: Boolean = false,
        val error: String? = null,
    )

    /** Stream picker shown when an event is tapped. */
    data class StreamSheet(
        val event: SportEvent,
        val loading: Boolean = true,
        val streams: List<SportStream> = emptyList(),
        val error: String? = null,
    )

    private val _state = MutableStateFlow(State(enabled = repo.enabled, loadingCategories = repo.enabled))
    val state: StateFlow<State> = _state.asStateFlow()

    private val _sheet = MutableStateFlow<StreamSheet?>(null)
    val sheet: StateFlow<StreamSheet?> = _sheet.asStateFlow()

    // Declared before `init`, whose load may already set them.
    private var eventsJob: Job? = null
    private var refreshJob: Job? = null
    private var streamsJob: Job? = null
    private var lastLoadedAtMs = 0L

    init {
        if (repo.enabled) loadCategories()
    }

    fun loadCategories() {
        if (!repo.enabled) {
            _state.value = State(enabled = false, loadingCategories = false)
            return
        }
        refreshJob?.cancel()
        _state.update { it.copy(loadingCategories = true, error = null) }
        viewModelScope.launch {
            when (val r = repo.categories()) {
                is DataResult.Success -> {
                    val cats = r.data.distinctBy { it.id }
                    val first = cats.firstOrNull()
                    _state.update { it.copy(categories = cats, loadingCategories = false) }
                    first?.let { select(it.id) }
                }
                is DataResult.Error ->
                    _state.update { it.copy(loadingCategories = false, error = r.message) }
            }
        }
    }

    /**
     * Called whenever the screen comes back to the front. Reloads the sports and the selected list once
     * they are over a minute old, leaving the current list up meanwhile (and if the reload fails).
     */
    fun refreshIfStale() {
        val s = _state.value
        if (!s.enabled || s.loadingCategories || s.loadingEvents) return
        val id = s.selectedId
        if (s.categories.isEmpty() || id == null) {
            loadCategories()
            return
        }
        if (s.error != null) {
            select(id)
            return
        }
        if (System.currentTimeMillis() - lastLoadedAtMs < STALE_MS) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            val cats = (repo.categories() as? DataResult.Success)?.data ?: return@launch
            val events = (repo.events(id) as? DataResult.Success)?.data ?: return@launch
            lastLoadedAtMs = System.currentTimeMillis()
            _state.update {
                it.copy(
                    categories = SportsRefresh.categories(it.categories, cats, it.selectedId),
                    events = SportsRefresh.events(it.events, events, lastFocusedEventId),
                )
            }
        }
    }

    /**
     * The event card the cursor was last on, so returning from the live player puts you back on the
     * GAME you were watching rather than dumping focus at the top of the screen.
     *
     * Deliberately held on the ViewModel, not in the composable. The Sports screen LEAVES COMPOSITION
     * while the player is on top of it, so anything in a `remember` is gone by the time you press Back
     * — which is exactly why focus used to reset. This ViewModel is scoped to the Sports back-stack
     * entry, which stays alive underneath the player, so this field survives precisely as long as the
     * screen it describes. Plain var, not State: nothing should recompose when it changes, it is read
     * once on the way back in.
     */
    var lastFocusedEventId: String? = null
        private set

    /** Called as the D-pad moves across the grid. Cheap by design — a field write per focus change. */
    fun rememberFocusedEvent(id: String) { lastFocusedEventId = id }

    fun select(categoryId: String) {
        // Select-on-focus drives this from the TV chip rail, so ignore re-selecting the current tab
        // and cancel any in-flight load when the tab changes (no stale results racing in).
        // A failed or empty list may be asked for again: that is how the user retries it.
        val s = _state.value
        if (s.selectedId == categoryId && s.error == null && (s.loadingEvents || s.events.isNotEmpty())) return
        eventsJob?.cancel()
        refreshJob?.cancel()
        _state.update { it.copy(selectedId = categoryId, loadingEvents = true, events = emptyList(), error = null) }
        eventsJob = viewModelScope.launch {
            when (val r = repo.events(categoryId)) {
                // distinctBy id: the provider lists the SAME PPV event in multiple categories (and
                // sometimes twice in "Live now"), and the events grid keys on id — a duplicate id made
                // Compose's LazyColumn/Row throw IllegalArgumentException (the instant Android-TV sports
                // crash on stream select, once a recompose re-measured the list).
                is DataResult.Success -> {
                    lastLoadedAtMs = System.currentTimeMillis()
                    _state.update { it.copy(events = r.data.distinctBy { e -> e.id }, loadingEvents = false) }
                }
                is DataResult.Error -> _state.update { it.copy(loadingEvents = false, error = r.message) }
            }
        }
    }

    fun retry() = loadCategories()

    fun openStreams(event: SportEvent) {
        streamsJob?.cancel()
        _sheet.value = StreamSheet(event = event, loading = true)
        streamsJob = viewModelScope.launch {
            val r = repo.streams(event)
            _sheet.update { current ->
                // Never fill another game's picker with these feeds.
                if (current == null || current.event.id != event.id) return@update current
                when (r) {
                    is DataResult.Success -> {
                        val streams = r.data.distinctBy { s -> s.id }   // same guard for the feed list's keys
                        current.copy(
                            loading = false,
                            streams = streams,
                            error = if (streams.isEmpty()) "No live feeds for this event yet." else null,
                        )
                    }
                    is DataResult.Error -> current.copy(loading = false, error = r.message)
                }
            }
        }
    }

    fun dismissStreams() {
        streamsJob?.cancel()
        _sheet.value = null
    }

    /** Stash the chosen feed for [com.slickstream.feature.live.LivePlayerViewModel] and clear the sheet. */
    fun prepareToPlay(sheet: StreamSheet, stream: SportStream) {
        diagnostics.breadcrumb(
            "sports.prepareToPlay id=${stream.id} needsResolution=${stream.needsResolution} " +
                "feeds=${sheet.streams.size}",
        )
        val feeds = sheet.streams.map {
            com.slickstream.feature.live.LivePlaybackHolder.Feed(it.label, it.url, it.headers, it.needsResolution, it.pageReferer)
        }
        playbackHolder.set(
            title = sheet.event.title,
            feeds = feeds,
            index = sheet.streams.indexOf(stream).coerceAtLeast(0),
        )
        _sheet.value = null
        diagnostics.breadcrumb("sports.prepareToPlay done -> navigating to live player")
    }

    private companion object {
        /** Matches how long the repository keeps a schedule, so a refresh really fetches a new one. */
        const val STALE_MS = 60_000L
    }
}

/** How a background refresh is merged into what is on screen. */
internal object SportsRefresh {

    /** The new chip row. The selected sport keeps its chip even when its last game has just finished. */
    fun categories(shown: List<SportCategory>, fresh: List<SportCategory>, selectedId: String?): List<SportCategory> {
        val cats = fresh.distinctBy { it.id }
        val index = shown.indexOfFirst { it.id == selectedId }
        if (index < 0 || cats.any { it.id == selectedId }) return cats
        return cats.toMutableList().apply { add(index.coerceAtMost(size), shown[index]) }
    }

    /**
     * The new event list. A game that has ended drops off, except the one the TV cursor was last on:
     * removing the focused card would leave the remote with nothing focused. It stays, no longer live.
     */
    fun events(shown: List<SportEvent>, fresh: List<SportEvent>, focusedId: String?): List<SportEvent> {
        val events = fresh.distinctBy { it.id }
        val index = shown.indexOfFirst { it.id == focusedId }
        if (index < 0 || events.any { it.id == focusedId }) return events
        return events.toMutableList().apply { add(index.coerceAtMost(size), shown[index].copy(isLive = false)) }
    }
}
