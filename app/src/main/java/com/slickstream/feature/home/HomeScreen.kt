package com.slickstream.feature.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.WatchHistoryItem
import com.slickstream.ui.components.ErrorRetry
import com.slickstream.ui.components.HeroBanner
import com.slickstream.ui.components.LoadingState
import com.slickstream.ui.components.MediaRow
import com.slickstream.ui.theme.Brand

/**
 * Phone Home / Discover screen. A single scrolling column: a cinematic [HeroBanner] for the
 * featured trending title, an optional "Continue Watching" carousel backed by the local library,
 * then the catalog rows (Trending, Popular Movies, Popular TV, Top Rated, New & Upcoming).
 *
 * @param onMediaClick open the details screen for a card.
 * @param onPlayClick play a title from the start (hero "Play" on something never watched).
 * @param onResumeClick play the exact episode or film position a history row points at.
 */
@Composable
fun HomeScreen(
    onMediaClick: (MediaItem) -> Unit,
    onPlayClick: (MediaItem) -> Unit,
    onResumeClick: (WatchHistoryItem) -> Unit,
    modifier: Modifier = Modifier,
    onOpenDownloads: () -> Unit = {},
    viewModel: HomeViewModel = hiltViewModel(),
    heroPlayViewModel: HeroPlayViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val hasDownloads by viewModel.hasDownloads.collectAsStateWithLifecycle()

    when {
        state.isLoading && state.isEmpty -> {
            LoadingState(modifier = modifier.fillMaxSize())
        }

        state.errorMessage != null && state.isEmpty -> {
            ErrorRetry(
                message = if (hasDownloads)
                    "You're offline. Browsing needs a connection — but your downloads are ready to watch."
                else state.errorMessage!!,
                onRetry = viewModel::refresh,
                modifier = modifier.fillMaxSize(),
                secondaryLabel = if (hasDownloads) "View downloads" else null,
                onSecondary = if (hasDownloads) onOpenDownloads else null,
            )
        }

        !state.isLoading && state.errorMessage == null && state.isEmpty -> {
            EmptyState(
                message = "Nothing to show right now.",
                onRetry = viewModel::refresh,
                modifier = modifier.fillMaxSize(),
            )
        }

        else -> {
            HomeContent(
                state = state,
                onMediaClick = onMediaClick,
                onHeroPlay = { heroPlayViewModel.play(it, onPlayClick, onResumeClick, onMediaClick) },
                onResumeClick = onResumeClick,
                modifier = modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun HomeContent(
    state: HomeUiState,
    onMediaClick: (MediaItem) -> Unit,
    onHeroPlay: (MediaItem) -> Unit,
    onResumeClick: (WatchHistoryItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Fast lookup of resume progress for the "Continue Watching" row. Derived once per
    // continueWatching change (mirrors TvHomeScreen) so scrolling doesn't rebuild these maps.
    // continueWatching is already RESOLVED in HomeViewModel (a finished episode points at the next aired
    // one at 0%; a finished/last episode is gone), so read progress directly.
    // Keyed by (type, id), NOT bare id: TMDB movie and TV ids overlap numerically, and the rail can
    // hold a movie and a show with the same id — an id-only map cross-wires their resume/progress.
    val progressByMediaId: Map<Pair<MediaType, Int>, Float> = remember(state.continueWatching) {
        state.continueWatching.associate { (it.media.mediaType to it.media.id) to it.progress.percent }
    }
    val historyByMediaId: Map<Pair<MediaType, Int>, WatchHistoryItem> = remember(state.continueWatching) {
        state.continueWatching.associateBy { it.media.mediaType to it.media.id }
    }
    val continueItems: List<MediaItem> = remember(state.continueWatching) {
        // Show the specific episode on the tile (e.g. "Game of Thrones · S1E3"), not just the show
        // name. id is unchanged so the progress + resume lookups still match.
        state.continueWatching.map { h ->
            val s = h.progress.season
            val e = h.progress.episode
            if (s != null && e != null) h.media.copy(title = "${h.media.title} · S${s}E$e") else h.media
        }
    }

    // Stable lambdas so MediaRow stays skippable across recompositions (e.g. while scrolling).
    val onContinueClick: (MediaItem) -> Unit = remember(historyByMediaId, onResumeClick) {
        { item -> historyByMediaId[item.mediaType to item.id]?.let(onResumeClick) }
    }
    val continueProgressFor: (MediaItem) -> Float? = remember(progressByMediaId) {
        { item -> progressByMediaId[item.mediaType to item.id] }
    }

    // "New Episodes": favourites you're caught up on that just got a fresh episode. progress already
    // points at the new episode, so tapping resumes straight into it (same onResumeClick plumbing).
    val newEpisodeItems: List<MediaItem> = remember(state.newEpisodes) {
        state.newEpisodes.map { h ->
            val s = h.progress.season
            val e = h.progress.episode
            if (s != null && e != null) h.media.copy(title = "${h.media.title} · New S${s}E$e") else h.media
        }
    }
    val newEpisodeById: Map<Pair<MediaType, Int>, WatchHistoryItem> = remember(state.newEpisodes) {
        state.newEpisodes.associateBy { it.media.mediaType to it.media.id }
    }
    val onNewEpisodeClick: (MediaItem) -> Unit = remember(newEpisodeById, onResumeClick) {
        { item -> newEpisodeById[item.mediaType to item.id]?.let(onResumeClick) }
    }

    // The rails already know the next episode of a show; anything else is looked up in the library.
    val onPlayHero: (MediaItem) -> Unit = remember(historyByMediaId, newEpisodeById, onResumeClick, onHeroPlay) {
        { item ->
            val key = item.mediaType to item.id
            val upNext = if (item.mediaType == MediaType.TV) historyByMediaId[key] ?: newEpisodeById[key] else null
            if (upNext != null) onResumeClick(upNext) else onHeroPlay(item)
        }
    }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(20.dp),
        contentPadding = PaddingValues(bottom = 32.dp),
    ) {
        state.featured?.let { featured ->
            item(key = "hero") {
                HeroBanner(
                    item = featured,
                    onPlay = onPlayHero,
                    onDetails = onMediaClick,
                )
            }
        }

        if (newEpisodeItems.isNotEmpty()) {
            item(key = "new-episodes") {
                MediaRow(
                    title = "New Episodes",
                    items = newEpisodeItems,
                    onItemClick = onNewEpisodeClick,
                    wide = true,
                )
            }
        }

        if (continueItems.isNotEmpty()) {
            item(key = "continue-watching") {
                MediaRow(
                    title = "Continue Watching",
                    items = continueItems,
                    onItemClick = onContinueClick,
                    wide = true,
                    progressFor = continueProgressFor,
                )
            }
        }

        items(items = state.rows, key = { it.title }) { row ->
            MediaRow(
                title = row.title,
                items = row.items,
                onItemClick = onMediaClick,
            )
        }

        item(key = "footer-spacer") {
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun EmptyState(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Column(
            modifier = Modifier.padding(horizontal = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.titleMedium,
                color = Brand.OnSurfaceDim,
                textAlign = TextAlign.Center,
            )
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Brand.Violet,
                    contentColor = Color.White,
                ),
            ) {
                Text("Refresh", style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}
