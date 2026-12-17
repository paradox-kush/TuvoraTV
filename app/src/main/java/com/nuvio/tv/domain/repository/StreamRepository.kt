package com.nuvio.tv.domain.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import kotlinx.coroutines.flow.Flow

interface StreamRepository {
    /**
     * Fetches streams from all installed addons for a given video ID
     * @param type The content type (movie, series, etc.)
     * @param videoId The video ID (for movies: IMDB ID, for series: IMDB_ID:season:episode)
     * @param season Optional season number for TV shows (used by local plugins)
     * @param episode Optional episode number for TV shows (used by local plugins)
     * @param contentId The title's own id (its meta's), when known; built-in Usenet reads it when
     * the video id is an anime catalog's
     * @return Flow of AddonStreams grouped by addon
     */
    fun getStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null,
        forceRefresh: Boolean = false,
        priorityBingeGroup: String? = null,
        preferredPluginOnly: Boolean = false,
        continuePluginOnly: Boolean = false,
        contentId: String? = null
    ): Flow<NetworkResult<List<AddonStreams>>>

    /**
     * B336 follow-up: if playlists answered this request with "still loading its catalog", suspends until those
     * downloads end (landed or failed) and returns true, so the caller asks once more. False, at once, when none
     * did. Each request's pending playlists are handed out once.
     */
    suspend fun awaitPendingIptvCatalogs(type: String, videoId: String, season: Int? = null, episode: Int? = null): Boolean = false

    /**
     * Returns streams a recent search already holds for this video, including a plugin
     * continuation stored under a different search mode. Never starts a search.
     */
    suspend fun getCachedStreamsFromAllAddons(
        type: String,
        videoId: String,
        season: Int? = null,
        episode: Int? = null
    ): List<AddonStreams>?

    /**
     * Fetches streams from a specific addon.
     *
     * Takes the installed [Addon] rather than a bare base URL so the display name and logo
     * stamped onto the returned streams come from the manifest already held in memory.
     *
     * @param addon The installed addon to query
     * @param type The content type
     * @param videoId The video ID
     * @return NetworkResult containing list of streams
     */
    suspend fun getStreamsFromAddon(
        addon: Addon,
        type: String,
        videoId: String
    ): NetworkResult<List<Stream>>

    /**
     * Re-resolves a fresh playable URL for an xtream/stalker item mid-playback. Stalker play URLs
     * carry a single-use/short-TTL create_link token, so a stream that 401s (expired token, session
     * rotated by another device on the same MAC) can often be revived by minting a new link instead
     * of surfacing the fatal error screen.
     *
     * @param videoId an [com.nuvio.tv.core.iptv.XtreamItemRegistry] id ("xtream:acc:kind:streamId")
     * @param forceFresh true on the 401/403/410 recovery path: bypass Stalker's static-cmd
     *   verdict and mint a genuinely new create_link — a static URL that just died would
     *   otherwise be rebuilt byte-identical and replay the failure. Initial plays/zaps leave it
     *   false so unflagged rows keep their zero-request static playback.
     * @return a fresh URL, or null when the id isn't an xtream id / account is gone / resolve failed
     */
    suspend fun refreshIptvStreamUrl(videoId: String, forceFresh: Boolean = false): String?

    /**
     * Same recovery for a TMDB-MATCHED iptv stream — [videoId] is a tmdb/imdb id here, so
     * [refreshIptvStreamUrl] can't help. Matched-lane streams are labeled with the owning
     * account's display name ([addonName]); this re-runs the xtream/stalker matcher for that
     * account and returns the rebuilt stream's fresh URL, preferring the edition whose label
     * equals [streamName]. Null when the label doesn't belong to an iptv account, the matcher
     * finds nothing, or the "fresh" URL is identical to [failedUrl] (stable Xtream URLs — a 401
     * there is an account/provider problem no new link can fix).
     */
    /**
     * Mints the real play link for a matched Stalker source that was listed without one (see
     * XtreamStreamSource's deferred scheme). Returns [url] unchanged when it isn't deferred, or
     * null when the portal won't issue a link.
     */
    suspend fun mintDeferredIptvUrl(url: String): String?

    /**
     * True when [url] is a deferred (not yet minted) matched-source play url - the player and the stream
     * screen mint it ([mintDeferredIptvUrl]) before handing it to an engine.
     */
    fun isDeferredIptvUrl(url: String?): Boolean

    suspend fun refreshMatchedIptvStreamUrl(
        type: String,
        videoId: String,
        season: Int?,
        episode: Int?,
        addonName: String?,
        streamName: String?,
        failedUrl: String
    ): String?

    /**
     * Pause/resume local (installed-plugin) stream search. Upstream gates its local-plugin
     * scraping on this so an IPTV/direct play does not also fire a redundant addon search.
     */
    fun setLocalPluginSearchPaused(paused: Boolean)
}
