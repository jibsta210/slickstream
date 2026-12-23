package com.slickstream.cast

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.slickstream.feature.profile.ConfirmDialog
import com.slickstream.ui.theme.Brand

/** Pick a TV to cast to. Scans the network only while it is open. */
@Composable
internal fun CastDeviceDialog(selector: MediaRouteSelector, onDismiss: () -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val router = remember { MediaRouter.getInstance(appContext) }
    var routes by remember { mutableStateOf(router.castTargets(selector)) }

    DisposableEffect(router, selector) {
        val callback = object : MediaRouter.Callback() {
            private fun refresh() { routes = router.castTargets(selector) }
            override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
            override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = refresh()
        }
        router.addCallback(selector, callback, MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN)
        routes = router.castTargets(selector)
        onDispose { router.removeCallback(callback) }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = Brand.Surface,
            tonalElevation = 0.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Watch on TV",
                        style = MaterialTheme.typography.titleLarge,
                        color = Brand.OnSurface,
                        modifier = Modifier.weight(1f),
                    )
                    CircularProgressIndicator(
                        color = Brand.Violet,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                }
                if (routes.isEmpty()) {
                    Text(
                        text = "Looking for TVs. Make sure your TV is on and on the same Wi-Fi as this phone.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Brand.OnSurfaceDim,
                    )
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                        items(routes, key = { it.id }) { target ->
                            CastTargetRow(target) {
                                // Gone from the network since it was listed: the next scan drops it.
                                router.routes.firstOrNull { it.id == target.id }?.let {
                                    it.select()
                                    onDismiss()
                                }
                            }
                        }
                    }
                }
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(contentColor = Brand.OnSurfaceDim),
                    modifier = Modifier.align(Alignment.End),
                ) {
                    Text("Cancel", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}

/** Shown instead of the picker while a TV is connected. */
@Composable
internal fun CastConnectedDialog(state: CastConnectionState, onDisconnect: () -> Unit, onDismiss: () -> Unit) {
    ConfirmDialog(
        title = state.label,
        message = "Disconnect to stop casting and watch on this phone.",
        confirmLabel = "Disconnect",
        onConfirm = { onDisconnect(); onDismiss() },
        onDismiss = onDismiss,
        dismissLabel = "Close",
    )
}

@Composable
private fun CastTargetRow(target: CastTarget, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.Tv, contentDescription = null, tint = Brand.Cyan)
        Spacer(Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = target.name,
                style = MaterialTheme.typography.titleMedium,
                color = Brand.OnSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!target.detail.isNullOrBlank()) {
                Text(
                    text = target.detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Brand.OnSurfaceDim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** A snapshot of one route: RouteInfo changes in place, so Compose would miss its updates. */
private data class CastTarget(val id: String, val name: String, val detail: String?)

private fun MediaRouter.castTargets(selector: MediaRouteSelector): List<CastTarget> =
    routes.filter { !it.isDefault && !it.isBluetooth && it.isEnabled && it.matchesSelector(selector) }
        .map { CastTarget(it.id, it.name, it.description) }
        .distinctBy { it.id }
        .sortedBy { it.name.lowercase() }
