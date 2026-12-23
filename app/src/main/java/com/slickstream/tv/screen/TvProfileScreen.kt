package com.slickstream.tv.screen

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Login
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwitchAccount
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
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
import com.slickstream.core.model.Profile
import com.slickstream.core.repository.AuthRepository
import com.slickstream.feature.profile.ProfileViewModel
import com.slickstream.tv.components.ConsumeOnResume
import com.slickstream.tv.components.TvConfirmDialog
import com.slickstream.tv.components.TvFocusAnchor
import com.slickstream.tv.components.rememberTvFocusTicket
import com.slickstream.tv.components.tvFocusAnchor
import com.slickstream.ui.components.ProfileAvatar
import com.slickstream.ui.theme.Brand
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.launch

/**
 * Exposes the singleton [AuthRepository] to composables. Auth/user state is owned by
 * [com.slickstream.feature.auth.AuthRepository] (Google OAuth via Credential Manager); the TV
 * profile screen reads [AuthRepository.currentUser] and drives sign-in/out through it, while the
 * existing [ProfileViewModel] handles clearing local watch history.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface TvAuthEntryPoint {
    fun authRepository(): AuthRepository
}

private fun authRepository(context: Context): AuthRepository =
    EntryPointAccessors.fromApplication(
        context.applicationContext,
        TvAuthEntryPoint::class.java,
    ).authRepository()

/**
 * Unified Android TV profile hub: the current identity, one-click switching, account state and app
 * settings all live on this screen. Sign-out and clear-history are confirmed with a styled brand
 * dialog (never a native AlertDialog).
 */
@Composable
fun TvProfileScreen(
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    onManageProfiles: () -> Unit = {},
    onOpenDownloads: () -> Unit = {},
    onOpenDiagnostics: () -> Unit = {},
    profileViewModel: ProfileViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val authRepository = remember { authRepository(context) }
    val user by authRepository.currentUser.collectAsStateWithLifecycle()
    val needsSignInToSync by authRepository.needsSignInToSync.collectAsStateWithLifecycle()
    val profiles by profileViewModel.profiles.collectAsStateWithLifecycle()
    val activeProfile by profileViewModel.activeProfile.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // Re-hydrate any persisted session when the screen first appears.
    LaunchedEffect(Unit) { authRepository.restoreSession() }

    var dialog by remember { mutableStateOf<ProfileDialog?>(null) }
    var signInError by remember { mutableStateOf<String?>(null) }
    var showPairing by remember { mutableStateOf(false) }

    // Back from Settings, Downloads and the rest returns to the button that opened them.
    val focusTicket = rememberTvFocusTicket()
    focusTicket.ConsumeOnResume()
    fun openFrom(key: String, open: () -> Unit) {
        focusTicket.record("", key)
        open()
    }
    fun returnAnchor(key: String): TvFocusAnchor? = focusTicket.anchor.takeIf { focusTicket.pendingItem == key }

    // The sign-in overlay takes focus while it is up and its focused button goes with it, so hand focus
    // back to the button it was opened from.
    val accountAnchor = remember { TvFocusAnchor() }
    var pairingWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(showPairing) {
        if (showPairing) {
            pairingWasOpen = true
        } else if (pairingWasOpen) {
            pairingWasOpen = false
            accountAnchor.reset()
            accountAnchor.requestUntilFocused()
        }
    }

    // Switching is the primary profile action, so land on the active identity once. A later switch
    // updates the active marker without yanking D-pad focus back to that tile.
    val firstFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    var initialFocusRequested by remember { mutableStateOf(false) }
    val initialFocusId = activeProfile?.id ?: profiles.firstOrNull()?.id
    LaunchedEffect(initialFocusId) {
        if (initialFocusRequested) return@LaunchedEffect
        if (focusTicket.isReturning && focusTicket.anchor.requestUntilFocused()) {
            initialFocusRequested = true
            return@LaunchedEffect
        }
        if (initialFocusId == null) return@LaunchedEffect
        repeat(20) {
            kotlinx.coroutines.delay(40)
            if (runCatching { firstFocus.requestFocus() }.isSuccess) {
                initialFocusRequested = true
                return@LaunchedEffect
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Brand.Background)
            // Sized to fit 540dp at the default density; larger densities scroll to the last actions.
            .verticalScroll(rememberScrollState())
            .padding(start = 56.dp, end = 56.dp, top = 36.dp, bottom = 27.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = activeProfile?.name ?: "Profile",
                style = MaterialTheme.typography.headlineMedium,
                color = Brand.OnSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = buildString {
                    append("Profiles & settings")
                    if (activeProfile?.isKids == true) append(" · Kids")
                    append(
                        when {
                            needsSignInToSync -> " · Not syncing. Sign in again to sync."
                            else -> user?.email?.let { " · Syncing with $it" } ?: " · Local only"
                        },
                    )
                },
                style = MaterialTheme.typography.bodyLarge,
                color = Brand.OnSurfaceDim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "Switch profile",
                style = MaterialTheme.typography.titleMedium,
                color = Brand.OnSurface,
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                items(profiles, key = { it.id }) { profile ->
                    QuickProfileItem(
                        profile = profile,
                        active = profile.id == activeProfile?.id,
                        onClick = {
                            if (profile.id != activeProfile?.id) profileViewModel.select(profile.id)
                        },
                        modifier = if (profile.id == initialFocusId) {
                            Modifier.focusRequester(firstFocus)
                        } else {
                            Modifier
                        },
                    )
                }
                item {
                    ManageProfilesItem(
                        onClick = { openFrom("profiles", onManageProfiles) },
                        focusAnchor = returnAnchor("profiles"),
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.width(520.dp)) {
            ProfileAction(
                icon = Icons.Rounded.Settings,
                label = "Settings",
                onClick = { openFrom("settings", onOpenSettings) },
                focusAnchor = returnAnchor("settings"),
            )

            ProfileAction(
                icon = Icons.Rounded.Download,
                label = "Downloads",
                onClick = { openFrom("downloads", onOpenDownloads) },
                focusAnchor = returnAnchor("downloads"),
            )

            ProfileAction(
                icon = Icons.Rounded.BugReport,
                label = "Diagnostics",
                onClick = { openFrom("diagnostics", onOpenDiagnostics) },
                focusAnchor = returnAnchor("diagnostics"),
            )

            // One button that changes label, so it keeps focus when the account state flips.
            // An account that isn't linked for sync needs signing in again, not signing out.
            val signedIn = user != null && !needsSignInToSync
            ProfileAction(
                icon = if (signedIn) Icons.AutoMirrored.Rounded.Logout else Icons.AutoMirrored.Rounded.Login,
                label = when {
                    signedIn -> "Sign out"
                    needsSignInToSync -> "Sign in again to sync"
                    else -> "Sign in with Google"
                },
                onClick = {
                    if (signedIn) {
                        dialog = ProfileDialog.SignOut
                    } else {
                        signInError = null
                        showPairing = true
                    }
                },
                focusAnchor = accountAnchor,
            )

            ProfileAction(
                icon = Icons.Rounded.DeleteSweep,
                label = "Clear watch history",
                destructive = true,
                onClick = { dialog = ProfileDialog.ClearHistory },
            )

            signInError?.let { msg ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Brand.Error.copy(alpha = 0.14f))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Brand.Error,
                    )
                }
            }
        }
    }

    when (dialog) {
        ProfileDialog.SignOut -> TvConfirmDialog(
            title = "Sign out?",
            message = "You'll need to sign in again to sync your favourites across devices.",
            confirmLabel = "Sign out",
            destructive = true,
            onConfirm = {
                scope.launch { authRepository.signOut() }
                dialog = null
            },
            onDismiss = { dialog = null },
        )

        ProfileDialog.ClearHistory -> TvConfirmDialog(
            title = "Clear watch history?",
            message = "This removes every \"Continue Watching\" entry on this device. It can't be undone.",
            confirmLabel = "Clear",
            destructive = true,
            onConfirm = {
                profileViewModel.clearWatchHistory()
                dialog = null
            },
            onDismiss = { dialog = null },
        )

        null -> Unit
    }

    if (showPairing) {
        TvCodePairDialog(
            onDismiss = { showPairing = false },
            onSignedIn = { showPairing = false },
        )
    }
}

private enum class ProfileDialog { SignOut, ClearHistory }

@Composable
private fun QuickProfileItem(
    profile: Profile,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        interactionSource = interaction,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) Brand.SurfaceVariant else Brand.Surface,
            focusedContainerColor = Brand.Violet,
            contentColor = Brand.OnSurface,
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                androidx.compose.foundation.BorderStroke(3.dp, Color.White),
                shape = shape,
            ),
        ),
        scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.04f),
        modifier = modifier.width(210.dp).height(76.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProfileAvatar(
                name = profile.name,
                colorIndex = profile.colorIndex,
                isKids = profile.isKids,
                avatarIndex = profile.avatarIndex,
                size = 48.dp,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = when {
                        active && profile.isKids -> "Active · Kids"
                        active -> "Active"
                        profile.isKids -> "Kids"
                        else -> "Switch"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = when {
                        focused -> Color.White.copy(alpha = 0.82f)
                        active -> Brand.Cyan
                        else -> Brand.OnSurfaceDim
                    },
                    maxLines = 1,
                )
            }
            if (active) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Active profile",
                    tint = if (focused) Color.White else Brand.Cyan,
                    modifier = Modifier.size(22.dp),
                )
            }
        }
    }
}

@Composable
private fun ManageProfilesItem(onClick: () -> Unit, focusAnchor: TvFocusAnchor?) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Brand.Surface,
            focusedContainerColor = Brand.Violet,
            contentColor = Brand.OnSurface,
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                androidx.compose.foundation.BorderStroke(3.dp, Color.White),
                shape = shape,
            ),
        ),
        scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.04f),
        modifier = Modifier.tvFocusAnchor(focusAnchor).width(190.dp).height(76.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.SwitchAccount, contentDescription = null, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(12.dp))
            Column {
                Text("All profiles", style = MaterialTheme.typography.titleSmall)
                Text("Add or manage", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ProfileAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    destructive: Boolean = false,
    focusAnchor: TvFocusAnchor? = null,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        onClick = onClick,
        shape = ClickableSurfaceDefaults.shape(shape = shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = Brand.Surface,
            focusedContainerColor = if (destructive) Brand.Error else Brand.Violet,
            contentColor = if (destructive) Brand.Error else Brand.OnSurface,
            focusedContentColor = Color.White,
        ),
        border = ClickableSurfaceDefaults.border(
            focusedBorder = Border(
                border = androidx.compose.foundation.BorderStroke(
                    3.dp,
                    if (destructive) Brand.Error else Brand.Violet,
                ),
                shape = shape,
            ),
        ),
        scale = ClickableSurfaceDefaults.scale(scale = 1f, focusedScale = 1.03f),
        modifier = Modifier
            .tvFocusAnchor(focusAnchor)
            .fillMaxWidth()
            .height(48.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(26.dp))
            Spacer(Modifier.width(18.dp))
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}
