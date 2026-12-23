package com.slickstream.tv.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.slickstream.tv.components.TvFocusAnchor
import com.slickstream.tv.components.TvPillButton
import com.slickstream.ui.theme.Brand

/**
 * Full-screen brand overlay (never a native dialog) that shows the pairing code for the user to
 * enter on their phone (Profile → Link a TV). Signs the TV in when the phone claims the code.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun TvCodePairDialog(
    onDismiss: () -> Unit,
    onSignedIn: () -> Unit,
    viewModel: TvCodePairViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.start() }
    // Read live, not from [state]: reopening the dialog composes once with the previous run's Success.
    LaunchedEffect(state) {
        if (viewModel.state.value is TvCodePairViewModel.State.Success) onSignedIn()
    }
    val close = { viewModel.cancel(); onDismiss() }
    BackHandler { close() }

    // This is drawn over the Profile screen in the same focus tree, so it has to take focus and keep it.
    val closeAnchor = remember { TvFocusAnchor() }
    val retryAnchor = remember { TvFocusAnchor() }
    val failed = state is TvCodePairViewModel.State.Error
    LaunchedEffect(failed) {
        val target = if (failed) retryAnchor else closeAnchor
        target.reset()
        target.requestUntilFocused()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brand.Background.copy(alpha = 0.96f))
            .focusProperties { exit = { FocusRequester.Cancel } }
            .focusGroup(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier.width(720.dp).clip(RoundedCornerShape(24.dp)).background(Brand.Surface).padding(48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            when (val s = state) {
                is TvCodePairViewModel.State.Showing -> {
                    Text("Link this TV", style = MaterialTheme.typography.headlineMedium, color = Brand.OnSurface)
                    Text(
                        text = "On your phone, open SlickStream → Profile → \"Link a TV\" and enter this code:",
                        style = MaterialTheme.typography.titleMedium,
                        color = Brand.OnSurfaceDim,
                        textAlign = TextAlign.Center,
                    )
                    Text(s.code, fontSize = 72.sp, color = Brand.Violet, style = MaterialTheme.typography.displayLarge)
                    Text("Waiting for your phone…", style = MaterialTheme.typography.bodyMedium, color = Brand.OnSurfaceDim)
                }
                is TvCodePairViewModel.State.Error -> {
                    Text("Couldn't pair", style = MaterialTheme.typography.headlineSmall, color = Brand.OnSurface)
                    Text(s.message, style = MaterialTheme.typography.bodyLarge, color = Brand.Error, textAlign = TextAlign.Center)
                }
                else -> Text("Starting…", style = MaterialTheme.typography.titleLarge, color = Brand.OnSurface)
            }
            if (failed) {
                TvPillButton(label = "Try again", onClick = { viewModel.start() }, focusAnchor = retryAnchor)
            }
            // Outside the `when` so there is always one focusable button, whatever the state.
            TvPillButton(label = if (failed) "Close" else "Cancel", onClick = close, focusAnchor = closeAnchor)
        }
    }
}
