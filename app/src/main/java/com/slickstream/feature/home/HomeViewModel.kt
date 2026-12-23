package com.slickstream.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.slickstream.core.catalog.RegionFilter
import com.slickstream.core.catalog.Shelf
import com.slickstream.core.catalog.ShelfLoader
import com.slickstream.core.catalog.Shelves
import com.slickstream.core.model.DataResult
import com.slickstream.core.model.FavoriteItem
import com.slickstream.core.model.MediaDetails
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.WatchHistoryItem
import com.slickstream.core.model.hasAired
import com.slickstream.core.model.isoToday
import com.slickstream.core.repository.CatalogRepository
import com.slickstream.core.repository.LibraryRepository
import com.slickstream.core.repository.ProfileRepository
import com.slickstream.data.settings.SettingsRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * One named carousel of catalog cards on the Home/Discover screen.
 */
data class MediaRowUi(
    val title: String,
    val items: List<MediaItem>,
)

/**
 * Immutable snapshot driving [HomeScreen]. The screen renders a [HeroBanner] for [featured],
 * an optional "Continue Watching" row from [continueWatching], then the catalog [rows].
 */
data class HomeUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val featured: MediaItem? = null,
    val continueWatching: List<WatchHistoryItem> = emptyList(),
    /** Favourite shows you're CAUGHT UP on that just got a fresh episode (within the last few weeks).
     *  Each row's [WatchHistoryItem.progress] points at the new episode (0%), ready to play. */
    val newEpisodes: List<WatchHistoryItem> = emptyList(),
    val rows: List<MediaRowUi> = emptyList(),
) {
    val isEmpty: Boolean get() = featured == null && rows.isEmpty()
}

/** Whose Home is on screen. Everything per-profile carries it, so nothing leaks across a switch. */
private data class Owner(val profileId: String, val isKids: Boolean)

private data class Owned<T>(val owner: Owner, val value: T)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val catalogRepository: CatalogRepository,
    private val libraryRepository: LibraryRepository,
    private val profileRepository: ProfileRepository,
    private val settingsRepository: SettingsRepository,
    downloadManager: com.slickstream.data.download.DownloadManager,
    private val sourceRepository: com.slickstream.core.repository.SourceRepository,
    private val sourceStatusStore: com.slickstream.data.source.SourceStatusStore,
    private val snapshots: HomeSnapshotStore,
) : ViewModel() {

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private fun isOnScreen() = _uiState.subscriptionCount.value > 0

    /** The hero and catalog rows; the library rails below are merged in to make [uiState]. */
    private val page = BrowsePage(viewModelScope, ::isOnScreen)

    /** True when the user has at least one download — used to offer "View downloads" on the offline
     *  error screen, since the whole catalog UI is TMDB-gated and dead with no network. */
    val hasDownloads: StateFlow<Boolean> =
        downloadManager.downloads
            .map { it.isNotEmpty() }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** The active profile once it is really known — never the start-up placeholder. */
    private val activeOwner: Flow<Owner> = profileRepository.activeProfile
        .filterNotNull()
        .map { Owner(it.id, it.isKids) }
        .distinctUntilChanged()

    /** The profile [page] belongs to. */
    private val pageOwner = MutableStateFlow<Owner?>(null)

    /** Opens once the first catalog load has ended: the rails' TMDB lookups must not queue ahead of it. */
    private val catalogSettled = MutableStateFlow(false)

    /** Limits the rails' TMDB lookups, which grow with the size of the library. */
    private val railGate = Semaphore(3)

    /** Today, moved on when Home comes back on screen on a later day. */
    private val today = MutableStateFlow(Shelves.Date.today().epochDay)

    /**
     * The active profile's local history — every per-episode row is retained until
     * [buildContinueWatching] groups it by title. Keeping the rows matters after an auto-advance:
     * an asynchronous final save for episode 1 can have a timestamp a few milliseconds newer than the
     * episode-2 start, but episode 2 is still the authoritative continuation point.
     */
    private val history: SharedFlow<Owned<List<WatchHistoryItem>>> = activeOwner
        .flatMapLatest { owner -> libraryRepository.observeHistory().map { Owned(owner, it) } }
        .shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)

    /** (episode "up next" threshold, movie "similar bar" threshold) as 0..1 fractions — the SAME
     *  settings that drive the in-player next-episode / similar-titles cards, so the rail advances
     *  exactly when those cards say a title is done. */
    private val endThresholds: Flow<Pair<Float, Float>> =
        settingsRepository.settings
            .map { (it.upNextPercent / 100f) to (it.movieBarPercent / 100f) }
            .distinctUntilChanged()

    /** Coarse "what's been watched" signal: a key per (show, season, episode, finished?) row. It changes
     *  only when an episode is added/removed or its FINISHED state flips — NOT on every position tick — so
     *  the new-episodes resolve (which fans out to the catalog) doesn't re-run every ~10s during playback. */
    private val watchedSignal: Flow<Set<String>> =
        history
            .map { rows ->
                rows.value.mapTo(HashSet()) {
                    "${it.media.id}:${it.progress.season}:${it.progress.episode}:${it.progress.isFinished}"
                }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /**
     * "New Episodes" rail: a favourite show you're CAUGHT UP on just got a fresh episode. Starts as last
     * session's list, then is resolved from the profile's favourites + TMDB's last_episode_to_air. Re-run
     * when favourites change, an episode is finished/added (via [watchedSignal]) or the day changes.
     */
    private val newEpisodes = MutableStateFlow<Owned<List<WatchHistoryItem>>?>(null)

    /** Finished episode -> the one after it. Kept across launches; null until read from disk. */
    private val nextEpisodes = MutableStateFlow<Map<String, NextEpisode>?>(null)

    /** Needs only the local library and [nextEpisodes], so it never waits for TMDB. */
    private val continueWatching: StateFlow<Owned<List<WatchHistoryItem>>?> =
        combine(history, endThresholds, newEpisodes, nextEpisodes.filterNotNull()) { rows, th, fresh, next ->
            // A caught-up favourite with a fresh episode lives on the "New Episodes" rail, NOT here —
            // exclude those shows so the same title isn't shown twice. (type, id) pairs, not bare ids —
            // movie and TV ids overlap numerically.
            val onOtherRail = fresh?.takeIf { it.owner == rows.owner }?.value.orEmpty()
                .mapTo(HashSet()) { it.media.mediaType to it.media.id }
            Owned(
                rows.owner,
                buildContinueWatching(rows.value, th.first, th.second, next)
                    .filterNot { (it.media.mediaType to it.media.id) in onOtherRail },
            )
        }
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Bumped by retry so it rotates in different shelves and pages. */
    private var refreshSalt = 0

    /** The in-flight load. Each load() cancels the previous one, and everything a load starts is its
     *  child, so a slow adult load can never finish on top of a kids profile. */
    private var loadJob: Job? = null
    private var heroProbeJob: Job? = null
    private var saveJob: Job? = null

    init {
        combine(page.state, pageOwner, continueWatching, newEpisodes) { catalog, owner, watching, fresh ->
            HomeUiState(
                isLoading = catalog.isLoading,
                isRefreshing = catalog.isRefreshing,
                errorMessage = catalog.errorMessage,
                featured = catalog.content.featured,
                rows = catalog.content.rows,
                continueWatching = watching?.takeIf { it.owner == owner }?.value.orEmpty(),
                newEpisodes = fresh?.takeIf { it.owner == owner }?.value.orEmpty(),
            )
        }
            .onEach { _uiState.value = it }
            .launchIn(viewModelScope)

        viewModelScope.launch { nextEpisodes.value = snapshots.readNextEpisodes() }
        keepNextEpisodesResolved()
        keepNewEpisodesResolved()

        // Re-load Home whenever the active profile's identity OR kids-ness changes (a switch to a
        // kids profile swaps in the family rows; switching back restores the defaults unchanged).
        activeOwner
            .onEach { owner ->
                loadJob?.cancel()
                heroProbeJob?.cancel()
                saveJob?.cancel()
                // Rows first, owner second: the old rows are gone before the new profile takes the page.
                page.reset()
                pageOwner.value = owner
                load()
            }
            .launchIn(viewModelScope)

        // Back on screen (app reopened, TV woken): yesterday's "Trending Today" needs replacing.
        _uiState.subscriptionCount
            .map { it > 0 }
            .distinctUntilChanged()
            .filter { it }
            .onEach { refreshIfNewDay() }
            .launchIn(viewModelScope)
    }

    // --- Library rails ----------------------------------------------------------------------------

    private fun keepNewEpisodesResolved() {
        val favorites = activeOwner.flatMapLatest { owner ->
            libraryRepository.observeFavorites().map { Owned(owner, it) }
        }
        viewModelScope.launch {
            combine(favorites, watchedSignal, today) { favs, _, _ -> favs }.collectLatest { favs ->
                catalogSettled.first { it }
                val shown = newEpisodes.value?.takeIf { it.owner == favs.owner }?.value.orEmpty()
                newEpisodes.value = Owned(favs.owner, resolveNewEpisodes(favs.value, shown))
                saveSoon()
            }
        }
    }

    private suspend fun resolveNewEpisodes(
        favorites: List<FavoriteItem>,
        shown: List<WatchHistoryItem>,
    ): List<WatchHistoryItem> = coroutineScope {
        val today = isoToday()
        val cutoff = isoDaysAgo(NEW_EPISODE_WINDOW_DAYS)
        favorites
            .filter { it.media.mediaType == MediaType.TV }
            .map { fav ->
                async {
                    try {
                        val details = railGate.withPermit {
                            withTimeoutOrNull(RAIL_TIMEOUT_MS) { catalogRepository.getDetails(fav.media.id, MediaType.TV) }
                        }?.getOrNull()
                        // No answer (offline, timeout): keep what the rail already said about this show.
                        if (details == null) shown.firstOrNull { it.media.id == fav.media.id }
                        else newEpisodeFor(fav.media, details, today, cutoff)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            .awaitAll()
            .filterNotNull()
    }

    /**
     * Is [show]'s latest aired episode a "new drop" the user is ready for? Yes only when it aired within
     * the window, the user hasn't started it, AND they're CAUGHT UP (finished the episode right before it,
     * or it's the series premiere). No point flagging S3E8 to someone still on S1E1 — that's a backlog,
     * which Continue Watching already handles.
     */
    private suspend fun newEpisodeFor(
        show: MediaItem,
        details: MediaDetails,
        today: String,
        cutoff: String,
    ): WatchHistoryItem? {
        val last = details.lastEpisodeToAir ?: return null
        val air = last.airDate ?: return null
        if (air > today || air < cutoff) return null                         // not aired yet, or too old to be "new"
        val ls = last.seasonNumber
        val le = last.episodeNumber
        // Already started/watched it → it's a Continue-Watching item, not a fresh surprise.
        if (libraryRepository.getProgress(show.id, MediaType.TV, ls, le) != null) return null
        val pred = predecessorEpisode(details, ls, le)
        val caughtUp = pred == null ||
            libraryRepository.getProgress(show.id, MediaType.TV, pred.first, pred.second)?.isFinished == true
        return if (caughtUp) newEpisodeItem(show, ls, le) else null
    }

    /** The episode immediately before [season]/[episode]: same-season -1, else the last episode of the
     *  previous real season (episode counts from [MediaDetails.seasons]). Null at the series premiere. */
    private fun predecessorEpisode(details: MediaDetails, season: Int, episode: Int): Pair<Int, Int>? {
        if (episode > 1) return season to (episode - 1)
        val prevSeason = details.seasons.map { it.seasonNumber }.filter { it in 1 until season }.maxOrNull() ?: return null
        val count = details.seasons.firstOrNull { it.seasonNumber == prevSeason }?.episodeCount ?: return null
        return if (count > 0) prevSeason to count else null
    }

    private fun isoDaysAgo(days: Int): String {
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_YEAR, -days)
        return java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(cal.time)
    }

    /** Look up what follows each finished episode on the rail, once, and remember it. Playback saves a
     *  position every 10s; those never get here because the set of finished episodes hasn't changed. */
    private fun keepNextEpisodesResolved() {
        viewModelScope.launch {
            combine(history, endThresholds) { rows, th -> finishedEpisodes(rows.value, th.first) }
                .distinctUntilChanged()
                .flowOn(Dispatchers.Default)
                .collectLatest { finished ->
                    catalogSettled.first { it }
                    while (true) {
                        val allAnswered = resolveNextEpisodes(finished)
                        // Retry failures soon; otherwise look again later for newly aired episodes.
                        delay(if (allAnswered) NEXT_RECHECK_MS else NEXT_RETRY_MS)
                    }
                }
        }
    }

    /** False when a lookup failed. Answers land together, so the rail changes once and not per show. */
    private suspend fun resolveNextEpisodes(finished: Set<EpisodeRef>): Boolean {
        val known = nextEpisodes.filterNotNull().first()
        val now = System.currentTimeMillis()
        val due = finished.filter { known[it.key]?.isStale(now) ?: true }
        if (due.isEmpty()) return true
        val answers = ConcurrentHashMap<String, NextEpisode>()
        try {
            coroutineScope {
                due.forEach { ref ->
                    launch {
                        railGate.withPermit {
                            withTimeoutOrNull(RAIL_TIMEOUT_MS) {
                                try {
                                    val next = nextAiredEpisode(ref.showId, ref.season, ref.episode)
                                    answers[ref.key] = NextEpisode(next?.first, next?.second, now)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // No answer: the rail keeps showing the stored row.
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            // Also when interrupted (an episode just finished): what was learned still counts.
            if (answers.isNotEmpty()) nextEpisodes.value = nextEpisodes.value.orEmpty() + answers
        }
        val newest = nextEpisodes.value.orEmpty().entries
            .sortedByDescending { it.value.resolvedAt }
            .take(NEXT_MAX_SAVED)
            .associate { it.key to it.value }
        snapshots.writeNextEpisodes(newest)
        return answers.size == due.size
    }

    /**
     * Next AIRED episode after [curSeason]/[curEpisode]: same-season next, else episode 1 of the next
     * real season — but only if it has aired. Mirrors the in-player navigation so the rail and the
     * player agree on what "next" is (and on when a series has ended).
     */
    private suspend fun nextAiredEpisode(showId: Int, curSeason: Int, curEpisode: Int): Pair<Int, Int>? {
        val today = isoToday()
        // Catalog ERRORS must THROW, never collapse to null: null means "no next episode exists" and
        // drops the show from the rail, so an offline device / TMDB hiccup was silently emptying
        // Continue Watching.
        val curEps = catalogRepository.getEpisodes(showId, curSeason).successOrThrow()
        curEps.firstOrNull { it.episodeNumber == curEpisode + 1 }?.let { next ->
            return if (next.hasAired(today)) curSeason to next.episodeNumber else null
        }
        val details = catalogRepository.getDetails(showId, MediaType.TV).successOrThrow()
        val nextSeason = details.seasons.map { it.seasonNumber }.filter { it > curSeason && it >= 1 }.minOrNull()
            ?: return null
        val nextEps = catalogRepository.getEpisodes(showId, nextSeason).successOrThrow()
        val ep1 = nextEps.firstOrNull { it.episodeNumber == 1 } ?: return null
        return if (ep1.hasAired(today)) nextSeason to ep1.episodeNumber else null
    }

    private fun <T> DataResult<T>.successOrThrow(): T = when (this) {
        is DataResult.Success -> data
        is DataResult.Error -> throw IllegalStateException(message)
    }

    // --- Catalog rows -----------------------------------------------------------------------------

    /** Retry entry point. */
    fun refresh() = load(isRefresh = true)

    /** D-pad focus entered or left the page (TV). New rows wait for it to leave. */
    fun onContentFocusChanged(focused: Boolean) = page.onFocusChanged(focused)

    /** Reload when the rows on screen are from an earlier day, or never loaded this session. */
    private fun refreshIfNewDay() {
        val day = Shelves.Date.today().epochDay
        today.value = day
        if (pageOwner.value == null || loadJob?.isActive == true || page.loadedDay == day) return
        load()
    }

    private fun load(isRefresh: Boolean = false) {
        val owner = pageOwner.value ?: return // the profile collector loads as soon as it is known
        loadJob?.cancel()
        heroProbeJob?.cancel()
        if (isRefresh) refreshSalt++
        loadJob = viewModelScope.launch {
            page.begin(isRefresh)
            if (page.latest.rows.isEmpty()) restoreSnapshot(owner)

            val day = Shelves.Date.today()
            val loaded = ShelfLoader.load(
                parts = if (owner.isKids) kidsParts() else defaultParts(day),
                // The four kids lists overlap by design and stay complete.
                dedupe = !owner.isKids,
                onProgress = { if (isCurrent(owner)) page.progress(pageOf(it.toRows())) },
            )
            if (!isCurrent(owner)) return@launch
            page.finish(pageOf(loaded.toRows()), loaded.firstError, day.epochDay)
            catalogSettled.value = true
            if (page.loadedDay == day.epochDay) {
                saveSoon()
                probeHeroCandidates()
            }
        }
    }

    /** The repository answers for the profile active at that moment, so rows fetched for [owner] only
     *  count while that profile is still the active one. */
    private fun isCurrent(owner: Owner): Boolean =
        profileRepository.activeProfile.value?.let { it.id == owner.profileId && it.isKids == owner.isKids } == true

    private fun ShelfLoader.Result.toRows(): List<MediaRowUi> =
        rows.map { (shelf, items) -> MediaRowUi(shelf.title, items) }

    /** Last session's Home, shown at once while the network load runs behind it. */
    private suspend fun restoreSnapshot(owner: Owner) {
        val saved = snapshots.read(owner.profileId, owner.isKids) ?: return
        val hideIndian = settingsRepository.settings.first().hideIndianContent
        val stillNew = saved.newEpisodes.filter {
            libraryRepository.getProgress(it.media.id, MediaType.TV, it.progress.season, it.progress.episode) == null
        }
        if (newEpisodes.value?.owner != owner) newEpisodes.value = Owned(owner, stillNew)
        // Appear together with Continue Watching, which would otherwise push the rows down a moment later.
        withTimeoutOrNull(RAIL_WAIT_MS) { continueWatching.first { it?.owner == owner } }
        if (!isCurrent(owner)) return
        page.restore(saved.content.keeping { items -> items.browsable(hideIndian) })
    }

    private fun List<MediaItem>.browsable(hideIndian: Boolean): List<MediaItem> =
        sourceStatusStore.filterBrowsable(this).let { if (hideIndian) it.filterNot(RegionFilter::isIndian) else it }

    /** Distinct, rotating shelves (core/catalog/Shelves): what's new on top, a different mix of
     *  networks / eras / languages each day, de-duplicated so a title shows up once. */
    private fun defaultParts(day: Shelves.Date): List<suspend () -> ShelfLoader.Loaded?> {
        val gate = ShelfLoader.newGate()
        val salt = refreshSalt
        return buildList<suspend () -> ShelfLoader.Loaded?> {
            Shelves.home(day, salt).forEachIndexed { i, shelf ->
                add { ShelfLoader.fetch(catalogRepository, shelf, day, salt, gate) }
                // Second row, so the hero and Trending never wait for it.
                if (i == 0) add { personalizedRow(gate) }
            }
        }
    }

    /** Kid-focused Home: family/animation movie + kids/family TV rows from the genre discover endpoint
     *  (which the repository caps by rating). The hero comes from these rows too. */
    private fun kidsParts(): List<suspend () -> ShelfLoader.Loaded?> {
        val gate = ShelfLoader.newGate()
        return listOf(
            Triple("Family Movies", MediaType.MOVIE, GENRE_FAMILY),
            Triple("Animation", MediaType.MOVIE, GENRE_ANIMATION),
            Triple("Kids TV", MediaType.TV, GENRE_TV_KIDS),
            Triple("Family Shows", MediaType.TV, GENRE_FAMILY),
        ).map { (title, type, genre) ->
            suspend { genreRow(gate, title, type, genre) }
        }
    }

    private suspend fun genreRow(gate: Semaphore, title: String, type: MediaType, genre: Int): ShelfLoader.Loaded {
        val result = ShelfLoader.limited(gate) { catalogRepository.getByGenre(type, genre) }
        return ShelfLoader.Loaded(
            shelf = Shelf("row-${type.name}-$genre", title, Shelf.Source.DISCOVER, type),
            items = result.getOrNull().orEmpty(),
            error = (result as? DataResult.Error)?.message,
        )
    }

    /**
     * "Because You Watched" — a personalized rail from the ACTIVE profile's own history + favourites.
     * Take the dominant media type, the most-watched genre WITHIN that type (so movie/TV genre ids never
     * cross), fetch that genre and drop anything already seen. Null = not enough to go on yet.
     */
    private suspend fun personalizedRow(gate: Semaphore): ShelfLoader.Loaded? = withContext(Dispatchers.Default) {
        val watched = try {
            libraryRepository.observeHistory().first().map { it.media } +
                libraryRepository.observeFavorites().first().map { it.media }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext null
        }
        val type = watched.groupingBy { it.mediaType }.eachCount().maxByOrNull { it.value }?.key
            ?: return@withContext null
        val topGenre = watched.asSequence()
            .filter { it.mediaType == type }
            .flatMap { it.genreIds.asSequence() }
            .groupingBy { it }.eachCount()
            .maxByOrNull { it.value }?.key ?: return@withContext null
        val row = genreRow(gate, GENRE_NAMES[topGenre]?.let { "More $it" } ?: "Because You Watched", type, topGenre)
        // Only ids of the SAME type count as "seen" — the genre results are single-type, and movie and
        // TV ids overlap numerically.
        val seen = watched.asSequence().filter { it.mediaType == type }.mapTo(HashSet()) { it.id }
        // An optional extra: its failure is not the page's failure.
        ShelfLoader.Loaded(row.shelf, row.items.filterNot { it.id in seen })
    }

    /** Verify the HERO candidates actually have something to play — an unreleased film can trend at #1
     *  with zero sources ("The Odyssey") and headline the hero. Probes only the featured item + the
     *  first few of the first row, only when their status is unknown/stale, 2 at a time. Results land
     *  in [sourceStatusStore] (resolve() records them itself), so every FUTURE list filters them at the
     *  repository with zero latency; any title confirmed empty NOW is stripped from the live state so
     *  the hero corrects within seconds instead of on the next visit. */
    private fun probeHeroCandidates() {
        heroProbeJob = viewModelScope.launch {
            val content = page.latest
            val candidates = (listOfNotNull(content.featured) + content.rows.firstOrNull()?.items?.take(4).orEmpty())
                .distinctBy(Shelves::key)
                .filter { sourceStatusStore.shouldProbe(it.id, it.mediaType) }
            if (candidates.isEmpty()) return@launch
            val gate = Semaphore(2)
            coroutineScope {
                candidates.forEach { item -> launch { gate.withPermit { probe(item) } } }
            }
            // Strip anything now KNOWN empty from the live rows + hero (visible correction).
            page.filterItems(sourceStatusStore::filterBrowsable)
            saveSoon()
        }
    }

    private suspend fun probe(item: MediaItem) {
        try {
            val details = catalogRepository.getDetails(item.id, item.mediaType).getOrNull() ?: return
            val first = if (item.mediaType == MediaType.TV) 1 else null
            // resolve() piggybacks the availability verdict into the store on success.
            sourceRepository.resolve(details, first, first)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Unknown stays unknown; the title is simply left on the page.
        }
    }

    /** Remember this Home for the next launch. Waits a little so a burst of changes is one write. */
    private fun saveSoon() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(SAVE_DELAY_MS)
            val owner = pageOwner.value ?: return@launch
            val content = page.latest
            if (content.rows.isEmpty()) return@launch
            val fresh = newEpisodes.value?.takeIf { it.owner == owner }?.value.orEmpty()
            snapshots.write(owner.profileId, owner.isKids, HomeSnapshot(content, fresh))
        }
    }

    private companion object {
        // TMDB genre ids used to build the kids Home.
        const val GENRE_FAMILY = 10751
        const val GENRE_ANIMATION = 16
        const val GENRE_TV_KIDS = 10762

        /** How recently a favourite's latest episode must have aired to count as a "new" drop. */
        const val NEW_EPISODE_WINDOW_DAYS = 21

        const val RAIL_TIMEOUT_MS = 10_000L
        const val RAIL_WAIT_MS = 500L
        const val SAVE_DELAY_MS = 1_500L
        const val NEXT_RETRY_MS = 2L * 60 * 1000
        const val NEXT_RECHECK_MS = 60L * 60 * 1000
        const val NEXT_MAX_SAVED = 400

        /** TMDB genre id -> display name, for the "More <genre>" personalized rail title. Covers both
         *  movie and TV genre id spaces (they overlap but differ for a few). */
        val GENRE_NAMES: Map<Int, String> = mapOf(
            28 to "Action", 12 to "Adventure", 16 to "Animation", 35 to "Comedy", 80 to "Crime",
            99 to "Documentaries", 18 to "Drama", 10751 to "Family", 14 to "Fantasy", 36 to "History",
            27 to "Horror", 10402 to "Music", 9648 to "Mystery", 10749 to "Romance", 878 to "Sci-Fi",
            53 to "Thrillers", 10752 to "War", 37 to "Westerns",
            10759 to "Action & Adventure", 10762 to "Kids", 10763 to "News", 10764 to "Reality",
            10765 to "Sci-Fi & Fantasy", 10766 to "Soaps", 10767 to "Talk", 10768 to "War & Politics",
        )
    }
}

/**
 * Pick the row that best represents where viewing actually continued.
 *
 * Normally this is simply the newest timestamp. Older app versions, however, saved the outgoing
 * episode asynchronously while starting the next one. A near-complete episode-1 write could land
 * just after the episode-2 write and incorrectly win. When that exact pattern appears within a short
 * transition window, prefer the recorded successor; old, intentional rewatches remain unaffected.
 */
internal fun selectContinueWatchingRow(rows: List<WatchHistoryItem>): WatchHistoryItem? {
    val rowOrder = compareBy<WatchHistoryItem> { it.progress.updatedAt }
        .thenBy { it.progress.season ?: -1 }
        .thenBy { it.progress.episode ?: -1 }
    val latest = rows.maxWithOrNull(rowOrder) ?: return null
    if (latest.media.mediaType != MediaType.TV || !latest.progress.isFinished) return latest

    val currentSeason = latest.progress.season ?: return latest
    val currentEpisode = latest.progress.episode ?: return latest
    return rows.asSequence()
        .filter { candidate ->
            val season = candidate.progress.season ?: return@filter false
            val episode = candidate.progress.episode ?: return@filter false
            val isSuccessor = season > currentSeason || (season == currentSeason && episode > currentEpisode)
            val age = latest.progress.updatedAt - candidate.progress.updatedAt
            isSuccessor && age in 0..LEGACY_EPISODE_TRANSITION_WINDOW_MS
        }
        .maxWithOrNull(rowOrder)
        ?: latest
}

/** Long enough for the old async save race, short enough not to reinterpret a later rewatch. */
private const val LEGACY_EPISODE_TRANSITION_WINDOW_MS = 5 * 60 * 1_000L
