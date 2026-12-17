package com.nuvio.tv.ui.navigation

import android.os.SystemClock
import java.net.URLEncoder

data class DetailEntryEpisodeFocus(val videoId: String, val season: Int, val episode: Int) {
    companion object {
        internal fun fromRouteArgs(videoId: String?, season: String?, episode: String?): DetailEntryEpisodeFocus? {
            return DetailEntryEpisodeFocus(
                videoId.orEmpty(),
                season?.toIntOrNull() ?: return null,
                episode?.toIntOrNull() ?: return null
            )
        }
    }
}

sealed class Screen(val route: String) {
    data object Home : Screen("home")
    data object Detail : Screen("detail/{itemId}/{itemType}?addonBaseUrl={addonBaseUrl}&returnFocusSeason={returnFocusSeason}&returnFocusEpisode={returnFocusEpisode}&returnFocusAllowSeasonAdvance={returnFocusAllowSeasonAdvance}&returnToHomeOnBack={returnToHomeOnBack}&heroBackdropUrl={heroBackdropUrl}&playOnLoad={playOnLoad}&manualSelection={manualSelection}&entryVideoId={entryVideoId}&entrySeason={entrySeason}&entryEpisode={entryEpisode}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(
            itemId: String,
            itemType: String,
            addonBaseUrl: String? = null,
            returnFocusSeason: Int? = null,
            returnFocusEpisode: Int? = null,
            returnFocusAllowSeasonAdvance: Boolean = true,
            returnToHomeOnBack: Boolean = false,
            heroBackdropUrl: String? = null,
            playOnLoad: Boolean = false,
            manualSelection: Boolean = false,
            entryEpisodeFocus: DetailEntryEpisodeFocus? = null
        ): String {
            val encodedItemId = encode(itemId)
            val encodedItemType = encode(itemType)
            val encodedAddon = addonBaseUrl?.let { encode(it) } ?: ""
            val encodedHeroBackdrop = heroBackdropUrl?.let { encode(it) } ?: ""
            return "detail/$encodedItemId/$encodedItemType?addonBaseUrl=$encodedAddon&returnFocusSeason=${returnFocusSeason ?: ""}&returnFocusEpisode=${returnFocusEpisode ?: ""}&returnFocusAllowSeasonAdvance=$returnFocusAllowSeasonAdvance&returnToHomeOnBack=$returnToHomeOnBack&heroBackdropUrl=$encodedHeroBackdrop&playOnLoad=$playOnLoad&manualSelection=$manualSelection" +
                (entryEpisodeFocus?.let {
                    "&entryVideoId=${encode(it.videoId)}&entrySeason=${it.season}&entryEpisode=${it.episode}"
                } ?: "")
        }
    }
    data object Stream : Screen("stream/{videoId}/{contentType}/{title}?poster={poster}&backdrop={backdrop}&logo={logo}&season={season}&episode={episode}&episodeName={episodeName}&genres={genres}&year={year}&contentId={contentId}&contentName={contentName}&runtime={runtime}&manualSelection={manualSelection}&returnToDetailOnBack={returnToDetailOnBack}&returnToHomeOnBack={returnToHomeOnBack}&startFromBeginning={startFromBeginning}&contentLanguage={contentLanguage}&profileId={profileId}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(
            videoId: String,
            contentType: String,
            title: String,
            poster: String? = null,
            backdrop: String? = null,
            logo: String? = null,
            season: Int? = null,
            episode: Int? = null,
            episodeName: String? = null,
            genres: String? = null,
            year: String? = null,
            contentId: String? = null,
            contentName: String? = null,
            runtime: Int? = null,
            manualSelection: Boolean = false,
            returnToDetailOnBack: Boolean = false,
            returnToHomeOnBack: Boolean = false,
            startFromBeginning: Boolean = false,
            contentLanguage: String? = null,
            profileId: Int? = null
        ): String {
            val encodedVideoId = encode(videoId)
            val encodedContentTypePath = encode(contentType)
            val encodedTitle = encode(title)
            val encodedPoster = poster?.let { encode(it) } ?: ""
            val encodedBackdrop = backdrop?.let { encode(it) } ?: ""
            val encodedLogo = logo?.let { encode(it) } ?: ""
            val encodedEpisodeName = episodeName?.let { encode(it) } ?: ""
            val encodedGenres = genres?.let { encode(it) } ?: ""
            val encodedYear = year?.let { encode(it) } ?: ""
            val encodedContentId = contentId?.let { encode(it) } ?: ""
            val encodedContentName = contentName?.let { encode(it) } ?: ""
            val encodedContentLanguage = contentLanguage?.let { encode(it) } ?: ""
            return "stream/$encodedVideoId/$encodedContentTypePath/$encodedTitle?poster=$encodedPoster&backdrop=$encodedBackdrop&logo=$encodedLogo&season=${season ?: ""}&episode=${episode ?: ""}&episodeName=$encodedEpisodeName&genres=$encodedGenres&year=$encodedYear&contentId=$encodedContentId&contentName=$encodedContentName&runtime=${runtime ?: ""}&manualSelection=$manualSelection&returnToDetailOnBack=$returnToDetailOnBack&returnToHomeOnBack=$returnToHomeOnBack&startFromBeginning=$startFromBeginning&contentLanguage=$encodedContentLanguage&profileId=${profileId ?: ""}"
        }
    }
    data object Player : Screen("player/{streamUrl}/{title}?streamName={streamName}&year={year}&headers={headers}&contentId={contentId}&contentType={contentType}&contentName={contentName}&poster={poster}&backdrop={backdrop}&logo={logo}&videoId={videoId}&season={season}&episode={episode}&episodeTitle={episodeTitle}&bingeGroup={bingeGroup}&autoPlayNav={autoPlayNav}&returnToDetailOnBack={returnToDetailOnBack}&returnToHomeOnBack={returnToHomeOnBack}&filename={filename}&videoHash={videoHash}&videoSize={videoSize}&startFromBeginning={startFromBeginning}&addonName={addonName}&addonLogo={addonLogo}&streamDescription={streamDescription}&infoHash={infoHash}&fileIdx={fileIdx}&sources={sources}&contentLanguage={contentLanguage}&cloudSessionToken={cloudSessionToken}&launchStartedAtMs={launchStartedAtMs}&profileId={profileId}&isCatchUp={isCatchUp}&catchUpStartMs={catchUpStartMs}&catchUpEndMs={catchUpEndMs}&audioDelayMs={audioDelayMs}&audioDelayLanguage={audioDelayLanguage}&fromLinkCache={fromLinkCache}&streamType={streamType}&clearKeys={clearKeys}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(
            streamUrl: String,
            title: String,
            streamName: String? = null,
            year: String? = null,
            headers: Map<String, String>? = null,
            contentId: String? = null,
            contentType: String? = null,
            contentName: String? = null,
            poster: String? = null,
            backdrop: String? = null,
            logo: String? = null,
            videoId: String? = null,
            season: Int? = null,
            episode: Int? = null,
            episodeTitle: String? = null,
            bingeGroup: String? = null,
            autoPlayNav: Boolean = false,
            returnToDetailOnBack: Boolean = false,
            returnToHomeOnBack: Boolean = false,
            filename: String? = null,
            videoHash: String? = null,
            videoSize: Long? = null,
            startFromBeginning: Boolean = false,
            addonName: String? = null,
            addonLogo: String? = null,
            streamDescription: String? = null,
            infoHash: String? = null,
            fileIdx: Int? = null,
            sources: List<String>? = null,
            contentLanguage: String? = null,
            cloudSessionToken: String? = null,
            launchStartedAtMs: Long = SystemClock.elapsedRealtime(),
            profileId: Int? = null,
            /**
             * Catch-up (tv_archive) replay rather than a live feed. Carried BESIDE contentType
             * rather than as a new type: the replay id keeps its `:live:` segment, so every
             * existing live check still sees a live channel and this flag turns off the three
             * behaviours a recording must not have (zapping, live-edge resume, freeze watchdog).
             */
            isCatchUp: Boolean = false,
            /** The replayed programme's bounds — what the seek ceiling is computed from. */
            catchUpStartMs: Long? = null,
            catchUpEndMs: Long? = null,
            audioDelayMs: Int? = null,
            audioDelayLanguage: String? = null,
            fromLinkCache: Boolean = false,
            streamType: String? = null,
            clearKeys: String? = null
        ): String {
            val encodedUrl = encode(streamUrl)
            val encodedTitle = encode(title)
            val encodedStreamName = streamName?.let { encode(it) } ?: ""
            val encodedYear = year?.let { encode(it) } ?: ""
            val encodedHeaders = headers?.let {
                encode(org.json.JSONObject(it).toString())
            } ?: ""
            val encodedContentId = contentId?.let { encode(it) } ?: ""
            val encodedContentType = contentType?.let { encode(it) } ?: ""
            val encodedContentName = contentName?.let { encode(it) } ?: ""
            val encodedPoster = poster?.let { encode(it) } ?: ""
            val encodedBackdrop = backdrop?.let { encode(it) } ?: ""
            val encodedLogo = logo?.let { encode(it) } ?: ""
            val encodedVideoId = videoId?.let { encode(it) } ?: ""
            val encodedEpisodeTitle = episodeTitle?.let { encode(it) } ?: ""
            val encodedBingeGroup = bingeGroup?.let { encode(it) } ?: ""
            val encodedFilename = filename?.let { encode(it) } ?: ""
            val encodedVideoHash = videoHash ?: ""
            val encodedAddonName = addonName?.let { encode(it) } ?: ""
            val encodedAddonLogo = addonLogo?.let { encode(it) } ?: ""
            val encodedStreamDescription = streamDescription?.let { encode(it) } ?: ""
            val encodedInfoHash = infoHash ?: ""
            val encodedSources = sources?.let { encode(org.json.JSONArray(it).toString()) } ?: ""
            val encodedContentLanguage = contentLanguage?.let { encode(it) } ?: ""
            val encodedCloudSessionToken = cloudSessionToken?.let { encode(it) } ?: ""
            val encodedAudioDelayLanguage = audioDelayLanguage?.let { encode(it) } ?: ""
            val encodedStreamType = streamType?.let { encode(it) } ?: ""
            val encodedClearKeys = clearKeys?.let { encode(it) } ?: ""
            return "player/$encodedUrl/$encodedTitle?streamName=$encodedStreamName&year=$encodedYear&headers=$encodedHeaders&contentId=$encodedContentId&contentType=$encodedContentType&contentName=$encodedContentName&poster=$encodedPoster&backdrop=$encodedBackdrop&logo=$encodedLogo&videoId=$encodedVideoId&season=${season ?: ""}&episode=${episode ?: ""}&episodeTitle=$encodedEpisodeTitle&bingeGroup=$encodedBingeGroup&autoPlayNav=$autoPlayNav&returnToDetailOnBack=$returnToDetailOnBack&returnToHomeOnBack=$returnToHomeOnBack&filename=$encodedFilename&videoHash=$encodedVideoHash&videoSize=${videoSize ?: ""}&startFromBeginning=$startFromBeginning&addonName=$encodedAddonName&addonLogo=$encodedAddonLogo&streamDescription=$encodedStreamDescription&infoHash=$encodedInfoHash&fileIdx=${fileIdx ?: ""}&sources=$encodedSources&contentLanguage=$encodedContentLanguage&cloudSessionToken=$encodedCloudSessionToken&launchStartedAtMs=$launchStartedAtMs&profileId=${profileId ?: ""}&isCatchUp=$isCatchUp&catchUpStartMs=${catchUpStartMs ?: ""}&catchUpEndMs=${catchUpEndMs ?: ""}&audioDelayMs=${audioDelayMs ?: ""}&audioDelayLanguage=$encodedAudioDelayLanguage&fromLinkCache=$fromLinkCache&streamType=$encodedStreamType&clearKeys=$encodedClearKeys"
        }
    }
    data object CleanLivePlayer : Screen("clean-live/{launchToken}") {
        const val LAUNCH_TOKEN_ARGUMENT = "launchToken"

        /** Only the opaque, process-local launch capability may cross navigation. */
        fun createRoute(token: CleanLiveLaunchToken): String = "clean-live/${token.routeValue}"
    }
    data object Search : Screen("search")
    data object Discover : Screen("discover")
    data object Library : Screen("library")
    data object Calendar : Screen("calendar")
    /** Upstream's episode calendar (month / agenda), opened from the fork Calendar page. */
    data object EpisodeCalendar : Screen("calendar_episodes")
    data object Settings : Screen("settings")
    data object Tracking : Screen("trakt")
    data object WatchParty : Screen("watch_party?code={code}") {
        fun createRoute(code: String = ""): String = "watch_party?code=$code"
    }
    data object TmdbSettings : Screen("tmdb_settings")
    data object ThemeSettings : Screen("theme_settings")
    data object PlaybackSettings : Screen("playback_settings")
    data object About : Screen("about")
    data object SupportersContributors : Screen("supporters_contributors")
    data object LicensesAttributions : Screen("licenses_attributions")
    data object AddonManager : Screen("addon_manager")
    data object XtreamHub : Screen("xtream_hub")

    // The IPTV settings screen as a destination in its own right. XtreamSettingsContent draws its
    // own title and the "Add IPTV account" row, so it stands alone; it previously existed only as
    // an IntegrationSettingsSection inside SettingsScreen, leaving "Add IPTV provider" no target
    // closer than the root of Settings.
    data object IptvSettings : Screen("iptv_settings")
    data object IptvPairing : Screen("iptv_pairing")
    /** Step 2: type (or wait for a phone to redeem) a provider's setup code. Carries no argument: the code is never in a route. */
    data object IptvSetupCode : Screen("iptv_setup_code")
    data object SportsHub : Screen("sports_hub")
    data object SportsAlertsSettings : Screen("sports_alerts_settings")
    /** TV game-detail screen. [watching] = contentId of the channel currently playing (entry from a player), else browsing. */
    data object GameDetail : Screen("game_detail/{gameId}?watching={watching}") {
        fun createRoute(gameId: String, watching: String? = null): String {
            fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
            return "game_detail/${enc(gameId)}" + (watching?.let { "?watching=${enc(it)}" } ?: "")
        }
    }
    data object Recordings : Screen("recordings")
    data object Downloads : Screen("downloads")

    /** Several live channels on one screen. [START_ARGUMENT] is the channel to open as tile 0; no argument = the queued channels, else the last grid. */
    data object Multiview : Screen("multiview?start={start}") {
        const val START_ARGUMENT = "start"

        fun createRoute(startKey: String? = null): String =
            "multiview" + (startKey?.let { "?start=${URLEncoder.encode(it, "UTF-8").replace("+", "%20")}" } ?: "")
    }
    data object CatalogOrder : Screen("catalog_order")
    data object Plugins : Screen("plugins")
    data object ExperienceModeSelection : Screen("experience_mode_selection")
    data object LayoutSelection : Screen("layout_selection")
    data object LayoutSettings : Screen("layout_settings")
    data object Account : Screen("account")
    data object ManageProfiles : Screen("manage_profiles")
    data object AuthSignIn : Screen("auth_sign_in")
    data object AuthQrSignIn : Screen("auth_qr_sign_in")
    data object SyncCodeGenerate : Screen("sync_code_generate")
    data object SyncCodeClaim : Screen("sync_code_claim")
    data object CatalogSeeAll : Screen("catalog_see_all/{catalogId}/{addonId}/{type}?fromSearch={fromSearch}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(catalogId: String, addonId: String, type: String, fromSearch: Boolean = false): String {
            return "catalog_see_all/${encode(catalogId)}/${encode(addonId)}/${encode(type)}?fromSearch=$fromSearch"
        }
    }

    data object Collections : Screen("collections")

    data object CollectionEditor : Screen("collection_editor?collectionId={collectionId}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(collectionId: String? = null): String {
            return if (collectionId.isNullOrEmpty()) {
                "collection_editor?collectionId="
            } else {
                "collection_editor?collectionId=${encode(collectionId)}"
            }
        }
    }

    data object CollectionDetail : Screen("collection_detail/{collectionId}") {
        fun createRoute(collectionId: String): String {
            return "collection_detail/${URLEncoder.encode(collectionId, "UTF-8").replace("+", "%20")}"
        }
    }

    data object FolderDetail : Screen("folder_detail/{collectionId}/{folderId}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(collectionId: String, folderId: String): String {
            return "folder_detail/${encode(collectionId)}/${encode(folderId)}"
        }
    }

    data object ProfileSelection : Screen("profile_selection")

    data object CastDetail : Screen("cast_detail/{personId}/{personName}?preferCrew={preferCrew}") {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(
            personId: Int,
            personName: String,
            preferCrew: Boolean = false
        ): String {
            return "cast_detail/$personId/${encode(personName)}?preferCrew=$preferCrew"
        }
    }

    data object TmdbEntityBrowse : Screen(
        "tmdb_entity_browse/{entityKind}/{entityId}/{entityName}?sourceType={sourceType}"
    ) {
        private fun encode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        fun createRoute(
            entityKind: String,
            entityId: Int,
            entityName: String,
            sourceType: String
        ): String {
            return "tmdb_entity_browse/${encode(entityKind)}/$entityId/${encode(entityName)}?sourceType=${encode(sourceType)}"
        }
    }
}
