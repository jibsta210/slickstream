package com.slickstream.tv.screen

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import com.slickstream.core.model.Download
import com.slickstream.core.model.DownloadStatus
import com.slickstream.core.model.MediaType
import com.slickstream.feature.downloads.DownloadsViewModel
import com.slickstream.tv.components.ConsumeOnResume
import com.slickstream.tv.components.TvConfirmDialog
import com.slickstream.tv.components.TvFocusAnchor
import com.slickstream.tv.components.bringItemIntoComposition
import com.slickstream.tv.components.rememberTvFocusTicket
import com.slickstream.tv.components.tvFocusAnchor
import com.slickstream.ui.theme.Brand

/**
 * Android TV Downloads. Reuses [DownloadsViewModel]. A focusable list: a completed item plays offline
 * (file://, no network); a Delete surface removes it. In-progress items show a live bar.
 */
@Composable
fun TvDownloadsScreen(
    onPlay: (MediaType, Int, Int?, Int?) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: DownloadsViewModel = hiltViewModel(),
) {
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()

    val keys = remember(downloads) { downloads.map { it.key } }

    // Focus is given to a ROW, by key: the first one on arrival, the one just played on the way back, or
    // a neighbour when the focused row is deleted (its button is destroyed along with it).
    val focusTicket = rememberTvFocusTicket()
    focusTicket.ConsumeOnResume()
    val listState = rememberLazyListState()
    val rowAnchor = remember { TvFocusAnchor() }
    var focusKey by remember { mutableStateOf<String?>(null) }
    suspend fun focusRow(key: String) {
        val index = keys.indexOf(key).coerceAtLeast(0)
        focusKey = keys.getOrNull(index) ?: return
        rowAnchor.reset()
        listState.bringItemIntoComposition(index)
        rowAnchor.requestUntilFocused()
    }
    LaunchedEffect(keys.isEmpty()) {
        if (keys.isNotEmpty()) focusRow(focusTicket.pendingItem)
    }

    var pendingDelete by remember { mutableStateOf<Download?>(null) }
    var deleted by remember { mutableStateOf<DeletedRow?>(null) }
    LaunchedEffect(keys, deleted) {
        val gone = deleted ?: return@LaunchedEffect
        if (gone.key in keys) return@LaunchedEffect
        focusRow(gone.focusNext.orEmpty())
        deleted = null
    }
    pendingDelete?.let { d ->
        TvConfirmDialog(
            title = "Delete download?",
            message = listOf(d.title, d.subtitle).filter { it.isNotBlank() }.joinToString(" · ") +
                " will be removed from this device.",
            confirmLabel = "Delete",
            destructive = true,
            onConfirm = {
                deleted = DeletedRow(d.key, neighbourKey(keys, d.key))
                viewModel.delete(d)
                pendingDelete = null
            },
            onDismiss = { pendingDelete = null },
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Brand.Background)
            .padding(start = 56.dp, end = 56.dp, top = 36.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(
            text = "Downloads",
            style = MaterialTheme.typography.headlineMedium,
            color = Brand.OnSurface,
        )

        if (downloads.isEmpty()) {
            Text(
                text = "No downloads yet. Open a movie or show and choose Download to save it for offline.",
                style = MaterialTheme.typography.titleMedium,
                color = Brand.OnSurfaceDim,
            )
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(bottom = 27.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier.width(880.dp),
            ) {
                items(downloads, key = { it.key }) { d ->
                    TvDownloadRow(
                        download = d,
                        focusAnchor = rowAnchor.takeIf { d.key == focusKey },
                        onPlay = {
                            focusTicket.record("", d.key)
                            onPlay(d.mediaType, d.mediaId, d.season, d.episode)
                        },
                        onDelete = { pendingDelete = d },
                        onRetry = { viewModel.retry(d) },
                    )
                }
            }
        }
    }
}

/** A row being deleted, and the row that takes focus once it is gone. */
private data class DeletedRow(val key: String, val focusNext: String?)

/** The row after [key], or the one before it when [key] is last. Null when it is the only one. */
internal fun neighbourKey(keys: List<String>, key: String): String? {
    val index = keys.indexOf(key)
    if (index < 0) return keys.firstOrNull()
    return keys.getOrNull(index + 1) ?: keys.getOrNull(index - 1)
}

@Composable
private fun TvDownloadRow(
    download: Download,
    focusAnchor: TvFocusAnchor?,
    onPlay: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
) {
    val d = download
    val failed = d.status == DownloadStatus.FAILED
    val shape = RoundedCornerShape(16.dp)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Surface(
            onClick = { if (d.isComplete) onPlay() else if (failed) onRetry() },
            shape = ClickableSurfaceDefaults.shape(shape = shape),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Brand.Surface,
                focusedContainerColor = Brand.Violet,
                contentColor = Brand.OnSurface,
                focusedContentColor = Color.White,
            ),
            border = ClickableSurfaceDefaults.border(
                focusedBorder = Border(BorderStroke(3.dp, Brand.Violet), shape = shape),
            ),
            scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.02f),
            modifier = Modifier
                .tvFocusAnchor(focusAnchor)
                .weight(1f)
                .height(108.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AsyncImage(
                    model = d.posterUrl,
                    contentDescription = d.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.width(58.dp).height(84.dp).clip(RoundedCornerShape(8.dp)).background(Brand.SurfaceVariant),
                )
                Spacer(Modifier.width(16.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(d.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (d.subtitle.isNotBlank()) {
                        Text(d.subtitle, style = MaterialTheme.typography.bodyMedium, color = Brand.OnSurfaceDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Spacer(Modifier.height(8.dp))
                    when (d.status) {
                        DownloadStatus.COMPLETED -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.DownloadDone, null, tint = Color(0xFF22C55E), modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Downloaded${d.quality.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""}", style = MaterialTheme.typography.bodyMedium, color = Color(0xFF22C55E))
                        }
                        DownloadStatus.FAILED -> Text(d.note ?: "Failed — select to retry", style = MaterialTheme.typography.bodyMedium, color = Brand.Error)
                        DownloadStatus.QUEUED -> Text("Queued…", style = MaterialTheme.typography.bodyMedium, color = Brand.OnSurfaceDim)
                        else -> {
                            Box(
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Brand.SurfaceVariant),
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxWidth(d.progress.coerceIn(0f, 1f)).fillMaxSize().background(Brand.Cyan),
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text("Downloading · ${(d.progress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall, color = Brand.OnSurfaceDim)
                        }
                    }
                }
                if (d.isComplete) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = "Play offline", tint = Brand.Cyan, modifier = Modifier.size(30.dp))
                }
            }
        }

        Surface(
            onClick = onDelete,
            shape = ClickableSurfaceDefaults.shape(shape = shape),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Brand.Surface,
                focusedContainerColor = Brand.Error,
                contentColor = Brand.OnSurfaceDim,
                focusedContentColor = Color.White,
            ),
            border = ClickableSurfaceDefaults.border(
                focusedBorder = Border(BorderStroke(3.dp, Brand.Error), shape = shape),
            ),
            scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.05f),
            modifier = Modifier.size(108.dp),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Delete, contentDescription = "Delete", modifier = Modifier.size(28.dp))
            }
        }
    }
}
