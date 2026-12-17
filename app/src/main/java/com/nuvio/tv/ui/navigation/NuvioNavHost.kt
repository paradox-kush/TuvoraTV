package com.nuvio.tv.ui.navigation

import com.nuvio.tv.ui.theme.NuvioMotion
import com.nuvio.tv.ui.components.PlaybackAvailabilityProvider
import com.nuvio.tv.ui.components.LocalPlaybackAvailability
import com.nuvio.tv.ui.components.canStream
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import com.nuvio.tv.R
import com.nuvio.tv.LocalRootContentInset
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import com.nuvio.tv.core.player.LocalBackgroundTrailerController
import com.nuvio.tv.ui.screens.home.HOME_HERO_TRAILER_OWNER
import com.nuvio.tv.ui.components.BackgroundTrailerLayer
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder

import androidx.compose.animation.core.tween
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.ui.components.NuvioUndoToast
import com.nuvio.tv.ui.theme.NuvioTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import com.nuvio.tv.core.analytics.Breadcrumbs
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.build.AppFeaturePolicy
import com.nuvio.tv.core.party.PartyMedia
import com.nuvio.tv.domain.model.ExperienceMode
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.ui.screens.CatalogSeeAllScreen
import com.nuvio.tv.ui.screens.ExperienceModeSelectionScreen
import com.nuvio.tv.ui.screens.LayoutSelectionScreen
import com.nuvio.tv.ui.screens.detail.MetaDetailsScreen
import com.nuvio.tv.ui.screens.home.HomeScreen
import com.nuvio.tv.ui.screens.addon.AddonManagerScreen
import com.nuvio.tv.ui.screens.addon.CatalogOrderScreen
import com.nuvio.tv.ui.screens.calendar.CalendarScreen
import com.nuvio.tv.ui.screens.library.LibraryScreen
import com.nuvio.tv.ui.screens.player.PlayerExitReason
import com.nuvio.tv.ui.screens.player.PlayerScreen
import com.nuvio.tv.ui.screens.player.PostPlayRecommendation
import com.nuvio.tv.ui.screens.player.clean.CleanLivePlayerRoute
import com.nuvio.tv.ui.screens.player.clean.CleanLivePlayerViewModel
import com.nuvio.tv.ui.screens.player.playerBackOpensCurrentEpisodeStreams
import com.nuvio.tv.ui.screens.party.PartyScreen
import com.nuvio.tv.ui.screens.plugin.PluginScreen
import com.nuvio.tv.ui.screens.search.DiscoverScreen
import com.nuvio.tv.ui.screens.search.SearchScreen
import com.nuvio.tv.ui.screens.settings.AboutScreen
import com.nuvio.tv.ui.screens.settings.LayoutSettingsScreen
import com.nuvio.tv.ui.screens.settings.LicensesAttributionsScreen
import com.nuvio.tv.ui.screens.settings.PlaybackSettingsScreen
import com.nuvio.tv.ui.screens.settings.SettingsScreen
import com.nuvio.tv.ui.screens.settings.SupportersContributorsScreen
import com.nuvio.tv.ui.screens.settings.ThemeSettingsScreen
import com.nuvio.tv.ui.screens.settings.TrackingSettingsScreen
import com.nuvio.tv.ui.screens.settings.TmdbSettingsScreen
import com.nuvio.tv.ui.screens.stream.StreamScreen
import com.nuvio.tv.ui.screens.home.ContinueWatchingItem
import com.nuvio.tv.ui.screens.account.AuthSignInScreen
import com.nuvio.tv.ui.screens.home.contentId
import com.nuvio.tv.ui.screens.home.contentType
import com.nuvio.tv.ui.screens.account.AuthQrSignInScreen
import com.nuvio.tv.ui.screens.cast.CastDetailScreen
import com.nuvio.tv.ui.screens.profile.ProfileSelectionMode
import com.nuvio.tv.ui.screens.profile.ProfileSelectionScreen
import com.nuvio.tv.ui.screens.tmdb.TmdbEntityBrowseScreen
import com.nuvio.tv.ui.screens.home.HeroBackdropState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

/** The single feedback-string mapping shared by every Live TV ingress rejection path. */
@androidx.annotation.StringRes
private fun cleanLiveFeedbackMessage(feedback: CleanLiveIngressFeedback): Int = when (feedback) {
    CleanLiveIngressFeedback.INVALID_REQUEST -> R.string.clean_live_ingress_invalid
    CleanLiveIngressFeedback.UNAVAILABLE -> R.string.clean_live_ingress_unavailable
    CleanLiveIngressFeedback.PROFILE_CHANGED -> R.string.clean_live_ingress_profile_changed
}

@Composable
fun NuvioNavHost(
    navController: NavHostController,
    startDestination: String = Screen.Home.route,
    hideBuiltInHeaders: Boolean = false,
    discoverIsRoot: Boolean = false
) {
    PlaybackAvailabilityProvider {
        // The NavController keeps its back stack ViewModels in the store of the owner it is
        // composed under, so use the session store when MainActivity provides one.
        val navViewModelStoreOwner = LocalNavViewModelStoreOwner.current
            ?: checkNotNull(LocalViewModelStoreOwner.current)
        CompositionLocalProvider(LocalViewModelStoreOwner provides navViewModelStoreOwner) {
            Box(modifier = Modifier.fillMaxSize()) {
                LocalBackgroundTrailerController.current?.let { controller ->
                    BackgroundTrailerLayer(controller = controller)
                }
                PlaybackNavHost(navController, startDestination, hideBuiltInHeaders, discoverIsRoot)
            }
        }
    }
}

// Root destinations carry the legacy sidebar inset themselves so the NavHost container
// keeps a constant width while navigating between root and non-root routes.
private fun NavGraphBuilder.rootComposable(
    route: String,
    withInset: Boolean = true,
    content: @Composable (NavBackStackEntry) -> Unit
) {
    composable(route) { backStackEntry ->
        val inset = if (withInset) LocalRootContentInset.current else 0.dp
        Box(modifier = Modifier.padding(start = inset)) {
            content(backStackEntry)
        }
    }
}

@Composable
private fun PlaybackNavHost(
    navController: NavHostController,
    startDestination: String,
    hideBuiltInHeaders: Boolean,
    discoverIsRoot: Boolean
) {
    val playbackAvailability = LocalPlaybackAvailability.current
    val context = LocalContext.current
    val cleanLiveIngressViewModel =
        androidx.hilt.navigation.compose.hiltViewModel<CleanLiveIngressViewModel>()
    val cleanLiveIngressJob = remember { AtomicReference<Job?>(null) }
    // Live TV ingress feedback, drawn in-app (DR-12: it stays until dismissed, never a fading system toast)
    // and cleared when the user navigates away from the screen that raised it.
    var hostNotice by remember { mutableStateOf<String?>(null) }
    DisposableEffect(navController) {
        val listener = NavController.OnDestinationChangedListener { _, _, _ -> hostNotice = null }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    DisposableEffect(Unit) {
        onDispose {
            cleanLiveIngressJob.getAndSet(null)?.cancel()
        }
    }

    // Screen breadcrumbs (flight recorder + next-launch app_exit route): the route PATTERN head
    // only — never its arguments, ids or titles. Breadcrumbs dedupes repeats.
    DisposableEffect(navController) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            Breadcrumbs.screenChanged(ScreenRouteName.of(destination))
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose { navController.removeOnDestinationChangedListener(listener) }
    }

    /** One URL-free launch path for every production content-card Live TV ingress in this host. */
    fun dispatchLiveOrElse(
        owner: NavBackStackEntry,
        contentId: String,
        origin: CleanLiveLaunchOrigin,
        onNonLive: () -> Unit,
    ) {
        cleanLiveIngressJob.getAndSet(null)?.cancel()
        if (!com.nuvio.tv.core.iptv.XtreamItemRegistry.isLiveContentId(contentId)) {
            when (val outcome = CleanLiveNonLiveDispatchPolicy.outcome(origin)) {
                // Content-card ingresses hand a non-live id to their native-detail route.
                CleanLiveNonLiveOutcome.Handoff -> onNonLive()
                // Ingresses with no non-live destination (Sports) surface feedback so a tap that
                // can't open a channel is never a silent dead-click.
                is CleanLiveNonLiveOutcome.Feedback -> {
                    val ownerCanPresent =
                        owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            navController.currentBackStackEntry === owner
                    if (ownerCanPresent) {
                        hostNotice = context.getString(cleanLiveFeedbackMessage(outcome.feedback))
                    }
                }
            }
            return
        }

        cleanLiveIngressJob.set(owner.lifecycleScope.launch {
            when (val result = cleanLiveIngressViewModel.launch(contentId, origin)) {
                is CleanLiveIngressResult.Ready -> {
                    val ownerCanNavigate =
                        owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                            navController.currentBackStackEntry === owner
                    if (ownerCanNavigate) {
                        navController.navigate(Screen.CleanLivePlayer.createRoute(result.token)) {
                            launchSingleTop = true
                        }
                    }
                }
                is CleanLiveIngressResult.Rejected -> {
                    val ownerCanPresent = owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) &&
                        navController.currentBackStackEntry === owner
                    if (ownerCanPresent) {
                        val message =
                            cleanLiveFeedbackMessage(CleanLiveIngressFallbackPolicy.feedback(result.reason))
                        hostNotice = context.getString(message)
                    }
                }
            }
        })
    }
    val backgroundTrailerController = LocalBackgroundTrailerController.current
    fun isLeavingFramedHeroTrailer(): Boolean {
        val controller = backgroundTrailerController ?: return false
        return controller.activeRequest?.bounds != null &&
            controller.isRenderingFor(HOME_HERO_TRAILER_OWNER) &&
            !controller.isPinned(HOME_HERO_TRAILER_OWNER)
    }

    fun isStreamToPlayer(from: String, to: String): Boolean {
        return from.startsWith("stream/") && to.startsWith("player/")
    }

    fun isPlayerToStream(from: String, to: String): Boolean {
        return from.startsWith("player/") && to.startsWith("stream/")
    }

    // Sports alert banner action (hold OK): open the game page, play its channel, or open Sports. Only this host
    // collects the one-shot flow, so an action can never run twice.
    val sportsAlertViewModel = androidx.hilt.navigation.compose.hiltViewModel<com.nuvio.tv.ui.screens.settings.SportsAlertsUiViewModel>().host
    LaunchedEffect(navController) {
        sportsAlertViewModel.actions.collect { action ->
            val owner = navController.currentBackStackEntry ?: return@collect
            when (action) {
                is com.nuvio.tv.core.contracts.AlertAction.OpenGame ->
                    navController.navigate(Screen.GameDetail.createRoute(action.gameId)) { launchSingleTop = true }
                com.nuvio.tv.core.contracts.AlertAction.OpenSports ->
                    navController.navigate(Screen.SportsHub.route) { launchSingleTop = true }
                is com.nuvio.tv.core.contracts.AlertAction.Watch ->
                    if (sportsAlertViewModel.publishLineup(action.gameId)) {
                        dispatchLiveOrElse(
                            owner = owner,
                            contentId = action.contentId,
                            origin = CleanLiveLaunchOrigin.SPORTS,
                            onNonLive = {},
                        )
                    } else {
                        // The matched lineup is gone (profile switch): the game page runs its own lookup.
                        navController.navigate(Screen.GameDetail.createRoute(action.gameId)) { launchSingleTop = true }
                    }
            }
        }
    }
    // F5: the programme-reminder card's Watch (mounted app-wide in MainActivity) plays its channel. Only this host
    // collects the one-shot flow, so a Watch can never run twice.
    val programmeReminderViewModel =
        androidx.hilt.navigation.compose.hiltViewModel<com.nuvio.tv.ui.screens.reminders.ProgrammeReminderViewModel>()
    LaunchedEffect(navController) {
        programmeReminderViewModel.watchRequests.collect { contentId ->
            val owner = navController.currentBackStackEntry ?: return@collect
            dispatchLiveOrElse(
                owner = owner,
                contentId = contentId,
                origin = CleanLiveLaunchOrigin.REMINDER,
                onNonLive = {},
            )
        }
    }
    fun openPartyMedia(media: PartyMedia) {
        if (navController.currentDestination?.route?.startsWith("player/") == true) navController.popBackStack()
        navController.navigate(
            Screen.Stream.createRoute(
                videoId = media.videoId ?: media.metaId,
                contentType = media.type,
                title = media.title,
                poster = media.poster,
                backdrop = media.background,
                logo = media.logo,
                season = media.season,
                episode = media.episode,
                episodeName = media.episodeTitle,
                contentId = media.metaId,
                contentName = media.title,
                manualSelection = true
            )
        )
    }

    // DR-40: a playlist was saved or paired: open the IPTV hub (it selects that playlist's Live TV tab).
    val hubLanding by com.nuvio.tv.core.iptv.HubLanding.pending.collectAsStateWithLifecycle()
    LaunchedEffect(hubLanding) {
        if (hubLanding == null) return@LaunchedEffect
        val current = navController.currentBackStackEntry?.destination?.route
        val hubInStack = runCatching { navController.getBackStackEntry(Screen.XtreamHub.route) }.isSuccess
        when (val plan = com.nuvio.tv.core.iptv.HubLandingNavPolicy.plan(
            currentRoute = current,
            hubInStack = hubInStack,
            hubRoute = Screen.XtreamHub.route,
            popRoutes = setOf(
                Screen.Settings.route,
                Screen.IptvSettings.route + "?add={add}",
                Screen.IptvPairing.route,
                Screen.IptvSetupCode.route,
            ),
        )) {
            com.nuvio.tv.core.iptv.HubLandingNavPolicy.Plan.ReturnToHub ->
                navController.popBackStack(Screen.XtreamHub.route, inclusive = false)
            is com.nuvio.tv.core.iptv.HubLandingNavPolicy.Plan.NavigateAndPop ->
                navController.navigate(Screen.XtreamHub.route) {
                    launchSingleTop = true
                    popUpTo(plan.route) { inclusive = true }
                }
            com.nuvio.tv.core.iptv.HubLandingNavPolicy.Plan.NavigateOnly ->
                navController.navigate(Screen.XtreamHub.route) { launchSingleTop = true }
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination,
        enterTransition = {
            val from = initialState.destination.route.orEmpty()
            val to = targetState.destination.route.orEmpty()
            val isAutoPlayNav = targetState.arguments
                ?.getString("autoPlayNav")
                ?.toBooleanStrictOrNull() == true
            if (isStreamToPlayer(from, to) && isAutoPlayNav) {
                EnterTransition.None
            } else {
                fadeIn(animationSpec = tween(NuvioMotion.tokens.durations.medium))
            }
        },
        exitTransition = {
            val from = initialState.destination.route.orEmpty()
            val to = targetState.destination.route.orEmpty()
            val isAutoPlayNav = targetState.arguments
                ?.getString("autoPlayNav")
                ?.toBooleanStrictOrNull() == true
            if (isStreamToPlayer(from, to) && isAutoPlayNav) {
                ExitTransition.None
            } else if (isLeavingFramedHeroTrailer()) {
                fadeOut(animationSpec = tween(NuvioMotion.tokens.durations.medium), targetAlpha = 1f)
            } else {
                fadeOut(animationSpec = tween(NuvioMotion.tokens.durations.medium))
            }
        },
        popEnterTransition = {
            val from = initialState.destination.route.orEmpty()
            val to = targetState.destination.route.orEmpty()
            val isAutoPlayNav = initialState.arguments
                ?.getString("autoPlayNav")
                ?.toBooleanStrictOrNull() == true
            if (isPlayerToStream(from, to) && isAutoPlayNav) {
                EnterTransition.None
            } else {
                fadeIn(animationSpec = tween(NuvioMotion.tokens.durations.medium))
            }
        },
        popExitTransition = {
            val from = initialState.destination.route.orEmpty()
            val to = targetState.destination.route.orEmpty()
            val isAutoPlayNav = initialState.arguments
                ?.getString("autoPlayNav")
                ?.toBooleanStrictOrNull() == true
            if (isPlayerToStream(from, to) && isAutoPlayNav) {
                ExitTransition.None
            } else {
                fadeOut(animationSpec = tween(NuvioMotion.tokens.durations.medium))
            }
        }
    ) {
        composable(Screen.ExperienceModeSelection.route) {
            ExperienceModeSelectionScreen(
                onContinue = { mode ->
                    val destination = if (mode == ExperienceMode.ESSENTIAL) {
                        Screen.Home.route
                    } else {
                        Screen.LayoutSelection.route
                    }
                    navController.navigate(destination) {
                        popUpTo(Screen.ExperienceModeSelection.route) { inclusive = true }
                    }
                }
            )
        }

        composable(Screen.LayoutSelection.route) {
            LayoutSelectionScreen(
                onContinue = {
                    navController.navigate(Screen.Home.route) {
                        popUpTo(Screen.LayoutSelection.route) { inclusive = true }
                    }
                }
            )
        }

        rootComposable(Screen.Home.route) { homeBackStackEntry ->
            fun createContinueWatchingRoute(
                item: ContinueWatchingItem,
                manualSelection: Boolean = false,
                startFromBeginning: Boolean = false
            ): String {
                return when (item) {
                    is ContinueWatchingItem.InProgress -> Screen.Stream.createRoute(
                        videoId = item.progress.videoId,
                        contentType = item.progress.contentType,
                        title = item.progress.name,
                        poster = item.progress.poster,
                        backdrop = item.progress.backdrop,
                        logo = item.progress.logo,
                        season = item.progress.season,
                        episode = item.progress.episode,
                        episodeName = item.progress.episodeTitle,
                        genres = null,
                        year = null,
                        contentId = item.progress.contentId,
                        contentName = item.progress.name,
                        runtime = null,
                        manualSelection = manualSelection,
                        returnToDetailOnBack = item.progress.contentType.equals("series", ignoreCase = true),
                        returnToHomeOnBack = true,
                        startFromBeginning = startFromBeginning,
                        contentLanguage = item.contentLanguage
                    )
                    is ContinueWatchingItem.NextUp -> Screen.Stream.createRoute(
                        videoId = item.info.videoId,
                        contentType = item.info.contentType,
                        title = item.info.name,
                        poster = item.info.poster,
                        backdrop = item.info.backdrop,
                        logo = item.info.logo,
                        season = item.info.season,
                        episode = item.info.episode,
                        episodeName = item.info.episodeTitle,
                        genres = null,
                        year = null,
                        contentId = item.info.contentId,
                        contentName = item.info.name,
                        runtime = null,
                        manualSelection = manualSelection,
                        returnToDetailOnBack = item.info.contentType.equals("series", ignoreCase = true),
                        returnToHomeOnBack = true,
                        startFromBeginning = startFromBeginning,
                        contentLanguage = item.info.contentLanguage
                    )
                }
            }

            HomeScreen(
                onNavigateToCalendar = {
                    navController.navigate(Screen.Calendar.route) { launchSingleTop = true }
                },
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    val heroBackdrop = HeroBackdropState.consumeAndClear()
                    navController.navigate(
                        Screen.Detail.createRoute(
                            itemId = itemId,
                            itemType = itemType,
                            addonBaseUrl = addonBaseUrl,
                            heroBackdropUrl = heroBackdrop
                        )
                    )
                },
                onContinueWatchingDetails = { item ->
                    val episode = (item as? ContinueWatchingItem.NextUp)?.info
                    navController.navigate(
                        Screen.Detail.createRoute(
                            itemId = item.contentId(),
                            itemType = item.contentType(),
                            heroBackdropUrl = HeroBackdropState.consumeAndClear(),
                            entryEpisodeFocus = episode?.let { DetailEntryEpisodeFocus(it.videoId, it.season, it.episode) }
                        )
                    )
                },
                onContinueWatchingClick = onContinueWatchingClick@{ item ->
                    if (!playbackAvailability.canStream(item)) {
                        Toast.makeText(context, R.string.playback_unavailable_message, Toast.LENGTH_SHORT).show()
                        return@onContinueWatchingClick
                    }
                    navController.navigate(createContinueWatchingRoute(item))
                },
                onContinueWatchingStartFromBeginning = onContinueWatchingStartFromBeginning@{ item ->
                    if (!playbackAvailability.canStream(item)) {
                        Toast.makeText(context, R.string.playback_unavailable_message, Toast.LENGTH_SHORT).show()
                        return@onContinueWatchingStartFromBeginning
                    }
                    navController.navigate(
                        createContinueWatchingRoute(item, startFromBeginning = true)
                    )
                },
                onContinueWatchingPlayManually = onContinueWatchingPlayManually@{ item ->
                    if (!playbackAvailability.canStream(item)) {
                        Toast.makeText(context, R.string.playback_unavailable_message, Toast.LENGTH_SHORT).show()
                        return@onContinueWatchingPlayManually
                    }
                    navController.navigate(
                        createContinueWatchingRoute(item, manualSelection = true)
                    )
                },
                onNavigateToCatalogSeeAll = { catalogId, addonId, type ->
                    navController.navigate(Screen.CatalogSeeAll.createRoute(catalogId, addonId, type))
                },
                onNavigateToFolderDetail = { collectionId, folderId ->
                    navController.navigate(Screen.FolderDetail.createRoute(collectionId, folderId))
                },
                onNavigateToCollectionDetail = { collectionId ->
                    navController.navigate(Screen.CollectionDetail.createRoute(collectionId))
                },
                // Recent Channels row: the same clean-live launch the Library uses for a favourite channel.
                onPlayLiveChannel = { contentId ->
                    dispatchLiveOrElse(
                        owner = homeBackStackEntry,
                        contentId = contentId,
                        origin = CleanLiveLaunchOrigin.HOME,
                        onNonLive = {},
                    )
                }
            )
        }

        composable(
            route = Screen.Detail.route,
            arguments = listOf(
                navArgument("itemId") { type = NavType.StringType },
                navArgument("itemType") { type = NavType.StringType },
                navArgument("addonBaseUrl") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnFocusSeason") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnFocusEpisode") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnFocusAllowSeasonAdvance") {
                    type = NavType.BoolType
                    defaultValue = true
                },
                navArgument("returnToHomeOnBack") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("heroBackdropUrl") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("entryVideoId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("entrySeason") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("entryEpisode") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("playOnLoad") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("manualSelection") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                }
            )
        ) { backStackEntry ->
            val detailArgs = backStackEntry.arguments
            if (ServerCatalog.isCollection(detailArgs?.getString("itemId"), detailArgs?.getString("itemType"))) {
                ServerCatalogDestination(navController, backStackEntry)
                return@composable
            }
            val savedState = backStackEntry.savedStateHandle
            val returnToHomeOnBack = detailArgs
                ?.getString("returnToHomeOnBack")
                ?.toBooleanStrictOrNull() == true
            val returnFocusSeason by savedState.getStateFlow(
                "returnFocusSeason", detailArgs?.getString("returnFocusSeason")?.toIntOrNull()
            ).collectAsState()
            val returnFocusEpisode by savedState.getStateFlow(
                "returnFocusEpisode", detailArgs?.getString("returnFocusEpisode")?.toIntOrNull()
            ).collectAsState()
            val returnFocusAllowSeasonAdvance by savedState.getStateFlow(
                "returnFocusAllowSeasonAdvance",
                detailArgs?.getBoolean("returnFocusAllowSeasonAdvance", true) ?: true
            ).collectAsState()
            val heroRestoreToken by savedState.getStateFlow(
                "heroRestoreToken", 0
            ).collectAsState()
            val heroBackdropUrl = detailArgs?.getString("heroBackdropUrl")?.takeIf { it.isNotBlank() }
            val playOnLoad = detailArgs?.getString("playOnLoad")?.toBooleanStrictOrNull() == true
            val manualSelection = detailArgs?.getString("manualSelection")?.toBooleanStrictOrNull() == true
            val entryEpisodeFocus = DetailEntryEpisodeFocus.fromRouteArgs(
                videoId = detailArgs?.getString("entryVideoId"),
                season = detailArgs?.getString("entrySeason"),
                episode = detailArgs?.getString("entryEpisode")
            )
            DetailChildHost(parentNavController = navController) { childNav ->
            MetaDetailsScreen(
                entryEpisodeFocus = entryEpisodeFocus,
                returnFocusSeason = returnFocusSeason,
                returnFocusEpisode = returnFocusEpisode,
                returnFocusAllowSeasonAdvance = returnFocusAllowSeasonAdvance,
                heroRestoreToken = heroRestoreToken,
                heroBackdropUrl = heroBackdropUrl,
                playOnLoad = playOnLoad,
                playOnLoadManually = manualSelection,
                onReturnFocusConsumed = {
                    savedState["returnFocusSeason"] = null
                    savedState["returnFocusEpisode"] = null
                    savedState["returnFocusAllowSeasonAdvance"] = true
                },
                onBackPress = {
                    if (returnToHomeOnBack) {
                        val popped = navController.popBackStack(Screen.Home.route, inclusive = false)
                        if (!popped) {
                            navController.navigate(Screen.Home.route) {
                                launchSingleTop = true
                            }
                        }
                    } else {
                        navController.popBackStack()
                    }
                },
                onNavigateToCastDetail = { personId, personName, preferCrew ->
                    childNav.navigate(Screen.CastDetail.createRoute(personId, personName, preferCrew))
                },
                onNavigateToTmdbEntityBrowse = { entityKind, entityId, entityName, sourceType ->
                    childNav.navigate(
                        Screen.TmdbEntityBrowse.createRoute(
                            entityKind = entityKind,
                            entityId = entityId,
                            entityName = entityName,
                            sourceType = sourceType
                        )
                    )
                },
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    childNav.navigateNestedDetail(itemId, itemType, addonBaseUrl)
                },
                onPlayClick = { videoId, contentType, contentId, title, poster, backdrop, logo, season, episode, episodeName, genres, year, runtime, contentLanguage ->
                    navController.navigate(
                        Screen.Stream.createRoute(
                            videoId = videoId,
                            contentType = contentType,
                            title = title,
                            poster = poster,
                            backdrop = backdrop,
                            logo = logo,
                            season = season,
                            episode = episode,
                            episodeName = episodeName,
                            genres = genres,
                            year = year,
                            contentId = contentId,
                            contentName = title,
                            runtime = runtime,
                            returnToDetailOnBack = contentType.equals("series", ignoreCase = true),
                            contentLanguage = contentLanguage
                        )
                    )
                },
                onPlayManuallyClick = { videoId, contentType, contentId, title, poster, backdrop, logo, season, episode, episodeName, genres, year, runtime, contentLanguage ->
                    navController.navigate(
                        Screen.Stream.createRoute(
                            videoId = videoId,
                            contentType = contentType,
                            title = title,
                            poster = poster,
                            backdrop = backdrop,
                            logo = logo,
                            season = season,
                            episode = episode,
                            episodeName = episodeName,
                            genres = genres,
                            year = year,
                            contentId = contentId,
                            contentName = title,
                            runtime = runtime,
                            manualSelection = true,
                            returnToDetailOnBack = contentType.equals("series", ignoreCase = true),
                            contentLanguage = contentLanguage
                        )
                    )
                },
                onPlayStartFromBeginningClick = { videoId, contentType, contentId, title, poster, backdrop, logo, season, episode, episodeName, genres, year, runtime, contentLanguage ->
                    navController.navigate(
                        Screen.Stream.createRoute(
                            videoId = videoId,
                            contentType = contentType,
                            title = title,
                            poster = poster,
                            backdrop = backdrop,
                            logo = logo,
                            season = season,
                            episode = episode,
                            episodeName = episodeName,
                            genres = genres,
                            year = year,
                            contentId = contentId,
                            contentName = title,
                            runtime = runtime,
                            startFromBeginning = true,
                            returnToDetailOnBack = contentType.equals("series", ignoreCase = true),
                            contentLanguage = contentLanguage
                        )
                    )
                }
            )
            }
        }

        composable(
            route = Screen.Stream.route,
            arguments = listOf(
                navArgument("videoId") { type = NavType.StringType },
                navArgument("contentType") { type = NavType.StringType },
                navArgument("title") {
                    type = NavType.StringType
                    nullable = true
                },
                navArgument("poster") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("backdrop") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("logo") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("season") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("episode") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("episodeName") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("genres") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("year") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentName") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("runtime") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("manualSelection") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("returnToDetailOnBack") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("returnToHomeOnBack") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("startFromBeginning") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("contentLanguage") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("profileId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            val streamArgs = backStackEntry.arguments
            val streamSavedState = backStackEntry.savedStateHandle
            val restoreSourceSelection by streamSavedState.getStateFlow(
                SOURCE_SELECTION_RESTORE_STATE_KEY, false
            ).collectAsState()
            val returnToDetailOnBack = streamArgs
                ?.getString("returnToDetailOnBack")
                ?.toBooleanStrictOrNull() == true
            val returnToHomeOnBack = streamArgs
                ?.getString("returnToHomeOnBack")
                ?.toBooleanStrictOrNull() == true
            val startFromBeginning = streamArgs
                ?.getString("startFromBeginning")
                ?.toBooleanStrictOrNull() == true
            StreamScreen(
                startFromBeginning = startFromBeginning,
                restoreSourceSelection = restoreSourceSelection,
                onSourceSelectionRestoreHandled = {
                    streamSavedState[SOURCE_SELECTION_RESTORE_STATE_KEY] = false
                },
                onBackPress = {
                    val streamContentType = streamArgs?.getString("contentType").orEmpty()
                    val streamContentId = streamArgs?.getString("contentId").orEmpty()
                    val season = streamArgs?.getString("season")?.toIntOrNull()
                    val episode = streamArgs?.getString("episode")?.toIntOrNull()
                    if (streamContentType.equals("series", ignoreCase = true) && streamContentId.isNotBlank()) {
                        val detailEntry = runCatching { navController.getBackStackEntry(Screen.Detail.route) }.getOrNull()
                        if (detailEntry != null) {
                            detailEntry.savedStateHandle["returnFocusSeason"] = season
                            detailEntry.savedStateHandle["returnFocusEpisode"] = episode
                            detailEntry.savedStateHandle["returnFocusAllowSeasonAdvance"] = false
                            navController.popBackStack(Screen.Detail.route, inclusive = false)
                        } else {
                            navController.navigate(
                                Screen.Detail.createRoute(
                                    itemId = streamContentId,
                                    itemType = streamContentType,
                                    addonBaseUrl = null,
                                    returnFocusSeason = season,
                                    returnFocusEpisode = episode,
                                    returnFocusAllowSeasonAdvance = false,
                                    returnToHomeOnBack = returnToHomeOnBack,
                                    heroBackdropUrl = streamArgs?.getString("backdrop")
                                )
                            ) {
                                popUpTo(Screen.Stream.route) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    } else {
                        navController.popBackStack()
                    }
                },
                onStreamSelected = { playbackInfo ->
                    val streamUrl = playbackInfo.url
                        ?: if (playbackInfo.isTorrent) "torrent://${playbackInfo.infoHash}" else null
                    streamUrl?.let { url ->
                        navController.navigate(
                            Screen.Player.createRoute(
                                streamUrl = url,
                                title = playbackInfo.title,
                                streamName = playbackInfo.streamName,
                                year = playbackInfo.year,
                                headers = playbackInfo.headers,
                                contentId = playbackInfo.contentId,
                                contentType = playbackInfo.contentType,
                                contentName = playbackInfo.contentName,
                                poster = playbackInfo.poster,
                                backdrop = playbackInfo.backdrop,
                                logo = playbackInfo.logo,
                                videoId = playbackInfo.videoId,
                                season = playbackInfo.season,
                                episode = playbackInfo.episode,
                                episodeTitle = playbackInfo.episodeTitle,
                                bingeGroup = playbackInfo.bingeGroup,
                                autoPlayNav = false,
                                returnToDetailOnBack = returnToDetailOnBack,
                                returnToHomeOnBack = returnToHomeOnBack,
                                filename = playbackInfo.filename,
                                videoHash = playbackInfo.videoHash,
                                videoSize = playbackInfo.videoSize,
                                startFromBeginning = startFromBeginning,
                                addonName = playbackInfo.addonName,
                                addonLogo = playbackInfo.addonLogo,
                                streamDescription = playbackInfo.streamDescription,
                                infoHash = playbackInfo.infoHash,
                                fileIdx = playbackInfo.fileIdx,
                                sources = playbackInfo.sources,
                                contentLanguage = playbackInfo.contentLanguage,
                                audioDelayMs = playbackInfo.audioDelayMs,
                                audioDelayLanguage = playbackInfo.audioDelayLanguage,
                                clearKeys = playbackInfo.clearKeys,
                                streamType = playbackInfo.streamType
                            )
                        )
                    }
                },
                onAutoPlayResolved = { playbackInfo ->
                    val autoPlayUrl = playbackInfo.url
                        ?: if (playbackInfo.isTorrent) "torrent://${playbackInfo.infoHash}" else null
                    autoPlayUrl?.let { url ->
                        navController.navigate(
                            Screen.Player.createRoute(
                                streamUrl = url,
                                title = playbackInfo.title,
                                streamName = playbackInfo.streamName,
                                year = playbackInfo.year,
                                headers = playbackInfo.headers,
                                contentId = playbackInfo.contentId,
                                contentType = playbackInfo.contentType,
                                contentName = playbackInfo.contentName,
                                poster = playbackInfo.poster,
                                backdrop = playbackInfo.backdrop,
                                logo = playbackInfo.logo,
                                videoId = playbackInfo.videoId,
                                season = playbackInfo.season,
                                episode = playbackInfo.episode,
                                episodeTitle = playbackInfo.episodeTitle,
                                bingeGroup = playbackInfo.bingeGroup,
                                autoPlayNav = true,
                                returnToDetailOnBack = returnToDetailOnBack,
                                returnToHomeOnBack = returnToHomeOnBack,
                                filename = playbackInfo.filename,
                                videoHash = playbackInfo.videoHash,
                                videoSize = playbackInfo.videoSize,
                                startFromBeginning = startFromBeginning,
                                addonName = playbackInfo.addonName,
                                addonLogo = playbackInfo.addonLogo,
                                streamDescription = playbackInfo.streamDescription,
                                infoHash = playbackInfo.infoHash,
                                fileIdx = playbackInfo.fileIdx,
                                sources = playbackInfo.sources,
                                contentLanguage = playbackInfo.contentLanguage,
                                audioDelayMs = playbackInfo.audioDelayMs,
                                audioDelayLanguage = playbackInfo.audioDelayLanguage,
                                clearKeys = playbackInfo.clearKeys,
                                fromLinkCache = playbackInfo.fromLinkCache,
                                streamType = playbackInfo.streamType
                            )
                        ) {
                            popUpTo(Screen.Stream.route) { inclusive = true }
                        }
                    }
                }
            )
        }

        composable(
            route = Screen.CleanLivePlayer.route,
            arguments = listOf(
                navArgument(Screen.CleanLivePlayer.LAUNCH_TOKEN_ARGUMENT) {
                    type = NavType.StringType
                },
            ),
        ) { backStackEntry ->
            CleanLivePlayerRoute(
                routeToken = backStackEntry.arguments
                    ?.getString(Screen.CleanLivePlayer.LAUNCH_TOKEN_ARGUMENT),
                onReleasedExit = {
                    if (navController.currentBackStackEntry == backStackEntry) {
                        navController.popBackStack()
                    }
                },
                // S1b: the game this channel is showing. The player is released first (as for Multiview), so Back from the
                // game page returns to where the player was opened from; the page's Play opens the channel again.
                onOpenGame = { gameId ->
                    if (navController.currentBackStackEntry == backStackEntry) {
                        navController.popBackStack()
                        navController.navigate(Screen.GameDetail.createRoute(gameId)) { launchSingleTop = true }
                    }
                },
                // Hand the playing channel on to Multiview: this player is gone first, so Back from Multiview
                // returns to where the player was opened from.
                onOpenMultiview = { contentId ->
                    if (navController.currentBackStackEntry == backStackEntry) {
                        navController.popBackStack()
                        // A channel that is not a playlist channel has no tile to become: the player just closes.
                        if (com.nuvio.tv.core.iptv.XtreamItemRegistry.isLiveContentId(contentId)) {
                            navController.navigate(Screen.Multiview.createRoute(contentId))
                        }
                    }
                },
                viewModel = androidx.hilt.navigation.compose.hiltViewModel<CleanLivePlayerViewModel>(
                    backStackEntry,
                ),
            )
        }

        composable(
            route = Screen.Player.route,
            arguments = listOf(
                navArgument("streamUrl") { type = NavType.StringType },
                navArgument("title") {
                    type = NavType.StringType
                    nullable = true
                },
                navArgument("streamName") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("year") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("headers") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentType") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentName") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("poster") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("backdrop") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("logo") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("videoId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("season") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("episode") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("episodeTitle") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("bingeGroup") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("autoPlayNav") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("fromLinkCache") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("streamType") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("returnToDetailOnBack") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("returnToHomeOnBack") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("filename") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("videoHash") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("videoSize") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("startFromBeginning") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = "false"
                },
                navArgument("addonName") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("addonLogo") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("streamDescription") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("contentLanguage") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("launchStartedAtMs") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                // Catch-up replay: a recording wearing a live channel's id (see Screen.Player).
                navArgument("isCatchUp") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("catchUpStartMs") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("catchUpEndMs") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("cloudSessionToken") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("profileId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("audioDelayMs") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("audioDelayLanguage") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
                navArgument("clearKeys") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) { backStackEntry ->
            // Shared live-exit valve used by every player-exit callback (back, error, ended).
            // Returns true when this was a LIVE channel and we routed back to the IPTV guide;
            // callers must early-return when true so the VOD/series logic is skipped. Uses the
            // built-in Detail pattern (pop-by-route, then navigate-fallback for live launched
            // from Library/Search) — idempotent, so the player's double BACK-dispatch never
            // overshoots to Home/launcher and the retained hub VM keeps its selected category.
            fun returnToLiveGuideOrPop(): Boolean {
                val isLive = backStackEntry.arguments
                    ?.getString("contentType").equals("live", ignoreCase = true)
                if (!isLive) return false
                // Prefer whichever live surface launched us: the Sports hub if it's on the
                // stack (its match overlay started playback), else the IPTV guide.
                val popped = navController.popBackStack(Screen.SportsHub.route, inclusive = false) ||
                    navController.popBackStack(Screen.XtreamHub.route, inclusive = false)
                if (!popped) {
                    navController.navigate(Screen.XtreamHub.route) { launchSingleTop = true }
                }
                return true
            }
            fun popBackToStream(): Boolean {
                val autoPlayNavigation = backStackEntry.arguments
                    ?.getString("autoPlayNav")
                    ?.toBooleanStrictOrNull() == true
                val restoreEntry = navController.previousBackStackEntry?.takeIf { previousEntry ->
                    shouldArmSourceSelectionRestore(
                        autoPlayNavigation = autoPlayNavigation,
                        previousRoute = previousEntry.destination.route
                    )
                }
                val returnedToStream = navController.popBackStack(Screen.Stream.route, inclusive = false)
                if (returnedToStream && restoreEntry != null) {
                    restoreEntry.savedStateHandle[SOURCE_SELECTION_RESTORE_STATE_KEY] = true
                }
                return returnedToStream
            }

            fun navigateFromPostPlay(
                recommendation: PostPlayRecommendation,
                playOnLoad: Boolean,
                manualSelection: Boolean = false
            ) {
                val returnToHomeOnBack = backStackEntry.arguments
                    ?.getString("returnToHomeOnBack")
                    ?.toBooleanStrictOrNull() == true
                val playbackRootRoute = postPlayRecommendationPopUpRoute(
                    navController.previousBackStackEntry?.destination?.route
                )
                navController.navigate(
                    Screen.Detail.createRoute(
                        itemId = recommendation.id,
                        itemType = recommendation.contentType,
                        addonBaseUrl = recommendation.sourceAddonBaseUrl,
                        returnToHomeOnBack = returnToHomeOnBack,
                        heroBackdropUrl = recommendation.backdrop,
                        playOnLoad = playOnLoad,
                        manualSelection = manualSelection
                    )
                ) {
                    popUpTo(playbackRootRoute) { inclusive = true }
                }
            }

            PlayerScreen(
                onBackPress = onBack@{ currentVideoId, currentSeason, currentEpisode, autoPlayEnabled, playbackCompleted ->
                    if (returnToLiveGuideOrPop()) return@onBack
                    val args = backStackEntry.arguments
                    val initialSeason = args?.getString("season")?.toIntOrNull()
                    val initialEpisode = args?.getString("episode")?.toIntOrNull()
                    val episodeChangedInPlace = (currentSeason != null || currentEpisode != null) &&
                        (currentSeason != initialSeason || currentEpisode != initialEpisode)
                    val returnToDetailOnBack = args?.getString("returnToDetailOnBack")
                        ?.toBooleanStrictOrNull() == true
                    val returnToHomeOnBack = args?.getString("returnToHomeOnBack")
                        ?.toBooleanStrictOrNull() == true
                    val contentType = args?.getString("contentType").orEmpty()
                    val contentId = args?.getString("contentId").orEmpty()
                    val focusSeason = currentSeason ?: initialSeason
                    val focusEpisode = currentEpisode ?: initialEpisode
                    fun returnToDetail() {
                        val detailEntry = navController.currentBackStack.value
                            .lastOrNull {
                                val itemId = it.arguments?.getString("itemId").orEmpty()
                                val itemType = it.arguments?.getString("itemType").orEmpty()
                                it.destination.route?.startsWith("detail/") == true &&
                                    itemId == contentId &&
                                    (itemType.isBlank() || contentType.isBlank() || itemType.equals(contentType, ignoreCase = true))
                            }
                        if (detailEntry != null) {
                            detailEntry.savedStateHandle["returnFocusSeason"] = focusSeason
                            detailEntry.savedStateHandle["returnFocusEpisode"] = focusEpisode
                            detailEntry.savedStateHandle["returnFocusAllowSeasonAdvance"] = playbackCompleted
                            navController.popBackStack(Screen.Detail.route, inclusive = false)
                        } else {
                            navController.navigate(
                                Screen.Detail.createRoute(
                                    itemId = contentId,
                                    itemType = contentType,
                                    addonBaseUrl = null,
                                    returnFocusSeason = focusSeason,
                                    returnFocusEpisode = focusEpisode,
                                    returnFocusAllowSeasonAdvance = playbackCompleted,
                                    returnToHomeOnBack = returnToHomeOnBack,
                                    heroBackdropUrl = args?.getString("backdrop")
                                )
                            ) {
                                popUpTo(Screen.Player.route) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    }

                    when {
                        playbackCompleted && contentId.isNotBlank() -> {
                            returnToDetail()
                        }
                        episodeChangedInPlace && autoPlayEnabled -> {
                            // autoplay moved to next episode — skip Stream, go to detail
                            if (returnToDetailOnBack && contentType.equals("series", ignoreCase = true) && contentId.isNotBlank()) {
                                returnToDetail()
                            } else if (
                                navController.previousBackStackEntry?.destination?.route
                                    ?.startsWith("stream/") == true
                            ) {
                                // Binge group reuse keeps the first episode's manual Stream screen
                                // below the player; drop it like the autoplay path does
                                navController.popBackStack(Screen.Stream.route, inclusive = true)
                                navController.currentBackStackEntry
                                    ?.takeIf { it.destination.route?.startsWith("detail/") == true }
                                    ?.savedStateHandle
                                    ?.let { state ->
                                        state["returnFocusSeason"] = focusSeason
                                        state["returnFocusEpisode"] = focusEpisode
                                        state["returnFocusAllowSeasonAdvance"] = playbackCompleted
                                    }
                            } else {
                                navController.popBackStack()
                            }
                        }
                        playerBackOpensCurrentEpisodeStreams(episodeChangedInPlace, autoPlayEnabled) -> {
                            // manual stream switch to next episode — go to Stream of current episode
                            val videoId = currentVideoId ?: args?.getString("videoId").orEmpty()
                            if (videoId.isNotBlank() && contentType.isNotBlank()) {
                                navController.navigate(
                                    Screen.Stream.createRoute(
                                        videoId = videoId,
                                        contentType = contentType,
                                        title = args?.getString("title").orEmpty(),
                                        poster = args?.getString("poster"),
                                        backdrop = args?.getString("backdrop"),
                                        logo = args?.getString("logo"),
                                        season = focusSeason,
                                        episode = focusEpisode,
                                        year = args?.getString("year"),
                                        contentId = contentId.takeIf { it.isNotBlank() },
                                        contentName = args?.getString("contentName"),
                                        manualSelection = true,
                                        returnToDetailOnBack = returnToDetailOnBack,
                                        returnToHomeOnBack = returnToHomeOnBack,
                                        profileId = args?.getString("profileId")?.toIntOrNull()
                                    )
                                ) {
                                    popUpTo(Screen.Stream.route) { inclusive = true }
                                    launchSingleTop = true
                                }
                            } else {
                                navController.popBackStack()
                            }
                        }
                        else -> {
                            val returnedToStream = popBackToStream()
                            if (!returnedToStream) {
                                if (returnToDetailOnBack && contentType.equals("series", ignoreCase = true) && contentId.isNotBlank()) {
                                    returnToDetail()
                                } else {
                                    navController.popBackStack()
                                }
                            }
                        }
                    }
                },
                onOpenPartyMedia = ::openPartyMedia,
                onPlayRecommendation = { recommendation, manualSelection ->
                    navigateFromPostPlay(
                        recommendation = recommendation,
                        playOnLoad = true,
                        manualSelection = manualSelection
                    )
                },
                onOpenRecommendationDetails = { recommendation ->
                    navigateFromPostPlay(
                        recommendation = recommendation,
                        playOnLoad = false
                    )
                },
                onPlaybackEnded = onEnded@{ nextVideoId, nextSeason, nextEpisode, exitReason ->
                    if (returnToLiveGuideOrPop()) return@onEnded
                    val args = backStackEntry.arguments
                    val contentType = args?.getString("contentType").orEmpty()
                    val contentId = args?.getString("contentId").orEmpty()
                    val returnToDetailOnBack = args?.getString("returnToDetailOnBack")
                        ?.toBooleanStrictOrNull() == true
                    val returnToHomeOnBack = args?.getString("returnToHomeOnBack")
                        ?.toBooleanStrictOrNull() == true
                    if (nextVideoId != null && nextSeason != null && nextEpisode != null) {
                        val route = Screen.Stream.createRoute(
                            videoId = nextVideoId,
                            contentType = contentType,
                            title = args?.getString("title").orEmpty(),
                            poster = args?.getString("poster"),
                            backdrop = args?.getString("backdrop"),
                            logo = args?.getString("logo"),
                            season = nextSeason,
                            episode = nextEpisode,
                            episodeName = null,
                            genres = null,
                            year = args?.getString("year"),
                            contentId = contentId.takeIf { it.isNotBlank() },
                            contentName = args?.getString("contentName"),
                            runtime = null,
                            returnToDetailOnBack = returnToDetailOnBack,
                            returnToHomeOnBack = returnToHomeOnBack,
                            profileId = args?.getString("profileId")?.toIntOrNull()
                        )
                        navController.navigate(route) {
                            popUpTo(Screen.Player.route) { inclusive = true }
                        }
                    } else {
                        if (exitReason == PlayerExitReason.StillWatchingPrompt) {
                            val detailEntry = navController.currentBackStack.value
                                .lastOrNull { it.destination.route?.startsWith("detail/") == true }
                            if (detailEntry != null) {
                                detailEntry.savedStateHandle["returnFocusSeason"] = null
                                detailEntry.savedStateHandle["returnFocusEpisode"] = null
                                detailEntry.savedStateHandle["returnFocusAllowSeasonAdvance"] = true
                                val token = (detailEntry.savedStateHandle.get<Int>("heroRestoreToken") ?: 0) + 1
                                detailEntry.savedStateHandle["heroRestoreToken"] = token
                                navController.popBackStack(Screen.Detail.route, inclusive = false)
                            } else {
                                val contentId = args?.getString("contentId").orEmpty()
                                val contentType = args?.getString("contentType").orEmpty()
                                val returnToHomeOnBack = args?.getString("returnToHomeOnBack")
                                    ?.toBooleanStrictOrNull() == true
                                if (contentId.isNotBlank()) {
                                    navController.navigate(
                                        Screen.Detail.createRoute(
                                            itemId = contentId,
                                            itemType = contentType,
                                            addonBaseUrl = null,
                                            returnToHomeOnBack = returnToHomeOnBack,
                                            heroBackdropUrl = args?.getString("backdrop")
                                        )
                                    ) {
                                        popUpTo(Screen.Player.route) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                } else {
                                    val poppedToStream = navController.popBackStack(Screen.Stream.route, inclusive = true)
                                    if (!poppedToStream) {
                                        navController.popBackStack()
                                    }
                                }
                            }
                        } else {
                            val contentId = args?.getString("contentId").orEmpty()
                            val contentType = args?.getString("contentType").orEmpty()
                            val returnToHomeOnBack = args?.getString("returnToHomeOnBack")
                                ?.toBooleanStrictOrNull() == true
                            val focusSeason = args?.getString("season")?.toIntOrNull()
                            val focusEpisode = args?.getString("episode")?.toIntOrNull()
                            if (contentId.isNotBlank()) {
                                val detailEntry = navController.currentBackStack.value
                                    .lastOrNull {
                                        val itemId = it.arguments?.getString("itemId").orEmpty()
                                        val itemType = it.arguments?.getString("itemType").orEmpty()
                                        it.destination.route?.startsWith("detail/") == true &&
                                            itemId == contentId &&
                                            (itemType.isBlank() || contentType.isBlank() || itemType.equals(contentType, ignoreCase = true))
                                    }
                                if (detailEntry != null) {
                                    detailEntry.savedStateHandle["returnFocusSeason"] = focusSeason
                                    detailEntry.savedStateHandle["returnFocusEpisode"] = focusEpisode
                                    detailEntry.savedStateHandle["returnFocusAllowSeasonAdvance"] = true
                                    navController.popBackStack(Screen.Detail.route, inclusive = false)
                                } else {
                                    navController.navigate(
                                        Screen.Detail.createRoute(
                                            itemId = contentId,
                                            itemType = contentType,
                                            addonBaseUrl = null,
                                            returnFocusSeason = focusSeason,
                                            returnFocusEpisode = focusEpisode,
                                            returnToHomeOnBack = returnToHomeOnBack,
                                            heroBackdropUrl = args?.getString("backdrop")
                                        )
                                    ) {
                                        popUpTo(Screen.Player.route) { inclusive = true }
                                        launchSingleTop = true
                                    }
                                }
                            } else {
                                val poppedToStream = navController.popBackStack(Screen.Stream.route, inclusive = true)
                                if (!poppedToStream) {
                                    navController.popBackStack()
                                }
                            }
                        }
                    }
                },
                onPlaybackErrorBack = onErrBack@{
                    // Error overlay → BACK. For live, return to the guide (no Stream/Detail exists;
                    // the old path fabricated a broken Stream screen and then exited to the launcher).
                    if (returnToLiveGuideOrPop()) return@onErrBack
                    val returnedToStream = popBackToStream()
                    if (!returnedToStream) {
                        val args = backStackEntry.arguments
                        val videoId = args?.getString("videoId").orEmpty()
                        val contentType = args?.getString("contentType").orEmpty()
                        val title = args?.getString("title").orEmpty()

                        if (videoId.isBlank() || contentType.isBlank() || title.isBlank()) {
                            navController.popBackStack()
                        } else {
                            val route = Screen.Stream.createRoute(
                                videoId = videoId,
                                contentType = contentType,
                                title = title,
                                poster = args?.getString("poster"),
                                backdrop = args?.getString("backdrop"),
                                logo = args?.getString("logo"),
                                season = args?.getString("season")?.toIntOrNull(),
                                episode = args?.getString("episode")?.toIntOrNull(),
                                episodeName = args?.getString("episodeTitle"),
                                genres = null,
                                year = args?.getString("year"),
                                contentId = args?.getString("contentId"),
                                contentName = args?.getString("contentName"),
                                runtime = null,
                                manualSelection = true,
                                returnToDetailOnBack = args?.getString("returnToDetailOnBack")
                                    ?.toBooleanStrictOrNull() == true,
                                returnToHomeOnBack = args?.getString("returnToHomeOnBack")
                                    ?.toBooleanStrictOrNull() == true,
                                profileId = args?.getString("profileId")?.toIntOrNull()
                            )

                            navController.navigate(route) {
                                popUpTo(Screen.Player.route) { inclusive = true }
                                launchSingleTop = true
                            }
                        }
                    }
                }
            )
        }

        rootComposable(Screen.Search.route) { backStackEntry ->
            val searchViewModel: com.nuvio.tv.ui.screens.search.SearchViewModel =
                androidx.hilt.navigation.compose.hiltViewModel(backStackEntry)
            SearchScreen(
                viewModel = searchViewModel,
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = itemId,
                        origin = CleanLiveLaunchOrigin.SEARCH,
                    ) {
                        val heroBackdrop = HeroBackdropState.consumeAndClear()
                        navController.navigate(
                            Screen.Detail.createRoute(
                                itemId = itemId,
                                itemType = itemType,
                                addonBaseUrl = addonBaseUrl,
                                heroBackdropUrl = heroBackdrop,
                            )
                        )
                    }
                },
                onNavigateToSeeAll = { catalogId, addonId, type ->
                    navController.navigate(
                        Screen.CatalogSeeAll.createRoute(catalogId, addonId, type, fromSearch = true)
                    )
                },
                onOpenDiscover = { navController.navigate(Screen.Discover.route) }
            )
        }

        rootComposable(Screen.Discover.route, withInset = discoverIsRoot) {
            DiscoverScreen(
                showBuiltInHeader = !hideBuiltInHeaders,
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    val heroBackdrop = HeroBackdropState.consumeAndClear()
                    navController.navigate(
                        Screen.Detail.createRoute(
                            itemId = itemId,
                            itemType = itemType,
                            addonBaseUrl = addonBaseUrl,
                            heroBackdropUrl = heroBackdrop
                        )
                    )
                }
            )
        }

        rootComposable(Screen.Downloads.route) {
            com.nuvio.tv.ui.screens.downloads.DownloadsScreen(
                onBack = { navController.popBackStack() },
                // A finished download is a file in the app's own storage (or on its USB drive): the player opens
                // the file:// URI directly. The content ids ride along, so watch progress lands on the title as usual.
                onPlay = { item, uri ->
                    navController.navigate(
                        Screen.Player.createRoute(
                            streamUrl = uri,
                            title = item.title,
                            streamName = item.streamName,
                            contentId = item.contentId,
                            contentType = item.contentType,
                            contentName = item.title,
                            poster = item.poster,
                            backdrop = item.backdrop,
                            logo = item.logo,
                            videoId = item.videoId,
                            season = item.season,
                            episode = item.episode,
                            episodeTitle = item.episodeTitle,
                            addonName = item.providerName,
                        )
                    )
                },
            )
        }

        rootComposable(Screen.Library.route) { backStackEntry ->
            LibraryScreen(
                showBuiltInHeader = !hideBuiltInHeaders,
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = itemId,
                        origin = CleanLiveLaunchOrigin.LIBRARY,
                    ) {
                        navController.navigate(Screen.Detail.createRoute(itemId, itemType, addonBaseUrl))
                    }
                },
                onNavigateToCatalogSeeAll = { catalogId, addonId, type ->
                    navController.navigate(Screen.CatalogSeeAll.createRoute(catalogId, addonId, type))
                },
                onCloudPlaybackResolved = { info ->
                    val filename = info.filename ?: info.file.name
                    navController.navigate(
                        Screen.Player.createRoute(
                            streamUrl = info.url,
                            title = filename,
                            streamName = filename,
                            contentType = "cloud",
                            contentName = info.item.name,
                            videoId = "${info.item.stableKey}:${info.file.stableKey}",
                            filename = filename,
                            videoSize = info.videoSizeBytes,
                            addonName = info.item.providerName,
                            streamDescription = info.item.name
                        )
                    )
                }
            )
        }

        rootComposable(Screen.Calendar.route) {
            com.nuvio.tv.ui.screens.calendar.CalendarScreen(
                showBuiltInHeader = !hideBuiltInHeaders,
                onOpenTitle = { contentId, type ->
                    navController.navigate(Screen.Detail.createRoute(contentId, type))
                },
                onWatchGame = {
                    navController.navigate(Screen.SportsHub.route) { launchSingleTop = true }
                },
                onOpenEpisodeSchedule = {
                    navController.navigate(Screen.EpisodeCalendar.route) { launchSingleTop = true }
                }
            )
        }

        // Upstream's episode calendar (month / agenda), pushed over the fork Calendar page; Back returns to it.
        composable(Screen.EpisodeCalendar.route) {
            com.nuvio.tv.ui.screens.calendar.EpisodeCalendarScreen(
                onEpisodeClick = { info ->
                    navController.navigate(
                        Screen.Detail.createRoute(
                            itemId = info.contentId,
                            itemType = info.contentType,
                            returnFocusSeason = info.season,
                            returnFocusEpisode = info.episode,
                            returnFocusAllowSeasonAdvance = false
                        )
                    )
                }
            )
        }

        composable(
            Screen.IptvSettings.route + "?add={add}",
            arguments = listOf(navArgument("add") { type = NavType.BoolType; defaultValue = false })
        ) { entry ->
            com.nuvio.tv.ui.screens.settings.XtreamSettingsContent(
                openAddOnEntry = entry.arguments?.getBoolean("add") == true,
                // B290: Back/Cancel from the add dialog this entry opened returns to the screen that opened it
                // (the IPTV hub, or Sports), not to Settings > IPTV playlists.
                onExitAddEntry = { navController.popBackStack() },
                onPairFromPhone = { navController.navigate(Screen.IptvPairing.route) },
                onEnterSetupCode = { navController.navigate(Screen.IptvSetupCode.route) }
            )
        }

        rootComposable(Screen.Settings.route) {
            SettingsScreen(
                showBuiltInHeader = !hideBuiltInHeaders,
                onNavigateToAddons = { navController.navigate(Screen.AddonManager.route) },
                onNavigateToPlugins = { navController.navigate(Screen.Plugins.route) },
                onNavigateToCatalogOrder = { navController.navigate(Screen.CatalogOrder.route) },
                onNavigateToCollections = { navController.navigate(Screen.Collections.route) },
                onNavigateToAuthQrSignIn = { navController.navigate(Screen.AuthQrSignIn.route) },
                onNavigateToManageProfiles = { navController.navigate(Screen.ManageProfiles.route) },
                onNavigateToSupportersContributors = {
                    navController.navigate(Screen.SupportersContributors.route)
                },
                onNavigateToLicensesAttributions = {
                    navController.navigate(Screen.LicensesAttributions.route)
                },
                onNavigateToIptvPairing = { navController.navigate(Screen.IptvPairing.route) },
                onNavigateToIptvSetupCode = { navController.navigate(Screen.IptvSetupCode.route) },
                onNavigateToWatchParty = { navController.navigate(Screen.WatchParty.createRoute()) }
            )
        }

        composable(Screen.IptvSetupCode.route) {
            com.nuvio.tv.ui.screens.iptv.IptvSetupCodeScreen(
                onBack = { navController.popBackStack() },
                // Signed out: the code stays in memory while the user signs in, then returns here.
                onSignIn = { navController.navigate(Screen.AuthQrSignIn.route) },
                // A playlist arrived: the view model raised a HubLanding request, and the host above opens the
                // hub on that playlist's Live TV tab (DR-40), so there is nothing to navigate here.
                onFinished = {}
            )
        }

        composable(
            route = Screen.WatchParty.route,
            arguments = listOf(
                navArgument("code") {
                    type = NavType.StringType
                    defaultValue = ""
                }
            )
        ) { backStackEntry ->
            PartyScreen(
                initialCode = backStackEntry.arguments?.getString("code").orEmpty(),
                onBackPress = { navController.popBackStack() },
                onWatch = ::openPartyMedia
            )
        }

        rootComposable(Screen.XtreamHub.route) {
            com.nuvio.tv.ui.screens.iptv.XtreamHubScreen(
                onOpenDetail = { contentId, type ->
                    navController.navigate(Screen.Detail.createRoute(contentId, type))
                },
                onAddProvider = { navController.navigate(Screen.IptvSettings.route + "?add=true") },
                onManagePlaylists = { navController.navigate(Screen.IptvSettings.route) },
                onPairFromPhone = { navController.navigate(Screen.IptvPairing.route) },
                onEnterSetupCode = { navController.navigate(Screen.IptvSetupCode.route) },
                onOpenRecordings = { navController.navigate(Screen.Recordings.route) },
                onOpenMultiview = { startKey -> navController.navigate(Screen.Multiview.createRoute(startKey)) },
                // Catch-up takes the same proven live route (contentType="live" keeps the live DoH
                // and engine handling, and routes BACK to this hub), plus the isCatchUp flag that
                // turns off the three behaviours a recording must not have.
                onPlayCatchUp = { url, title, contentId, startMs, endMs ->
                    navController.navigate(
                        Screen.Player.createRoute(
                            streamUrl = url,
                            title = title,
                            contentType = "live",
                            contentId = contentId,
                            isCatchUp = true,
                            catchUpStartMs = startMs,
                            catchUpEndMs = endMs,
                        )
                    )
                }
            )
        }

        composable(Screen.IptvPairing.route) {
            com.nuvio.tv.ui.screens.iptv.IptvPairingScreen(
                onBackPress = { navController.popBackStack() },
                // On success the screen raises a HubLanding request; the host opens the hub on that playlist's
                // Live TV tab (DR-40) and pops this screen so BACK doesn't return here.
                onPaired = {}
            )
        }

        composable(
            route = Screen.Multiview.route,
            arguments = listOf(
                navArgument(Screen.Multiview.START_ARGUMENT) {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                },
            ),
        ) { backStackEntry ->
            val multiviewStartKey = backStackEntry.arguments?.getString(Screen.Multiview.START_ARGUMENT)
            com.nuvio.tv.ui.screens.multiview.MultiviewScreen(
                startKey = multiviewStartKey,
                // Back leaves to where Multiview was opened from. From the player (a start channel was handed over) that
                // is the player, on the channel being heard; from the hub or the queue toast it is the hub.
                onExit = { audibleKey ->
                    if (navController.currentBackStackEntry == backStackEntry) {
                        navController.popBackStack()
                        val destination = navController.currentBackStackEntry
                        if (multiviewStartKey != null && audibleKey != null && destination != null) {
                            dispatchLiveOrElse(
                                owner = destination,
                                contentId = audibleKey,
                                origin = CleanLiveLaunchOrigin.SPORTS,
                                onNonLive = {},
                            )
                        }
                    }
                },
                // A failed tile's way out: the normal full-screen player (Exo, then mpv). No non-live meaning here,
                // so the Sports origin's feedback path is the right one for an unopenable channel.
                onOpenInPlayer = { contentId ->
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = contentId,
                        origin = CleanLiveLaunchOrigin.SPORTS,
                        onNonLive = {},
                    )
                },
                viewModel = androidx.hilt.navigation.compose.hiltViewModel(backStackEntry),
            )
        }

        composable(Screen.Recordings.route) {
            com.nuvio.tv.ui.screens.iptv.recordings.RecordingsScreen(
                onBack = { navController.popBackStack() },
                // A finished recording is a file in the app's own storage: the player opens the file:// URI
                // directly (DefaultDataSource / mpv), no loopback server. No contentId, so no watch-progress row.
                onPlayFile = { uri, title ->
                    navController.navigate(Screen.Player.createRoute(streamUrl = uri, title = title))
                },
            )
        }

        rootComposable(Screen.SportsHub.route) { backStackEntry ->
            com.nuvio.tv.ui.screens.radar.SportsHubScreen(
                onPlayChannel = { contentId ->
                    // A Sports match card is always a live channel, so there is no non-live detail
                    // route to hand off to. CleanLiveNonLiveDispatchPolicy routes the SPORTS origin
                    // to user-visible feedback instead — this onNonLive is never invoked, and must
                    // never silently swallow an unopenable channel (the old `{}` dead-click).
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = contentId,
                        origin = CleanLiveLaunchOrigin.SPORTS,
                        onNonLive = {},
                    )
                },
                onAddProvider = { navController.navigate(Screen.IptvSettings.route + "?add=true") },
                onSignIn = { navController.navigate(Screen.AuthQrSignIn.route) },
                onOpenGameDetail = { gameId -> navController.navigate(Screen.GameDetail.createRoute(gameId)) },
                // Recordings are registry-registered VOD ids — native detail pipeline.
                onOpenDetail = { contentId, type ->
                    navController.navigate(Screen.Detail.createRoute(contentId, type))
                },
                // Sports replays take the SAME catch-up route the guide's replays take: the
                // isCatchUp flag + programme bounds turn off the three live-only behaviours a
                // recording must not have and give the player its clamped seek ceiling.
                onPlayCatchUp = { url, title, contentId, startMs, endMs ->
                    navController.navigate(
                        Screen.Player.createRoute(
                            streamUrl = url,
                            title = title,
                            contentType = "live",
                            contentId = contentId,
                            isCatchUp = true,
                            catchUpStartMs = startMs,
                            catchUpEndMs = endMs,
                        )
                    )
                },
            )
        }

        composable(
            route = Screen.GameDetail.route,
            arguments = listOf(
                navArgument("gameId") { type = NavType.StringType },
                navArgument("watching") { type = NavType.StringType; nullable = true; defaultValue = null },
            ),
        ) { backStackEntry ->
            com.nuvio.tv.ui.screens.gamedetail.GameDetailScreen(
                onBack = { navController.popBackStack() },
                onPlayChannel = { contentId ->
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = contentId,
                        origin = CleanLiveLaunchOrigin.SPORTS,
                        onNonLive = {},
                    )
                },
                onAddProvider = { navController.navigate(Screen.IptvSettings.route + "?add=true") },
                onSignIn = { navController.navigate(Screen.AuthQrSignIn.route) },
                // No data (or the viewer wants the full channel list): the existing channel match sheet
                // lives in Sports and opens for the pending game id the screen just published.
                onOpenMatchSheet = {
                    if (!navController.popBackStack(Screen.SportsHub.route, inclusive = false)) {
                        navController.navigate(Screen.SportsHub.route) { launchSingleTop = true }
                    }
                },
                // A finished game's replay takes the same catch-up route the guide and Sports replays take.
                onPlayCatchUp = { url, title, contentId, startMs, endMs ->
                    navController.navigate(
                        Screen.Player.createRoute(
                            streamUrl = url, title = title, contentType = "live", contentId = contentId,
                            isCatchUp = true, catchUpStartMs = startMs, catchUpEndMs = endMs,
                        )
                    )
                },
                // S4: a highlights media file in the regular player: no catalog identity, so no watch progress is kept.
                onPlayHighlights = { url, title ->
                    navController.navigate(Screen.Player.createRoute(streamUrl = url, title = title, startFromBeginning = true))
                },
            )
        }

        composable(Screen.ManageProfiles.route) {
            ProfileSelectionScreen(
                onProfileSelected = {},
                screenMode = ProfileSelectionMode.Management,
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.Tracking.route) {
            TrackingSettingsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.SportsAlertsSettings.route) {
            com.nuvio.tv.ui.screens.settings.SportsAlertsSettingsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.TmdbSettings.route) {
            TmdbSettingsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.ThemeSettings.route) {
            ThemeSettingsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.PlaybackSettings.route) {
            PlaybackSettingsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.About.route) {
            AboutScreen(
                onBackPress = { navController.popBackStack() },
                onNavigateToSupportersContributors = {
                    navController.navigate(Screen.SupportersContributors.route)
                },
                onNavigateToLicensesAttributions = {
                    navController.navigate(Screen.LicensesAttributions.route)
                }
            )
        }

        composable(Screen.SupportersContributors.route) {
            SupportersContributorsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.LicensesAttributions.route) {
            LicensesAttributionsScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.AddonManager.route) {
            AddonManagerScreen(
                showBuiltInHeader = !hideBuiltInHeaders,
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.CatalogOrder.route) {
            CatalogOrderScreen(
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(Screen.Collections.route) {
            com.nuvio.tv.ui.screens.collection.CollectionManagementScreen(
                onNavigateToEditor = { collectionId ->
                    navController.navigate(Screen.CollectionEditor.createRoute(collectionId))
                },
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.CollectionEditor.route,
            arguments = listOf(
                navArgument("collectionId") {
                    type = NavType.StringType
                    nullable = true
                    defaultValue = null
                }
            )
        ) {
            com.nuvio.tv.ui.screens.collection.CollectionEditorScreen(
                onBack = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.CollectionDetail.route,
            arguments = listOf(
                navArgument("collectionId") { type = NavType.StringType }
            )
        ) {
            com.nuvio.tv.ui.screens.collection.CollectionDetailScreen(
                onFolderClick = { collectionId, folderId ->
                    navController.navigate(Screen.FolderDetail.createRoute(collectionId, folderId))
                }
            )
        }

        composable(
            route = Screen.FolderDetail.route,
            arguments = listOf(
                navArgument("collectionId") { type = NavType.StringType },
                navArgument("folderId") { type = NavType.StringType }
            )
        ) { backStackEntry ->
            com.nuvio.tv.ui.screens.collection.FolderDetailScreen(
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = itemId,
                        origin = CleanLiveLaunchOrigin.FOLDER,
                    ) {
                        val heroBackdrop = HeroBackdropState.consumeAndClear()
                        navController.navigate(
                            Screen.Detail.createRoute(
                                itemId,
                                itemType,
                                addonBaseUrl,
                                heroBackdropUrl = heroBackdrop,
                            ),
                        )
                    }
                },
                onBack = { navController.popBackStack() }
            )
        }

        if (AppFeaturePolicy.pluginsEnabled) {
            composable(Screen.Plugins.route) {
                PluginScreen(
                    onBackPress = { navController.popBackStack() }
                )
            }
        }

        composable(Screen.Account.route) {
            AuthQrSignInScreen(
                onBackPress = { navController.popBackStack() },
                onNavigateToEmailSignIn = { navController.navigate(Screen.AuthSignIn.route) }
            )
        }

        composable(Screen.AuthSignIn.route) {
            if (BuildConfig.SELF_HOSTED) {
                AuthQrSignInScreen(
                    onBackPress = { navController.popBackStack() },
                    onNavigateToEmailSignIn = null
                )
            } else {
                AuthSignInScreen(
                    onBackPress = { navController.popBackStack() },
                    onNavigateToQrSignIn = { navController.navigate(Screen.AuthQrSignIn.route) },
                    onSuccess = { navController.popBackStack() }
                )
            }
        }

        composable(Screen.AuthQrSignIn.route) {
            AuthQrSignInScreen(
                onBackPress = { navController.popBackStack() },
                onNavigateToEmailSignIn = { navController.navigate(Screen.AuthSignIn.route) }
            )
        }

        composable(Screen.LayoutSettings.route) {
            LayoutSettingsScreen(
                onNavigateToCatalogOrder = { navController.navigate(Screen.CatalogOrder.route) },
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.CatalogSeeAll.route,
            arguments = listOf(
                navArgument("catalogId") { type = NavType.StringType },
                navArgument("addonId") { type = NavType.StringType },
                navArgument("type") { type = NavType.StringType },
                navArgument("fromSearch") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val catalogId = backStackEntry.arguments?.getString("catalogId") ?: ""
            val addonId = backStackEntry.arguments?.getString("addonId") ?: ""
            val type = backStackEntry.arguments?.getString("type") ?: ""
            val fromSearch = backStackEntry.arguments?.getBoolean("fromSearch") ?: false
            if (ServerCatalog.isServerAddonId(addonId) && !fromSearch) {
                ServerCatalogDestination(navController, backStackEntry)
                return@composable
            }

            // When coming from search, get the SearchViewModel from the Search back stack entry
            // so we share the same data (existing results + pagination)
            val searchBackStackEntry = androidx.compose.runtime.remember(fromSearch) {
                if (fromSearch) {
                    try { navController.getBackStackEntry(Screen.Search.route) } catch (_: Exception) { null }
                } else null
            }
            val searchViewModel: com.nuvio.tv.ui.screens.search.SearchViewModel? =
                if (searchBackStackEntry != null) {
                    androidx.hilt.navigation.compose.hiltViewModel<com.nuvio.tv.ui.screens.search.SearchViewModel>(searchBackStackEntry)
                } else null
            val homeBackStackEntry = androidx.compose.runtime.remember {
                try { navController.getBackStackEntry(Screen.Home.route) } catch (_: Exception) { null }
            }
            val homeViewModel: com.nuvio.tv.ui.screens.home.HomeViewModel =
                if (homeBackStackEntry != null) {
                    androidx.hilt.navigation.compose.hiltViewModel(homeBackStackEntry)
                } else {
                    androidx.hilt.navigation.compose.hiltViewModel(backStackEntry)
                }

            CatalogSeeAllScreen(
                catalogId = catalogId,
                addonId = addonId,
                type = type,
                searchViewModel = searchViewModel,
                viewModel = homeViewModel,
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    dispatchLiveOrElse(
                        owner = backStackEntry,
                        contentId = itemId,
                        origin = CleanLiveLaunchOrigin.CATALOG_SEE_ALL,
                    ) {
                        navController.navigate(
                            Screen.Detail.createRoute(itemId, itemType, addonBaseUrl),
                        )
                    }
                },
                onBackPress = { navController.popBackStack() }
            )
        }

        composable(
            route = Screen.CastDetail.route,
            arguments = listOf(
                navArgument("personId") { type = NavType.StringType },
                navArgument("personName") { type = NavType.StringType },
                navArgument("preferCrew") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) {
            CastDetailScreen(
                onBackPress = { navController.popBackStack() },
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    navController.navigate(Screen.Detail.createRoute(itemId, itemType, addonBaseUrl))
                }
            )
        }

        composable(
            route = Screen.TmdbEntityBrowse.route,
            arguments = listOf(
                navArgument("entityKind") { type = NavType.StringType },
                navArgument("entityId") { type = NavType.IntType },
                navArgument("entityName") { type = NavType.StringType },
                navArgument("sourceType") {
                    type = NavType.StringType
                    defaultValue = "tv"
                }
            )
        ) {
            TmdbEntityBrowseScreen(
                onBackPress = { navController.popBackStack() },
                onNavigateToDetail = { itemId, itemType, addonBaseUrl ->
                    navController.navigate(Screen.Detail.createRoute(itemId, itemType, addonBaseUrl))
                }
            )
        }
    }

    hostNotice?.let { notice ->
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            NuvioUndoToast(
                message = notice,
                actionLabel = stringResource(R.string.action_close),
                onAction = { hostNotice = null },
                onDismiss = { hostNotice = null },
                durationMillis = Long.MAX_VALUE,
                modifier = Modifier.padding(NuvioTheme.spacing.xl),
            )
        }
    }
}
