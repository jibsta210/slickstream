package com.slickstream.tv.screen

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.slickstream.feature.sports.SportCategory
import com.slickstream.feature.sports.SportEvent
import com.slickstream.feature.sports.SportStream
import com.slickstream.feature.sports.SportsViewModel
import com.slickstream.tv.components.TvFocusAnchor
import com.slickstream.tv.components.TvPillButton
import com.slickstream.tv.components.bringItemIntoComposition
import com.slickstream.tv.components.rememberTvThumbnail
import com.slickstream.tv.components.tvFocusAnchor
import com.slickstream.ui.theme.Brand
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android TV Live Sports tab. A focusable category chip row over a column of event cards; choosing
 * an event opens a side-panel feed picker, then jumps into the shared HLS live player.
 */
@Composable
fun TvSportsScreen(
    onOpenPlayer: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SportsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val sheet by viewModel.sheet.collectAsStateWithLifecycle()

    LifecycleResumeEffect(viewModel) {
        viewModel.refreshIfStale()
        onPauseOrDispose { }
    }

    // RETURNING FROM THE PLAYER. This screen leaves composition while the player is on top, so it is
    // rebuilt from scratch on the way back and every `remember` is already gone — which is why focus
    // used to land back at the top of the screen (and, when the chip request lost its race, on the nav
    // rail) instead of on the game you had just been watching. The id is snapshotted ONCE per entry so
    // that moving around afterwards cannot re-trigger a restore mid-session.
    // Held as SCREEN-level state and cleared the instant the restore resolves, either way. It cannot
    // live inside TvEventList: `select()` empties the event list, which routes the list through its
    // loading branch and DESTROYS that composition scope — so a guard kept down there was rebuilt on
    // every category change and the stale restore fired again, throwing focus to the first chip (and,
    // through select-on-focus, silently changing the league you had just picked).
    var restoreTarget by remember { mutableStateOf(viewModel.lastFocusedEventId) }
    // Only the FAILURE path may hand the cursor to the chip row. Flipping this on success too would
    // have let the chips fire straight after the restore and steal the focus right back off the card.
    var chipMayBootstrap by remember { mutableStateOf(restoreTarget == null) }

    Box(modifier = modifier.fillMaxSize()) {
        Column(
            // TvApp applies no inset; the top and right edges need their own overscan margin.
            modifier = Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, top = 27.dp),
        ) {
            Text(
                text = "Live Sports",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = Brand.OnSurface,
                modifier = Modifier.padding(bottom = 18.dp),
            )

            when {
                !state.enabled -> TvCenteredMessage("Live sports isn't configured in this build.")
                state.loadingCategories && state.categories.isEmpty() -> TvLoading(Modifier.fillMaxSize())
                state.error != null && state.categories.isEmpty() ->
                    TvErrorRetry(message = state.error!!, onRetry = viewModel::retry, modifier = Modifier.fillMaxSize())
                else -> {
                    // While a restore is pending the chip row must NOT grab the cursor: both would
                    // request focus and the last one to land would win, which is a race, not a design.
                    TvSportsChips(
                        categories = state.categories,
                        selectedId = state.selectedId,
                        onSelect = viewModel::select,
                        bootstrapFocus = chipMayBootstrap,
                    )
                    Spacer(Modifier.height(18.dp))
                    TvEventList(
                        events = state.events,
                        loading = state.loadingEvents,
                        error = state.error,
                        onClick = viewModel::openStreams,
                        onFocused = viewModel::rememberFocusedEvent,
                        restoreEventId = restoreTarget,
                        onRestoreResolved = { landed ->
                            restoreTarget = null
                            if (!landed) chipMayBootstrap = true
                        },
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = sheet != null,
            enter = slideInHorizontally { it } + fadeIn(),
            exit = slideOutHorizontally { it } + fadeOut(),
            modifier = Modifier.align(Alignment.CenterEnd),
        ) {
            sheet?.let { s ->
                TvStreamPanel(
                    sheet = s,
                    onSelect = { stream -> viewModel.prepareToPlay(s, stream); onOpenPlayer() },
                    // The focused feed goes away with the panel, so send the cursor back to the game.
                    // Not done when a feed is played: the player takes over then.
                    onClose = {
                        viewModel.dismissStreams()
                        restoreTarget = viewModel.lastFocusedEventId
                    },
                )
            }
        }
    }
}

@Composable
private fun TvSportsChips(
    categories: List<SportCategory>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    bootstrapFocus: Boolean = true,
) {
    // Auto-load the focused tab, but DEBOUNCED: settle on a chip for 250ms before switching, so
    // scrubbing the D-pad across the row doesn't fire a cancelling network load + grid wipe per
    // chip (the #1 cause of the choppiness). A click still switches instantly.
    // Seeded with the ACTIVE tab, not null. The debounce below only fires when the focused chip differs
    // from the selected one, so seeding it means landing the cursor on the tab you are already on is a
    // no-op rather than a category change.
    var focusedId by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(selectedId) }
    LaunchedEffect(focusedId) {
        val id = focusedId ?: return@LaunchedEffect
        kotlinx.coroutines.delay(250)
        if (id == focusedId && id != selectedId) onSelect(id)
    }
    // Land the cursor on the FILTER (this chip row) when you enter Sports — not on a mid-column
    // event. Fires once, retried past layout so the request lands.
    val firstFocus = remember { FocusRequester() }
    var didFocus by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    // Keep retrying until a chip REPORTS focus, not merely until requestFocus() stops throwing.
    // requestFocus() returns Unit and throws only when no node is attached, so the old `.isSuccess`
    // test passed the moment the row existed — a request that attached but never moved the cursor ended
    // the loop as a success and left the screen with nothing focused, which is how focus ends up
    // stranded on the nav rail. This row is now also the fallback for a failed game restore, so a silent
    // no-op here would put the user right back in the bug they reported.
    var chipFocused by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(categories.isNotEmpty(), bootstrapFocus) {
        if (bootstrapFocus && categories.isNotEmpty() && !didFocus) {
            didFocus = true
            repeat(12) {
                runCatching { firstFocus.requestFocus() }
                kotlinx.coroutines.delay(40)
                if (chipFocused) return@LaunchedEffect
            }
        }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        itemsIndexed(categories, key = { _, c -> c.id }) { index, c ->
            val shape = RoundedCornerShape(50)
            val selected = c.id == selectedId
            Surface(
                onClick = { onSelect(c.id) },
                shape = ClickableSurfaceDefaults.shape(shape = shape),
                colors = ClickableSurfaceDefaults.colors(
                    // selected != focused: active tab = subtle fill + violet text; FOCUSED tab = solid
                    // violet pill + white ring, so you can always tell what you're on vs what's active.
                    containerColor = if (selected) Brand.SurfaceVariant else Brand.Surface,
                    focusedContainerColor = Brand.Violet,
                    contentColor = if (selected) Brand.Violet else Brand.OnSurface,
                    focusedContentColor = Color.White,
                ),
                border = ClickableSurfaceDefaults.border(
                    focusedBorder = Border(androidx.compose.foundation.BorderStroke(3.dp, Color.White), shape = shape),
                ),
                scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.06f),
                modifier = Modifier
                    // The SELECTED chip, not chip 0. At launch these are the same thing (the first
                    // category is auto-selected), but the restore-failure handoff can fire while you are
                    // on category #5 — and because focusing a chip auto-selects it after 250ms, landing
                    // on chip 0 would not just move the cursor, it would silently switch you back to the
                    // first league.
                    .then(
                        if (c.id == selectedId || (selectedId == null && index == 0)) {
                            Modifier.focusRequester(firstFocus)
                        } else {
                            Modifier
                        },
                    )
                    .onFocusChanged {
                        if (it.isFocused) {
                            focusedId = c.id
                            chipFocused = true
                        }
                    },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    // Standard TV pill: fixed 48.dp height + 22.dp horizontal pad. The fixed height
                    // keeps logoed and text-only chips the SAME size.
                    modifier = Modifier.height(48.dp).padding(horizontal = 22.dp),
                ) {
                    if (c.logoUrl != null) {
                        AsyncImage(
                            model = rememberTvThumbnail(c.logoUrl, 96, 96),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.size(26.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        text = c.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    )
                }
            }
        }
    }
}

@Composable
private fun TvEventList(
    events: List<SportEvent>,
    loading: Boolean,
    error: String?,
    onClick: (SportEvent) -> Unit,
    onFocused: (String) -> Unit = {},
    restoreEventId: String? = null,
    onRestoreResolved: (landed: Boolean) -> Unit = {},
) {
    when {
        loading && events.isEmpty() -> TvLoading(Modifier.fillMaxSize())
        events.isEmpty() -> {
            // Nothing to restore onto — release the chip row so the screen is not left unfocusable.
            LaunchedEffect(restoreEventId) { if (restoreEventId != null) onRestoreResolved(false) }
            // No button here: pressing OK on the sport's own tab retries, and focus never has to move.
            TvCenteredMessage(
                error?.let { "$it\nPress OK on the sport above to reload it." }
                    ?: "No events scheduled here right now.",
            )
        }
        else -> {
            val gridState = androidx.compose.foundation.lazy.grid.rememberLazyGridState()
            val restoreIndex = remember(events, restoreEventId) {
                restoreEventId?.let { id -> events.indexOfFirst { it.id == id }.takeIf { it >= 0 } }
            }
            val restoreFocus = remember { FocusRequester() }

            // Put the cursor back on the game you came from. The card must be SCROLLED IN first: a
            // LazyVerticalGrid does not compose off-screen items, so an un-scrolled requester belongs to
            // no node and the request is silently dropped. The retry loop then covers the frames before
            // layout settles — requestFocus() returning without throwing only means a node was attached.
            // Did the target card ACTUALLY take focus? requestFocus() returns Unit and throws only when
            // no node is attached, so `runCatching { … }.isSuccess` proves the card exists — not that the
            // cursor moved. Believing it meant a rejected request counted as success, the fallback never
            // ran, and the screen was left with nothing focused: precisely the nav-rail symptom this is
            // meant to cure. So the card itself reports the truth, via onFocusChanged.
            var landed by remember(restoreEventId) { mutableStateOf(false) }
            LaunchedEffect(restoreEventId, restoreIndex, loading) {
                if (restoreEventId == null) return@LaunchedEffect
                if (restoreIndex == null) {
                    // Loaded, but this game is gone — a finished fixture drops off the feed.
                    if (!loading) onRestoreResolved(false)
                    return@LaunchedEffect
                }
                // A LazyVerticalGrid does not compose off-screen items, so an un-scrolled requester
                // belongs to no node and the request is dropped on the floor. Scrolls only when needed,
                // or the grid would jump every time the feed panel closes.
                gridState.bringItemIntoComposition(restoreIndex)
                repeat(12) {
                    runCatching { restoreFocus.requestFocus() }
                    kotlinx.coroutines.delay(40)
                    if (landed) { onRestoreResolved(true); return@LaunchedEffect }
                }
                // Twelve frames and it never landed: hand the cursor to the chip row rather than leave
                // the screen with nothing focused, which is exactly what strands it on the nav rail.
                onRestoreResolved(false)
            }

            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                state = gridState,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 48.dp, end = 24.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                // events are deduped by id in the ViewModel, so this key is collision-free (a duplicate
                // provider id used to crash the grid with "Key was already used").
                gridItems(events, key = { it.id }) { event ->
                    TvEventCard(
                        event = event,
                        onClick = onClick,
                        onFocused = { id ->
                            if (id == restoreEventId) landed = true
                            onFocused(id)
                        },
                        modifier = if (event.id == restoreEventId) {
                            Modifier.focusRequester(restoreFocus)
                        } else {
                            Modifier
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TvEventCard(
    event: SportEvent,
    onClick: (SportEvent) -> Unit,
    onFocused: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        onClick = { onClick(event) },
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Brand.Surface,
            focusedContainerColor = Brand.Violet,
            contentColor = Brand.OnSurface,
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(androidx.compose.foundation.BorderStroke(3.dp, Color.White), shape = shape),
        ),
        scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.04f),
        modifier = modifier
            .fillMaxWidth()
            // Recorded as the cursor moves so Back returns to wherever you actually were, not only to
            // the game you opened.
            .onFocusChanged { if (it.isFocused) onFocused(event.id) },
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier.size(width = 96.dp, height = 54.dp).background(Brand.SurfaceVariant, RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) {
                if (event.posterUrl != null) {
                    AsyncImage(model = rememberTvThumbnail(event.posterUrl, 320, 180), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(event.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                if (event.isLive) {
                    LiveBadge()
                } else {
                    Text(
                        text = tvStartLabel(event),
                        style = MaterialTheme.typography.labelLarge,
                        color = Brand.OnSurfaceDim,
                    )
                }
            }
        }
    }
}

/** A small red "● LIVE" pill so live games stand out in any category. */
@Composable
private fun LiveBadge() {
    Row(
        modifier = Modifier
            .background(Brand.Error, RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("● LIVE", style = MaterialTheme.typography.labelMedium, color = Color.White, fontWeight = FontWeight.Bold)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun TvStreamPanel(
    sheet: SportsViewModel.StreamSheet,
    onSelect: (SportStream) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(enabled = true) { onClose() }
    // Close holds focus while the feeds load (and when there are none), then the first feed takes it.
    // Keyed only on that switch, so later state ticks can't yank focus away mid-navigation.
    val closeAnchor = remember { TvFocusAnchor() }
    val firstFeedAnchor = remember { TvFocusAnchor() }
    val hasFeeds = !sheet.loading && sheet.streams.isNotEmpty()
    LaunchedEffect(hasFeeds) {
        (if (hasFeeds) firstFeedAnchor else closeAnchor).requestUntilFocused()
    }
    Column(
        modifier = Modifier
            .fillMaxHeight()
            .width(440.dp)
            .background(Color(0xF2101019))
            // The event grid is right behind this panel: keep the D-pad inside until it closes.
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup()
            .padding(28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(sheet.event.title, style = MaterialTheme.typography.titleLarge, color = Brand.OnSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
        when {
            sheet.loading -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                androidx.compose.material3.CircularProgressIndicator(color = Brand.Violet, strokeWidth = 3.dp, modifier = Modifier.size(30.dp))
            }
            sheet.error != null && sheet.streams.isEmpty() ->
                Text(sheet.error, style = MaterialTheme.typography.bodyLarge, color = Brand.OnSurfaceDim)
            else -> LazyColumn(
                modifier = Modifier.weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                itemsIndexed(sheet.streams, key = { _, s -> s.id }) { index, stream ->
                    val shape = RoundedCornerShape(12.dp)
                    Surface(
                        onClick = { onSelect(stream) },
                        shape = ClickableSurfaceDefaults.shape(shape = shape),
                        colors = ClickableSurfaceDefaults.colors(
                            containerColor = Brand.Surface,
                            focusedContainerColor = Brand.Violet,
                            contentColor = Brand.OnSurface,
                            focusedContentColor = Color.White,
                        ),
                        border = ClickableSurfaceDefaults.border(
                            focusedBorder = Border(androidx.compose.foundation.BorderStroke(3.dp, Brand.Violet), shape = shape),
                        ),
                        scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.03f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .tvFocusAnchor(firstFeedAnchor.takeIf { index == 0 }),
                    ) {
                        Text(stream.label, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(14.dp))
                    }
                }
            }
        }
        TvPillButton(label = "Close", onClick = onClose, focusAnchor = closeAnchor)
    }
}

private val tvTimeFormat = SimpleDateFormat("EEE h:mm a", Locale.getDefault())

private fun tvStartLabel(event: SportEvent): String = when {
    event.isLive -> "● LIVE"
    event.startEpochMs > 0 -> tvTimeFormat.format(Date(event.startEpochMs))
    else -> "Scheduled"
}
