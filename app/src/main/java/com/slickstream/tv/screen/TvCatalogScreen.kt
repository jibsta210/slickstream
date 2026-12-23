package com.slickstream.tv.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.slickstream.core.model.Genre
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.feature.catalog.CatalogViewModel
import com.slickstream.feature.home.HomeUiState
import com.slickstream.feature.home.MediaRowUi
import com.slickstream.tv.components.ConsumeOnResume
import com.slickstream.tv.components.TvFocusTicket
import com.slickstream.tv.components.TvMediaRow
import com.slickstream.tv.components.bringItemIntoComposition
import com.slickstream.tv.components.rememberTvFocusTicket
import com.slickstream.tv.components.tvFocusAnchor
import com.slickstream.ui.theme.Brand

/** The category chips' identity in the focus re-entry ticket. */
private const val ROW_CHIPS = "@chips"

/**
 * Android TV Movies / TV catalog. Mirrors [TvHomeScreen] (featured carousel + category rows),
 * scoped to a single [MediaType], minus Continue-Watching. Reuses the phone [CatalogViewModel].
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun TvCatalogScreen(
    mediaType: MediaType,
    onMediaClick: (MediaItem) -> Unit,
    onPlayClick: (MediaItem) -> Unit,
    onCategoryClick: (Int, String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: CatalogViewModel = hiltViewModel(),
) {
    LaunchedEffect(mediaType) { viewModel.load(mediaType) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val genres by viewModel.genres.collectAsStateWithLifecycle()
    val categories = remember(genres, mediaType) { tvCategoryChips(mediaType, genres) }

    // Above the loading/empty branch on purpose — the re-entry ticket has to be read on the very
    // first composition of this destination, before ConsumeOnResume spends it.
    val focusTicket = rememberTvFocusTicket()
    focusTicket.ConsumeOnResume()

    when {
        state.isLoading && state.isEmpty -> TvLoading(modifier)
        state.errorMessage != null && state.isEmpty ->
            TvErrorRetry(message = state.errorMessage!!, onRetry = viewModel::retry, modifier = modifier)
        state.isEmpty -> TvCenteredMessage("Nothing to show right now.", modifier)
        else -> CatalogContent(
            state, categories, onMediaClick, onPlayClick, onCategoryClick, focusTicket,
            modifier.onFocusChanged { viewModel.onContentFocusChanged(it.hasFocus) },
        )
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun CatalogContent(
    state: HomeUiState,
    categories: List<Genre>,
    onMediaClick: (MediaItem) -> Unit,
    onPlayClick: (MediaItem) -> Unit,
    onCategoryClick: (Int, String) -> Unit,
    focusTicket: TvFocusTicket,
    modifier: Modifier = Modifier,
) {
    val carouselItems: List<MediaItem> = remember(state.rows, state.featured) {
        heroItems(state.rows, state.featured)
    }

    // The hero does NOT auto-grab focus on a fresh entry: the old LaunchedEffect re-fired whenever the
    // rows reloaded, yanking focus back to the hero while the user was browsing further down.
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(26.dp),
        // Outer top trimmed — the screen-wide overscan inset in TvApp supplies the safe margin.
        contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
    ) {
        if (carouselItems.isNotEmpty()) {
            item(key = "featured-carousel") {
                FeaturedCarousel(
                    items = carouselItems,
                    onPlay = onPlayClick,
                    onDetails = onMediaClick,
                    focusTicket = focusTicket,
                )
            }
        }
        if (categories.isNotEmpty()) {
            item(key = "categories") {
                TvCategoryChipRow(
                    categories = categories,
                    onCategoryClick = onCategoryClick,
                    focusTicket = focusTicket,
                )
            }
        }
        itemsIndexed(state.rows, key = { _, row -> row.title }) { _, row: MediaRowUi ->
            // Record which tile the row is opened through, so BACK out of Details lands right back
            // on it (see TvFocusTicket). Remembered so the row stays skippable.
            val onOpen: (MediaItem) -> Unit = remember(row.title, onMediaClick, focusTicket) {
                { item -> focusTicket.record(row.title, item); onMediaClick(item) }
            }
            TvMediaRow(
                title = row.title,
                items = row.items,
                onItemClick = onOpen,
                focusTicket = focusTicket,
            )
        }
    }
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun TvCategoryChipRow(
    categories: List<Genre>,
    onCategoryClick: (Int, String) -> Unit,
    focusTicket: TvFocusTicket,
) {
    // Back from a category: focus the chip it was opened from.
    val listState = rememberLazyListState()
    val pendingChip = focusTicket.pendingItemFor(ROW_CHIPS)
    LaunchedEffect(Unit) {
        val index = categories.indexOfFirst { it.id.toString() == pendingChip }
        if (index < 0 || !focusTicket.claim()) return@LaunchedEffect
        listState.bringItemIntoComposition(index)
        focusTicket.anchor.requestUntilFocused()
    }
    LazyRow(
        state = listState,
        contentPadding = PaddingValues(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(items = categories, key = { it.id }) { genre ->
            val shape = RoundedCornerShape(50)
            Surface(
                onClick = {
                    focusTicket.record(ROW_CHIPS, genre.id.toString())
                    onCategoryClick(genre.id, genre.name)
                },
                modifier = Modifier.tvFocusAnchor(
                    focusTicket.anchor.takeIf { genre.id.toString() == pendingChip },
                ),
                shape = ClickableSurfaceDefaults.shape(shape = shape),
                colors = ClickableSurfaceDefaults.colors(
                    containerColor = Brand.SurfaceVariant,
                    focusedContainerColor = Brand.Violet,
                    contentColor = Brand.OnSurface,
                    focusedContentColor = Color.White,
                ),
                border = ClickableSurfaceDefaults.border(
                    focusedBorder = Border(
                        border = androidx.compose.foundation.BorderStroke(3.dp, Color.White),
                        shape = shape,
                    ),
                ),
                scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.06f),
            ) {
                // Standard TV pill: fixed 48.dp height + 22.dp horizontal pad, titleSmall.
                Box(
                    modifier = Modifier.height(48.dp).padding(horizontal = 22.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(
                        text = genre.name,
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
            }
        }
    }
}

/** "Kids" first (TMDB Family for movies / Kids for TV), then the rest of the genre list. */
private fun tvCategoryChips(mediaType: MediaType, genres: List<Genre>): List<Genre> {
    if (genres.isEmpty()) return emptyList()
    val kidsId = if (mediaType == MediaType.MOVIE) 10751 else 10762
    return (listOf(Genre(kidsId, "Kids")) + genres.filter { it.id != kidsId }).distinctBy { it.id }
}
