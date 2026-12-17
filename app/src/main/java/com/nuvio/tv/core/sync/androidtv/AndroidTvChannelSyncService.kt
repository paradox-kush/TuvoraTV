package com.nuvio.tv.core.sync.androidtv

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.poster.CustomPosterScreen
import com.nuvio.tv.core.poster.patternForScreen
import com.nuvio.tv.core.poster.withCustomPosterArt
import com.nuvio.tv.core.recommendations.TvRecommendationManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ContinueWatchingEnrichmentCache
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.TraktSettingsDataStore
import com.nuvio.tv.domain.model.ContinueWatchingSortMode
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "TvChannelSync"
private const val DEBOUNCE_MS = 2_000L

/**
 * Keeps the Android TV "Continue Watching" preview channel in sync with the app's
 * CW enrichment cache. Uses the same enriched data that the in-app Continue Watching
 * section displays, respecting user settings (days cap, show unaired, etc.).
 *
 * Items are sourced from [ContinueWatchingEnrichmentCache] which is populated by the
 * HomeViewModel CW pipeline. This ensures the launcher channel shows the same items
 * the user sees in the app UI.
 *
 * Before publishing new programs, all stale programs are removed first to avoid
 * the launcher showing outdated tiles while new ones are being inserted.
 */
@Singleton
class AndroidTvChannelSyncService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val manager: AndroidTvChannelManager,
    private val cwEnrichmentCache: ContinueWatchingEnrichmentCache,
    private val layoutPreferenceDataStore: LayoutPreferenceDataStore,
    private val traktSettingsDataStore: TraktSettingsDataStore,
    private val tvRecommendationManager: TvRecommendationManager,
    private val removalStore: LauncherRemovalStore,
    private val profileManager: ProfileManager
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            if (!manager.isSupported()) {
                Log.d(TAG, "Non-leanback device; channel sync skipped")
                return@launch
            }
            TvChannelRefreshJobService.cancelPeriodic(context)

            // Observe cache snapshot updates and settings changes to trigger reconciliation.
            // snapshotVersion bumps every time the CW pipeline writes new data to disk cache.
            // We drop the initial value (0) to avoid reconciling with stale disk cache before
            // the pipeline has had a chance to produce fresh data.
            combine(
                cwEnrichmentCache.snapshotVersion
                    .dropWhile { it == 0 },
                traktSettingsDataStore.continueWatchingDaysCap,
                traktSettingsDataStore.dismissedNextUpKeys,
                layoutPreferenceDataStore.useEpisodeThumbnailsInCw,
                combine(
                    layoutPreferenceDataStore.continueWatchingSortMode,
                    layoutPreferenceDataStore.tvHomeIncludeNextUp
                ) { sortMode, includeNextUp -> sortMode to includeNextUp }
            ) { _, daysCap, dismissed, useEpisodeThumbnails, (sortMode, includeNextUp) ->
                ChannelSettingsSnapshot(daysCap, dismissed, useEpisodeThumbnails, sortMode, includeNextUp)
            }
                .debounce(DEBOUNCE_MS)
                .collect { settings ->
                    reconcileFromCache(settings)
                }
        }

        // The "Show on the TV home screen" switch acts at once, foreground or not: turning it off
        // clears both surfaces now, turning it on publishes now. A reconcile with the switch off also
        // clears (see reconcileFromCache), so it stays off across boot and the periodic job.
        scope.launch {
            var first = true
            layoutPreferenceDataStore.tvHomePublishEnabled.distinctUntilChanged().collect { enabled ->
                if (!enabled) {
                    clearLauncherSurfaces()
                } else if (!first) {
                    reconcileFromCache()
                }
                first = false
            }
        }
    }

    private suspend fun clearLauncherSurfaces() {
        runCatching { manager.clearAll() }
        runCatching { tvRecommendationManager.clearAll() }
    }

    /**
     * Reads the CW enrichment cache and reconciles the launcher channel.
     * Called both from the live observer and from [TvChannelRefreshJobService].
     */
    suspend fun reconcileFromCache(settings: ChannelSettingsSnapshot? = null) {
        // Both snapshots of one profile: a switch between the two reads would mix two profiles' rows.
        // The boot job runs this in a cold process, where the active profile is the default 1 until
        // the persisted one is resolved. The settings below follow the active profile, so they are
        // read after that too.
        profileManager.activeProfileReady.first { it }
        val profileId = profileManager.activeProfileId.value

        // Off means both surfaces stay empty, however this run was triggered (boot, periodic job,
        // background transition, settings change).
        if (!layoutPreferenceDataStore.tvHomePublishEnabled.first()) {
            clearLauncherSurfaces()
            return
        }

        val resolvedSettings = settings ?: run {
            val daysCap = traktSettingsDataStore.continueWatchingDaysCap.first()
            val dismissed = traktSettingsDataStore.dismissedNextUpKeys.first()
            val useEpisodeThumbnails = layoutPreferenceDataStore.useEpisodeThumbnailsInCw.first()
            ChannelSettingsSnapshot(
                daysCap = daysCap,
                dismissedNextUp = dismissed,
                useEpisodeThumbnails = useEpisodeThumbnails,
                sortMode = layoutPreferenceDataStore.continueWatchingSortMode.first(),
                includeNextUp = layoutPreferenceDataStore.tvHomeIncludeNextUp.first()
            )
        }

        val inProgressItems = runCatching { cwEnrichmentCache.getInProgressSnapshot(profileId) }
            .getOrDefault(emptyList())
        val nextUpItems = runCatching { cwEnrichmentCache.getNextUpSnapshot(profileId) }
            .getOrDefault(emptyList())

        val posterPattern = patternForScreen(
            layoutPreferenceDataStore.customPosterUrlPattern.first(),
            CustomPosterScreen.TV_RECOMMENDATIONS,
            layoutPreferenceDataStore.customPosterEnabledScreens.first()
        )
        // Cache only, no network: aired state is re-checked against the clock from the stored release
        // timestamp, and removals the viewer made on the launcher are honoured.
        val launcherItems = LauncherItemsPlanner.plan(
            inProgress = inProgressItems,
            nextUp = nextUpItems,
            settings = LauncherPlanSettings(
                daysCap = resolvedSettings.daysCap,
                dismissedNextUp = resolvedSettings.dismissedNextUp,
                useEpisodeThumbnails = resolvedSettings.useEpisodeThumbnails,
                sortMode = resolvedSettings.sortMode,
                includeNextUp = resolvedSettings.includeNextUp
            ),
            nowMs = System.currentTimeMillis(),
            removed = runCatching { removalStore.all() }.getOrDefault(emptyMap())
        )
        val channelItems = launcherItems.map { it.progress }.withCustomPosterArt(posterPattern)

        Log.d(
            TAG,
            "Reconciling from cache: ${channelItems.size} items " +
                "(${inProgressItems.size} in-progress, ${nextUpItems.size} next-up raw)"
        )
        manager.reconcile(channelItems)

        runCatching {
            tvRecommendationManager.updateWatchNext(launcherItems)
        }
    }

    data class ChannelSettingsSnapshot(
        val daysCap: Int,
        val dismissedNextUp: Set<String>,
        val useEpisodeThumbnails: Boolean,
        val sortMode: ContinueWatchingSortMode = ContinueWatchingSortMode.DEFAULT,
        val includeNextUp: Boolean = true
    )
}
