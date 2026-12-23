package com.slickstream.tv

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.hilt.navigation.compose.hiltViewModel
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.feature.details.MediaPreviews
import com.slickstream.feature.home.HeroPlayViewModel
import com.slickstream.feature.profile.ProfileViewModel
import com.slickstream.navigation.NavArg
import com.slickstream.navigation.Routes
import com.slickstream.tv.components.TvDestination
import com.slickstream.tv.components.TvNavRail
import com.slickstream.feature.live.LivePlayerScreen
import com.slickstream.tv.screen.TvCatalogScreen
import com.slickstream.tv.screen.TvCategoryScreen
import com.slickstream.tv.screen.TvScreenCalibrationScreen
import com.slickstream.tv.screen.TvSettingsScreen
import com.slickstream.tv.screen.TvSportsScreen
import com.slickstream.tv.screen.TvDetailsScreen
import com.slickstream.tv.screen.TvDownloadsScreen
import com.slickstream.tv.screen.TvFavoritesScreen
import com.slickstream.tv.screen.TvHomeScreen
import com.slickstream.tv.screen.TvPlayerScreen
import com.slickstream.tv.screen.TvProfilePickerScreen
import com.slickstream.tv.screen.TvProfileScreen
import com.slickstream.tv.screen.TvSearchScreen
import com.slickstream.ui.theme.Brand
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * Root Android TV composable, referenced from [com.slickstream.MainActivity].
 *
 * Layout: a persistent left [TvNavRail] (Browse / Search / Favorites / Profile) beside a
 * navigation-compose [NavHost] that renders the active section plus the full-screen details and
 * player routes (which hide the rail). Everything is reachable with a D-pad only. Existing
 * feature ViewModels are reused on every screen — no data logic is duplicated here.
 */
@Composable
fun TvApp() {
    SlickStreamTvTheme {
        val navController = rememberNavController()
        val backStack by navController.currentBackStackEntryAsState()
        val currentRoute = backStack?.destination?.route
        val profileViewModel: ProfileViewModel = hiltViewModel()
        val activeProfile by profileViewModel.activeProfile.collectAsStateWithLifecycle()
        val heroPlay: HeroPlayViewModel = hiltViewModel()

        // On app launch, land focus on the nav rail (the selected/Home item) so it's obvious you're in
        // the menu — otherwise focus went to the home hero and a RIGHT press scrolled the carousel when
        // the user expected to move through the menu. Fires once; the retry rides past first layout.
        val railFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) {
            repeat(15) {
                delay(40)
                if (runCatching { railFocus.requestFocus() }.isSuccess) return@LaunchedEffect
            }
        }

        // No launch picker: the app reopens straight into the last-used profile (ProfileRepository
        // persists activeProfileId across launches). One active-profile rail item opens the unified
        // quick switcher + settings hub; there is no duplicate generic Profile destination.

        // The rail is shown for the four top-level sections; details + player are immersive.
        val showRail = currentRoute == null ||
            currentRoute == Routes.HOME ||
            currentRoute == Routes.MOVIES ||
            currentRoute == Routes.TV ||
            currentRoute == Routes.SPORTS ||
            currentRoute == Routes.SEARCH ||
            currentRoute == Routes.FAVORITES ||
            currentRoute == Routes.PROFILE

        // Safety net: a remote with nothing focused feels dead. Each screen restores its own focus first
        // (see TvFocusTicket); if nothing holds it after that, the menu takes it.
        var shellHasFocus by remember { mutableStateOf(false) }
        var railFocusNow by remember { mutableStateOf(false) }
        LaunchedEffect(currentRoute) {
            if (!showRail) return@LaunchedEffect
            snapshotFlow { shellHasFocus }.collectLatest { hasFocus ->
                if (hasFocus) return@collectLatest
                val wait = if (railFocusNow) 60L else FOCUS_RESTORE_GRACE_MS
                railFocusNow = false
                repeat(5) {
                    delay(wait)
                    runCatching { railFocus.requestFocus() }
                }
            }
        }

        // Resolve which rail item is highlighted from the current route.
        val selectedRoute = when (currentRoute) {
            Routes.MOVIES -> Routes.MOVIES
            Routes.TV -> Routes.TV
            Routes.SPORTS -> Routes.SPORTS
            Routes.SEARCH -> Routes.SEARCH
            Routes.FAVORITES -> Routes.FAVORITES
            Routes.PROFILE -> Routes.PROFILE
            else -> Routes.HOME
        }

        // False while a screen change is still settling, so a double or bouncing OK can't open two copies.
        fun canNavigate(): Boolean =
            navController.currentBackStackEntry?.lifecycle?.currentState
                ?.isAtLeast(Lifecycle.State.RESUMED) == true

        fun open(route: String) {
            if (canNavigate()) navController.navigate(route)
        }

        fun openDetails(item: MediaItem) {
            if (!canNavigate()) return
            MediaPreviews.put(item)
            navController.navigate(Routes.details(item.mediaType, item.id))
        }

        fun openPlayer(
            type: MediaType,
            id: Int,
            season: Int? = null,
            episode: Int? = null,
            startOver: Boolean = false,
        ) {
            open(Routes.player(type, id, season, episode, startOver))
        }

        fun openCategory(type: MediaType, genreId: Int, name: String) {
            open(Routes.category(type, genreId, name))
        }

        // Sources are looked up per episode, so Play on a show always has to name one.
        fun playFromHero(item: MediaItem) {
            val first = if (item.mediaType == MediaType.TV) 1 else null
            heroPlay.play(
                item = item,
                onFromStart = { openPlayer(it.mediaType, it.id, first, first) },
                onResume = { h ->
                    openPlayer(h.media.mediaType, h.media.id, h.progress.season, h.progress.episode)
                },
                onDetails = ::openDetails,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brand.Background),
        ) {
            Row(
                Modifier
                    .fillMaxSize()
                    .onFocusChanged { shellHasFocus = it.hasFocus },
            ) {
                if (showRail) {
                    TvNavRail(
                        selectedRoute = selectedRoute,
                        onSelect = { dest -> navigateTopLevel(navController, dest) },
                        activeProfile = activeProfile,
                        selectedItemFocus = railFocus,
                    )
                }

                // ZERO shell inset on EVERY route. Any inset here framed the content (player video,
                // detail/home backdrops, all of it) in dark blue-grey Brand.Background (#0B0B0F) — the
                // UI-wide "blue-grey box / whole app scaled" bug. Backgrounds, backdrops and video now
                // bleed to the physical edge; 10-foot safe-area is the responsibility of each screen's
                // own foreground padding (rows/text), which is invisible because the menu background is
                // the same colour that fills the shell.
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxSize(),
                ) {
                    NavHost(
                        navController = navController,
                        startDestination = Routes.HOME,
                        modifier = Modifier.fillMaxSize(),
                        // Instant. The default is a 700ms crossfade that keeps two full screens
                        // composed and blended, while the outgoing one re-lays out without the rail.
                        enterTransition = { EnterTransition.None },
                        exitTransition = { ExitTransition.None },
                        popEnterTransition = { EnterTransition.None },
                        popExitTransition = { ExitTransition.None },
                    ) {
                        composable(Routes.HOME) {
                            TvHomeScreen(
                                onMediaClick = ::openDetails,
                                onPlayClick = ::playFromHero,
                                // Resume carries the saved season/episode so TV shows find episode
                                // sources (plain onPlayClick would play the show with no episode). A
                                // FINISHED show episode resumes the NEXT one, so a series you're working
                                // through continues forward instead of replaying what you just watched.
                                onResume = { h ->
                                    // continueWatching is pre-resolved (the finished->next-episode roll
                                    // happens in HomeViewModel), so play exactly what the tile shows.
                                    openPlayer(h.media.mediaType, h.media.id, h.progress.season, h.progress.episode)
                                },
                            )
                        }

                        composable(Routes.MOVIES) {
                            TvCatalogScreen(
                                mediaType = MediaType.MOVIE,
                                onMediaClick = ::openDetails,
                                onPlayClick = ::playFromHero,
                                onCategoryClick = { gid, name -> openCategory(MediaType.MOVIE, gid, name) },
                            )
                        }

                        composable(Routes.TV) {
                            TvCatalogScreen(
                                mediaType = MediaType.TV,
                                onMediaClick = ::openDetails,
                                onPlayClick = ::playFromHero,
                                onCategoryClick = { gid, name -> openCategory(MediaType.TV, gid, name) },
                            )
                        }

                        composable(
                            route = Routes.CATEGORY,
                            arguments = listOf(
                                navArgument(NavArg.MEDIA_TYPE) { type = NavType.StringType },
                                navArgument(NavArg.GENRE_ID) { type = NavType.IntType },
                                navArgument(NavArg.GENRE_NAME) { type = NavType.StringType },
                            ),
                        ) { entry ->
                            val a = entry.arguments
                            val type = runCatching {
                                MediaType.valueOf(a?.getString(NavArg.MEDIA_TYPE) ?: MediaType.MOVIE.name)
                            }.getOrDefault(MediaType.MOVIE)
                            TvCategoryScreen(
                                mediaType = type,
                                genreId = a?.getInt(NavArg.GENRE_ID) ?: -1,
                                genreName = a?.getString(NavArg.GENRE_NAME).orEmpty(),
                                onMediaClick = ::openDetails,
                                onBack = { navController.popBackStack() },
                            )
                        }

                        composable(Routes.SEARCH) {
                            TvSearchScreen(onMediaClick = ::openDetails)
                        }

                        composable(Routes.SPORTS) {
                            TvSportsScreen(onOpenPlayer = { navController.navigate(Routes.LIVE) { launchSingleTop = true } })
                        }

                        composable(Routes.LIVE) {
                            LivePlayerScreen(onBack = { navController.popBackStack() })
                        }

                        composable(Routes.FAVORITES) {
                            TvFavoritesScreen(onMediaClick = ::openDetails)
                        }

                        composable(Routes.PROFILE) {
                            TvProfileScreen(
                                onOpenSettings = { open(Routes.SETTINGS) },
                                onManageProfiles = { open(Routes.PROFILE_PICKER) },
                                onOpenDownloads = { open(Routes.DOWNLOADS) },
                                onOpenDiagnostics = { open(Routes.DIAGNOSTICS) },
                            )
                        }

                        composable(Routes.DOWNLOADS) {
                            TvDownloadsScreen(
                                onPlay = { type, id, season, episode -> openPlayer(type, id, season, episode) },
                            )
                        }

                        composable(Routes.DIAGNOSTICS) {
                            com.slickstream.feature.diagnostics.DiagnosticsScreen(onBack = { navController.popBackStack() })
                        }

                        composable(Routes.PROFILE_PICKER) {
                            TvProfilePickerScreen(
                                onProfileChosen = {
                                    railFocusNow = true
                                    navController.navigate(Routes.HOME) {
                                        popUpTo(Routes.HOME) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                },
                            )
                        }

                        composable(Routes.SETTINGS) {
                            TvSettingsScreen(
                                onOpenCalibration = { open(Routes.SCREEN_CALIBRATION) },
                            )
                        }

                        composable(Routes.SCREEN_CALIBRATION) {
                            TvScreenCalibrationScreen(onBack = { navController.popBackStack() })
                        }

                        composable(
                            route = Routes.DETAILS,
                            arguments = listOf(
                                navArgument(NavArg.MEDIA_TYPE) { type = NavType.StringType },
                                navArgument(NavArg.MEDIA_ID) { type = NavType.StringType },
                            ),
                        ) {
                            TvDetailsScreen(
                                onPlay = { type, id, season, episode ->
                                    openPlayer(type, id, season, episode)
                                },
                                onStartOver = { type, id, season, episode ->
                                    openPlayer(type, id, season, episode, startOver = true)
                                },
                                onMediaClick = ::openDetails,
                                onBack = { navController.popBackStack() },
                            )
                        }

                        composable(
                            route = Routes.PLAYER,
                            arguments = listOf(
                                navArgument(NavArg.MEDIA_TYPE) { type = NavType.StringType },
                                navArgument(NavArg.MEDIA_ID) { type = NavType.IntType },
                                navArgument(NavArg.SEASON) {
                                    type = NavType.IntType; defaultValue = -1
                                },
                                navArgument(NavArg.EPISODE) {
                                    type = NavType.IntType; defaultValue = -1
                                },
                                navArgument(NavArg.START_OVER) {
                                    type = NavType.BoolType; defaultValue = false
                                },
                            ),
                        ) {
                            TvPlayerScreen(
                                onBack = { navController.popBackStack() },
                                // End-of-movie autoplay: replace the current player on the back stack so
                                // back returns to where the user started, not a chain of finished movies.
                                onPlayMedia = { type, id ->
                                    navController.navigate(Routes.player(type, id)) {
                                        popUpTo(Routes.PLAYER) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                },
                                // End-of-series suggestion: open the picked show's details (you choose
                                // where to start). Replace the finished player so Back returns to browse.
                                onOpenDetails = { type, id ->
                                    navController.navigate(Routes.details(type, id)) {
                                        popUpTo(Routes.PLAYER) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                },
                                // "Add to multiview": REPLACE the player with the multiview screen so the
                                // single-title player (and its torrent/decoder) is released and the film
                                // continues as a tile. Back from multiview returns to browse, not to a
                                // second copy of the same film.
                                onOpenMultiview = {
                                    navController.navigate(Routes.LIVE) {
                                        popUpTo(Routes.PLAYER) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Longer than a screen needs to put focus back on the tile it was left through. */
private const val FOCUS_RESTORE_GRACE_MS = 900L

/** Navigate to a top-level section, keeping a single instance on the back stack. */
private fun navigateTopLevel(
    navController: androidx.navigation.NavController,
    dest: TvDestination,
) {
    navController.navigate(dest.route) {
        popUpTo(Routes.HOME) { saveState = true }
        launchSingleTop = true
        restoreState = true
    }
}
