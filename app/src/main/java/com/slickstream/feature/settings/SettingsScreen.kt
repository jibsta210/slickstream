package com.slickstream.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.slickstream.data.settings.CacheSize
import com.slickstream.data.settings.QualityPreference
import com.slickstream.data.settings.AudioLanguage
import com.slickstream.data.settings.SubtitleLanguage
import com.slickstream.data.settings.SubtitleSize
import com.slickstream.data.settings.SubtitleStyle
import com.slickstream.data.settings.UiDensity
import com.slickstream.feature.profile.ConfirmDialog
import com.slickstream.feature.update.UpdateUiState
import com.slickstream.feature.update.UpdateViewModel
import com.slickstream.BuildConfig
import com.slickstream.ui.theme.Brand

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val cacheStats by viewModel.cacheStats.collectAsStateWithLifecycle()
    val syncDiag by viewModel.syncDiagnostic.collectAsStateWithLifecycle()
    var showClearCacheDialog by remember { mutableStateOf(false) }
    var sourceInput by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { viewModel.refreshCacheStats() }

    val updateVm: UpdateViewModel = hiltViewModel()
    val updateState by updateVm.state.collectAsStateWithLifecycle()

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Brand.Background)
            .verticalScroll(rememberScrollState()),
    ) {
        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = Brand.OnSurface)
            }
            Spacer(Modifier.width(4.dp))
            Text(
                text = "Settings",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = Brand.OnSurface,
            )
        }

        Spacer(Modifier.height(8.dp))

        SettingsSection("Streaming quality") {
            OptionGroup(
                label = "On Wi-Fi",
                options = QualityPreference.entries,
                selected = settings.wifiQuality,
                labelOf = { it.label },
                onSelect = viewModel::setWifiQuality,
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "On mobile data",
                options = QualityPreference.entries,
                selected = settings.cellularQuality,
                labelOf = { it.label },
                onSelect = viewModel::setCellularQuality,
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "File size",
                options = com.slickstream.data.settings.StreamSizePreference.entries,
                selected = settings.streamSize,
                labelOf = { it.label },
                onSelect = viewModel::setStreamSize,
            )
            Spacer(Modifier.height(6.dp))
            Hint("Caps the quality of the source auto-picked when you hit Play, and how big a file to prefer within that quality (a 1080p episode can be 700 MB or 4 GB). You can still pick any source manually from the player's Quality sheet.")
        }

        SettingsSection("Downloads") {
            OptionGroup(
                label = "Download quality",
                options = QualityPreference.entries,
                selected = settings.downloadQuality,
                labelOf = { it.label },
                onSelect = viewModel::setDownloadQuality,
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "File size",
                options = com.slickstream.data.settings.StreamSizePreference.entries,
                selected = settings.downloadSize,
                labelOf = { it.label },
                onSelect = viewModel::setDownloadSize,
            )
            Spacer(Modifier.height(6.dp))
            Hint("What to grab when you tap Download for offline. A whole season at 720p · Smallest is a few GB; 1080p · Best can be 40+ GB. Applies to movies and episodes.")
        }

        SettingsSection("Streaming source") {
            val current = settings.customSourceUrl
            if (current.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Brand.Surface)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "✓ Custom source active",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF22C55E),
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = maskSource(current),
                            style = MaterialTheme.typography.bodySmall,
                            color = Brand.OnSurfaceDim,
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    SettingsPill("Clear", primary = false) {
                        viewModel.setCustomSourceUrl("")
                        sourceInput = ""
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
            TextField(
                value = sourceInput,
                onValueChange = { sourceInput = it },
                placeholder = { Text("Real-Debrid API token, or a full addon URL", color = Brand.OnSurfaceDim) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Brand.Surface,
                    unfocusedContainerColor = Brand.Surface,
                    focusedTextColor = Brand.OnSurface,
                    unfocusedTextColor = Brand.OnSurface,
                    cursorColor = Brand.Cyan,
                    focusedIndicatorColor = Brand.Cyan,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
            )
            Spacer(Modifier.height(10.dp))
            // Off while empty: saving nothing would erase the source already stored.
            SettingsPill("Save source", primary = true, enabled = sourceInput.isNotBlank()) {
                // Accepts a bare RD API token as well as a full URL.
                viewModel.setDebridToken(sourceInput.trim())
                sourceInput = ""
            }
            Spacer(Modifier.height(6.dp))
            Hint("Paste your Real-Debrid API TOKEN here (from real-debrid.com/apitoken) and it's wired up for you — or paste a full addon URL if you'd rather build it yourself at torrentio.strem.fun/configure.\n\nThis matters more than it sounds: the built-in indexer is the PLAIN public Torrentio, which never talks to Real-Debrid at all. Without this, an RD subscription does nothing for finding sources. With it, anything RD already has cached streams instantly as a direct download — no swarm, no seeders, no waiting for the file index, which is the single biggest cause of a slow start.\n\nQueried first, and it syncs to your signed-in TVs so you only enter it once. Keep it private — it is an account credential.")
        }

        SettingsSection("Display") {
            OptionGroup(
                label = "Density",
                options = UiDensity.entries,
                selected = settings.density,
                labelOf = { it.label },
                onSelect = viewModel::setDensity,
            )
            Spacer(Modifier.height(6.dp))
            Hint("Compact fits more on screen; Spacious makes everything larger. Applies instantly across the whole app.")
        }

        SettingsSection("Content") {
            OptionGroup(
                label = "Hide Indian films & TV",
                options = listOf(true, false),
                selected = settings.hideIndianContent,
                labelOf = { if (it) "On" else "Off" },
                onSelect = viewModel::setHideIndianContent,
            )
            Spacer(Modifier.height(6.dp))
            Hint("Hides Hindi, Tamil, Telugu, Malayalam and other Indian-language titles from every listing — Home, Movies, TV and search. Doesn't affect anything you've already saved.")
        }

        SettingsSection("Audio") {
            OptionGroup(
                label = "Preferred language",
                options = AudioLanguage.entries,
                selected = settings.audioLanguage,
                labelOf = { it.label },
                onSelect = viewModel::setAudioLanguage,
            )
            Spacer(Modifier.height(6.dp))
            Hint(
                "The language films and shows should be SPOKEN in. Applied to both playback engines. " +
                    "Multi-language releases (\"MULTi\", \"DUAL AUDIO\") often don't label their tracks — " +
                    "when we can't tell, the player says so and the audio button turns amber instead of " +
                    "quietly picking one.",
            )
        }

        SettingsSection("Subtitles") {
            OptionGroup(
                label = "Show subtitles by default",
                options = listOf(true, false),
                selected = settings.subtitlesEnabled,
                labelOf = { if (it) "On" else "Off" },
                onSelect = viewModel::setSubtitlesEnabled,
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "Preferred language",
                options = SubtitleLanguage.entries,
                selected = settings.subtitleLanguage,
                labelOf = { it.label },
                onSelect = viewModel::setSubtitleLanguage,
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "Text size",
                options = SubtitleSize.entries,
                selected = settings.subtitleSize,
                labelOf = { it.label },
                onSelect = viewModel::setSubtitleSize,
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "Style",
                options = SubtitleStyle.entries,
                selected = settings.subtitleStyle,
                labelOf = { it.label },
                onSelect = viewModel::setSubtitleStyle,
            )
            Spacer(Modifier.height(6.dp))
            Hint("When on, the player auto-selects this language if a match is found. You can always change subtitles, size and style from the CC button or here.")
        }

        SettingsSection("Storage") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Brand.Surface)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (cacheStats.loading) "Calculating…" else formatBytes(cacheStats.sizeBytes),
                        style = MaterialTheme.typography.titleMedium,
                        color = Brand.OnSurface,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = pluralizeTitles(cacheStats.titleCount),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Brand.OnSurfaceDim,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Clear cache",
                style = MaterialTheme.typography.labelLarge,
                color = Brand.Error,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Brand.SurfaceVariant)
                    .clickable(enabled = !cacheStats.loading && cacheStats.sizeBytes > 0) {
                        showClearCacheDialog = true
                    }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            )
            Spacer(Modifier.height(16.dp))
            OptionGroup(
                label = "Max cache size",
                options = CacheSize.entries,
                selected = settings.maxCacheSize,
                labelOf = { it.label },
                onSelect = viewModel::setMaxCacheSize,
            )
            Spacer(Modifier.height(6.dp))
            Hint("When the cache exceeds this size, the oldest titles are removed automatically. The title you're watching is never removed.")
        }

        SettingsSection("Cloud sync") {
            Hint("Favourites, profiles, settings, and your streaming source sync across your signed-in devices. If something isn't syncing, run the test — it reports exactly what's wrong (no account link, blocked database rules, or working).")
            Spacer(Modifier.height(12.dp))
            SettingsPill(
                label = if (syncDiag != null && syncDiag!!.startsWith("Testing")) "Testing…" else "Test cloud sync",
                primary = true,
            ) { viewModel.testSync() }
        }

        SettingsSection("App updates") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Brand.Surface)
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Version ${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.titleMedium,
                        color = Brand.OnSurface,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = when (val s = updateState) {
                            is UpdateUiState.Available -> "Update available: v${s.manifest.versionName}"
                            is UpdateUiState.Downloading -> "Downloading… ${s.percent}%"
                            is UpdateUiState.ReadyToInstall -> "Downloaded — ready to install"
                            UpdateUiState.Checking -> "Checking for updates…"
                            UpdateUiState.UpToDate -> "You're on the latest version"
                            is UpdateUiState.Error -> s.message
                            else -> "Tap below to check for a newer version"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = Brand.OnSurfaceDim,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (val s = updateState) {
                    is UpdateUiState.Available ->
                        SettingsPill("Update now", primary = true) { updateVm.startDownload(s.manifest) }
                    is UpdateUiState.ReadyToInstall ->
                        SettingsPill("Install", primary = true) { updateVm.launchInstall() }
                    else -> Unit
                }
                SettingsPill(
                    label = if (updateState is UpdateUiState.Checking) "Checking…" else "Check for updates",
                    primary = false,
                ) { updateVm.forceCheck() }
            }
        }

        Spacer(Modifier.height(32.dp))
    }

    syncDiag?.let { result ->
        ConfirmDialog(
            title = "Cloud sync",
            message = result,
            confirmLabel = "OK",
            dismissLabel = "Close",
            onConfirm = viewModel::dismissSyncDiagnostic,
            onDismiss = viewModel::dismissSyncDiagnostic,
        )
    }

    if (showClearCacheDialog) {
        ConfirmDialog(
            title = "Clear cache?",
            message = "This deletes all downloaded torrent data from this device. Anything you're watching right now is unaffected. This can't be undone.",
            confirmLabel = "Clear",
            destructive = true,
            onConfirm = {
                viewModel.clearCache()
                showClearCacheDialog = false
            },
            onDismiss = { showClearCacheDialog = false },
        )
    }
}

private fun formatBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024
    val gb = mb * 1024
    return when {
        bytes >= gb -> String.format("%.2f GB", bytes / gb)
        bytes >= mb -> String.format("%.1f MB", bytes / mb)
        bytes >= kb -> String.format("%.0f KB", bytes / kb)
        else -> "$bytes B"
    }
}

private fun pluralizeTitles(count: Int): String =
    if (count == 1) "1 cached title" else "$count cached titles"

/** Hide the secret token when echoing a source URL back on screen (…realdebrid=••••••…). */
private fun maskSource(url: String): String =
    url.replace(Regex("=[A-Za-z0-9_-]{6,}"), "=••••••")

@Composable
private fun SettingsPill(label: String, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = if (primary) Brand.Background else Brand.OnSurface,
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.4f)
            .clip(RoundedCornerShape(50))
            .background(if (primary) Brand.Violet else Brand.SurfaceVariant)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = Brand.Cyan,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun <T> OptionGroup(
    label: String,
    options: List<T>,
    selected: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = Brand.OnSurface,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { option ->
                Chip(
                    text = labelOf(option),
                    selected = option == selected,
                    onClick = { onSelect(option) },
                )
            }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = if (selected) Color.White else Brand.OnSurface,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Brand.Violet else Brand.SurfaceVariant)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = Brand.OnSurfaceDim,
    )
}
