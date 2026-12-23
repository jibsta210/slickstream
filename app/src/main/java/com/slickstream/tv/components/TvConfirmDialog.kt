package com.slickstream.tv.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.slickstream.ui.theme.Brand

/**
 * A styled, brand-themed confirmation dialog for the TV UI — never the native AlertDialog look.
 *
 * Both buttons are D-pad focusable. A [destructive] dialog opens on the dismiss button, so a double
 * press of OK can't delete anything; otherwise it opens on the confirm button. Back press + clicking the scrim both dismiss as cancel. [destructive] paints
 * the confirm button in the brand error red for "sign out" / "clear" actions.
 */
@Composable
fun TvConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    dismissLabel: String = "Cancel",
) {
    val initialFocus = remember { TvFocusAnchor() }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
            usePlatformDefaultWidth = false,
        ),
    ) {
        LaunchedEffect(Unit) { initialFocus.requestUntilFocused() }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xCC000000)),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(22.dp),
                colors = androidx.tv.material3.SurfaceDefaults.colors(containerColor = Brand.Surface),
                modifier = Modifier.width(540.dp),
            ) {
                Column(
                    modifier = Modifier.padding(32.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleLarge,
                        color = Brand.OnSurface,
                    )
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Brand.OnSurfaceDim,
                    )
                    Spacer(Modifier.padding(top = 4.dp))
                    Row(
                        modifier = Modifier.padding(top = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.End),
                    ) {
                        DialogButton(
                            label = dismissLabel,
                            onClick = onDismiss,
                            container = Brand.SurfaceVariant,
                            focusedContainer = Brand.SurfaceVariant,
                            ring = Color.White,
                            focusAnchor = initialFocus.takeIf { destructive },
                        )
                        DialogButton(
                            label = confirmLabel,
                            onClick = onConfirm,
                            container = if (destructive) Brand.Error else Brand.Violet,
                            focusedContainer = if (destructive) Brand.Error else Brand.Violet,
                            ring = Color.White,
                            focusAnchor = initialFocus.takeUnless { destructive },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DialogButton(
    label: String,
    onClick: () -> Unit,
    container: Color,
    focusedContainer: Color,
    ring: Color,
    focusAnchor: TvFocusAnchor?,
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = container,
            focusedContainerColor = focusedContainer,
            contentColor = Color.White,
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                border = androidx.compose.foundation.BorderStroke(3.dp, ring),
                shape = shape,
            ),
        ),
        scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.05f),
        modifier = Modifier.tvFocusAnchor(focusAnchor),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        )
    }
}
