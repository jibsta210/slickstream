package com.slickstream.cast

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.mediarouter.media.MediaRouteSelector
import com.slickstream.ui.theme.Brand
import kotlinx.coroutines.launch

/** Same connection/chooser in the browsing shell and both phone playback backends. */
@Composable
fun CastButton(expanded: Boolean = false, viewModel: CastViewModel = hiltViewModel()) {
    val state by viewModel.connection.collectAsStateWithLifecycle()
    var unavailable by remember { mutableStateOf(false) }
    // Non-null while the picker (or, once connected, the disconnect dialog) is open.
    var openSelector by remember { mutableStateOf<MediaRouteSelector?>(null) }
    val scope = rememberCoroutineScope()
    val onClick: () -> Unit = {
        scope.launch {
            // Cast loads in the background after launch, so an early tap waits for it here.
            val selector = viewModel.manager.awaitContext()?.mergedSelector
            if (selector == null) {
                unavailable = true
            } else {
                openSelector = selector
            }
        }
    }
    CastDestinationControl(state, expanded, onClick)
    openSelector?.let { selector ->
        val close: () -> Unit = { openSelector = null }
        if (state.connected || state.connecting) {
            CastConnectedDialog(state, onDisconnect = { viewModel.manager.stopCasting() }, onDismiss = close)
        } else {
            CastDeviceDialog(selector, onDismiss = close)
        }
    }
    if (unavailable) com.slickstream.feature.profile.ConfirmDialog(
        title = "Cast unavailable",
        message = "Casting needs Google Play services on this phone. Check that it is installed and up to date.",
        confirmLabel = "OK",
        onConfirm = { unavailable = false },
        onDismiss = { unavailable = false },
        dismissLabel = null,
    )
}

@Composable
internal fun CastDestinationControl(state: CastConnectionState, expanded: Boolean, onClick: () -> Unit) {
    val icon = if (state.connected) Icons.Default.CastConnected else Icons.Default.Cast
    val tint = if (state.connected || state.connecting) Brand.Cyan else Brand.OnSurface
    if (expanded) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClick = onClick)
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, contentDescription = "Cast to TV", tint = tint)
            Text(state.label, color = tint, style = MaterialTheme.typography.labelLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        }
    } else {
        IconButton(onClick = onClick) { Icon(icon, contentDescription = "Cast to TV", tint = tint) }
    }
}
