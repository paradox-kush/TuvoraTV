package com.nuvio.tv.core.iptv.playback

import com.nuvio.tv.core.iptv.CatchUpDialectWalk
import com.nuvio.tv.core.iptv.CatchUpWinnerStore
import com.nuvio.tv.core.iptv.IptvClientFactory
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.dns.DnsProviderEndpoint
import com.nuvio.tv.core.iptv.stalker.StalkerClient
import com.nuvio.tv.data.local.XtreamAccountStore
import com.nuvio.tv.playback.core.ContainerType
import com.nuvio.tv.playback.core.ApplicationDnsKey
import com.nuvio.tv.playback.core.ContentType
import com.nuvio.tv.playback.core.CrossHostAuthorization
import com.nuvio.tv.playback.core.DeliveryType
import com.nuvio.tv.playback.core.DnsPolicy
import com.nuvio.tv.playback.core.FailureCode
import com.nuvio.tv.playback.core.FailureDomain
import com.nuvio.tv.playback.core.FailurePhase
import com.nuvio.tv.playback.core.PlaybackFailure
import com.nuvio.tv.playback.core.PlaybackProfileId
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.core.ProviderDialectAdvanceEligibility
import com.nuvio.tv.playback.core.ProviderPlaybackResolver
import com.nuvio.tv.playback.core.ProviderPlaybackResolverFactory
import com.nuvio.tv.playback.core.ProviderPlaybackSelection
import com.nuvio.tv.playback.core.ProviderResolutionContext
import com.nuvio.tv.playback.core.ProviderResolutionTrigger
import com.nuvio.tv.playback.core.ProviderSourceType
import com.nuvio.tv.playback.core.RedirectPolicy
import com.nuvio.tv.playback.core.ResolvedPlaybackRequest
import com.nuvio.tv.playback.core.Retryability
import com.nuvio.tv.playback.core.SecretValue
import com.nuvio.tv.playback.core.TlsPolicy
import com.nuvio.tv.playback.wiring.CompatibilityScopeInput
import com.nuvio.tv.playback.wiring.CompatibilityScopeKeyFactory
import com.nuvio.tv.playback.wiring.NavigationPlaybackInput
import com.nuvio.tv.playback.wiring.PlaybackRequestMapper
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun interface ProviderAccountLookup {
    suspend fun find(accountId: String): XtreamAccount?
}

internal fun interface ProviderAccountLookupFactory {
    fun create(profileId: PlaybackProfileId): ProviderAccountLookup
}

internal fun interface ProviderLinkSource {
    suspend fun resolve(
        account: XtreamAccount,
        kind: String,
        streamId: Int,
        forceFresh: Boolean,
    ): ProviderLinkResult
}

/** An M3U channel's live URL and its catch-up settings, as the clean resolver needs them to build a replay. */
internal class M3uChannelCatchUp(val liveUrl: String, val info: com.nuvio.tv.core.iptv.M3uCatchUpInfo) {
    override fun toString(): String = "M3uChannelCatchUp(type=${info.type}, days=${info.days})"
}

/** Looks an M3U channel up by its stream id; null when it is gone or has no catch-up. */
internal fun interface ProviderM3uCatchUpLookup {
    suspend fun find(account: XtreamAccount, streamId: Int): M3uChannelCatchUp?
}

/** An M3U channel's own request headers by stream id; null when it has none (or is gone). Never logged. */
internal fun interface ProviderM3uChannelHeadersLookup {
    suspend fun find(account: XtreamAccount, streamId: Int): com.nuvio.tv.core.iptv.content.M3uChannelHeaders?
}

/**
 * Which User-Agent / Referer / Origin an M3U stream request carries: the channel's own header (from
 * its `#EXTINF` / `#EXTVLCOPT` / `#EXTHTTP` lines) over the playlist's User-Agent override
 * ([com.nuvio.tv.core.iptv.StreamUserAgentPolicy]) over the engine default (null here). Pure.
 */
internal object M3uChannelRequestHeadersPolicy {
    data class Decision(val userAgent: String?, val referer: String?, val origin: String?) {
        override fun toString(): String =
            "Decision(userAgent=${userAgent != null}, referer=${referer != null}, origin=${origin != null})"
    }

    fun decide(
        channel: com.nuvio.tv.core.iptv.content.M3uChannelHeaders?,
        playlistUserAgent: String?,
    ): Decision = Decision(
        userAgent = channel?.userAgent ?: playlistUserAgent,
        referer = channel?.referer,
        origin = channel?.origin,
    )
}

internal sealed interface ProviderLinkResult {
    class Resolved(
        val url: String,
        /** B259: the Stalker session's identity right after the mint; null for every other source. */
        val stalkerIdentity: com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentity? = null,
        /** B275: a Stalker live link that was the channel's static cmd rather than a create_link. */
        val staticLink: Boolean = false,
        /** 12-23: a live Stalker link's channel-list age and last fetch, for a failure report (closed words). */
        val lineupFacts: Map<String, String> = emptyMap(),
    ) : ProviderLinkResult {
        override fun toString(): String = "ProviderLinkResult.Resolved(hasUrl=true)"
    }

    data class Unavailable(val reason: ProviderLinkFailureReason) : ProviderLinkResult
}

/**
 * Why a link could not be minted. [UNREACHABLE] / [TIMED_OUT] (UX340): the provider never answered
 * (refused, unreachable, DNS, timeout), so the viewer is told to check the connection instead of the
 * generic "Live TV playback failed."
 */
internal enum class ProviderLinkFailureReason { SESSION_LIMIT, LINK_FAULT, UNREACHABLE, TIMED_OUT, UNKNOWN }

/** Production resolver factory whose returned owner can read only its captured profile's accounts. */
@Singleton
class IptvProviderPlaybackResolverFactory internal constructor(
    private val accountLookups: ProviderAccountLookupFactory,
    private val links: ProviderLinkSource,
    private val winnerMemory: CatchUpDialectWalk.WinnerMemory,
    private val activeServer: (XtreamAccount) -> XtreamAccount = { it },
    private val panelClock: com.nuvio.tv.core.iptv.PanelClockSource = com.nuvio.tv.core.iptv.PanelClockSource.NONE,
    private val m3uChannels: ProviderM3uCatchUpLookup = ProviderM3uCatchUpLookup { _, _ -> null },
    private val m3uChannelHeaders: ProviderM3uChannelHeadersLookup = ProviderM3uChannelHeadersLookup { _, _ -> null },
    /** UX345: clears the panel breaker for every server of the playlist (the guard's Retry contract). */
    private val breakerReset: (XtreamAccount) -> Unit = com.nuvio.tv.core.iptv.IptvPanelGuard::resetForAccount,
    /** Which Stalker stream identity each playlist's provider accepts; outlives each session's resolver. */
    private val streamIdentities: com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentityPolicy =
        com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentityPolicy.processWide,
) : ProviderPlaybackResolverFactory, com.nuvio.tv.playback.core.ProviderUserRetryPort {

    @Inject
    constructor(
        accountStore: XtreamAccountStore,
        clientFactory: IptvClientFactory,
        winnerStore: CatchUpWinnerStore,
        serverFailover: com.nuvio.tv.core.iptv.PlaylistServerFailover,
        panelClock: com.nuvio.tv.core.iptv.PanelClockSource,
        contentDb: com.nuvio.tv.core.iptv.content.IptvContentDb,
    ) : this(
        accountLookups = ProviderAccountLookupFactory { profileId ->
            val persistedProfileId = profileId.value.toIntOrNull()?.takeIf { it > 0 }
            ProviderAccountLookup { accountId ->
                persistedProfileId?.let { accountStore.findForProfile(it, accountId) }
            }
        },
        links = ProviderLinkSource { account, kind, streamId, forceFresh ->
            val client = clientFactory.clientFor(account)
            val url = client.resolveStreamUrl(account, kind, streamId, forceFresh)
            if (!url.isNullOrBlank()) {
                // B259: the session's identity right after the mint, for the stream request's headers.
                val identity = (client as? StalkerClient)?.let { stalker ->
                    try {
                        stalker.streamIdentity(account)
                    } catch (_: Exception) {
                        null
                    }
                }
                val staticLink = kind == "live" && (client as? StalkerClient)?.lastLiveLinkWasStatic(account) == true
                ProviderLinkResult.Resolved(
                    url, identity, staticLink,
                    lineupFacts = if (kind == "live") (client as? StalkerClient)?.lineupFacts(account).orEmpty() else emptyMap(),
                )
            } else {
                val reason = when (client.lastResolveError) {
                    StalkerClient.SESSION_LIMIT_MESSAGE -> ProviderLinkFailureReason.SESSION_LIMIT
                    StalkerClient.LINK_FAULT_MESSAGE -> ProviderLinkFailureReason.LINK_FAULT
                    StalkerClient.UNREACHABLE_MESSAGE -> ProviderLinkFailureReason.UNREACHABLE
                    else -> ProviderLinkFailureReason.UNKNOWN
                }
                ProviderLinkResult.Unavailable(reason)
            }
        },
        winnerMemory = winnerStore,
        activeServer = serverFailover::activeAccount,
        panelClock = panelClock,
        m3uChannels = ProviderM3uCatchUpLookup { account, streamId ->
            contentDb.channelRow(account.id, streamId)?.let { row ->
                row.catchUp?.let { M3uChannelCatchUp(row.url, it) }
            }
        },
        m3uChannelHeaders = ProviderM3uChannelHeadersLookup { account, streamId ->
            contentDb.channelRow(account.id, streamId)?.headers
        },
    )

    /**
     * UX345: the provider died, the reconnect's create_link failed twice and opened the panel breaker
     * for 30 s; the viewer restarted nothing, the provider came back, and the FIRST Retry was refused
     * by the breaker without contacting the portal ("Live TV playback failed."), while a later press
     * (after the window) worked. A viewer's Retry means "contact the provider now", exactly like every
     * other Retry affordance, so it clears the breaker of the playlist it is about to mint from.
     */
    override suspend fun beforeUserRetry(
        profileId: PlaybackProfileId,
        selection: com.nuvio.tv.playback.core.ProviderPlaybackSelection,
    ) {
        val account = accountLookups.create(profileId).find(selection.accountId.value) ?: return
        breakerReset(account)
    }

    override fun create(profileId: PlaybackProfileId): ProviderPlaybackResolver =
        IptvProviderPlaybackResolver(
            accounts = accountLookups.create(profileId),
            links = links,
            winnerMemory = winnerMemory,
            activeServer = activeServer,
            panelClock = panelClock,
            m3uChannels = m3uChannels,
            streamIdentities = streamIdentities,
            m3uChannelHeaders = m3uChannelHeaders,
        )
}

/**
 * Production bridge from an opaque clean-player selection to the existing IPTV source APIs.
 *
 * It performs no media probe. The owning [com.nuvio.tv.playback.core.PlaybackSession] invokes this
 * port only after its release barrier, so Stalker create_link and catch-up dialect URLs cannot be
 * minted while the previous channel still owns the provider connection.
 */
class IptvProviderPlaybackResolver internal constructor(
    private val accounts: ProviderAccountLookup,
    private val links: ProviderLinkSource,
    winnerMemory: CatchUpDialectWalk.WinnerMemory,
    /** Step 0.3: the playlist on its ACTIVE server — catch-up replays from there, never failing over. */
    private val activeServer: (XtreamAccount) -> XtreamAccount = { it },
    private val panelClock: com.nuvio.tv.core.iptv.PanelClockSource = com.nuvio.tv.core.iptv.PanelClockSource.NONE,
    private val m3uChannels: ProviderM3uCatchUpLookup = ProviderM3uCatchUpLookup { _, _ -> null },
    /** Per-playlist Stalker stream identity (IDENTITY, or NEUTRAL once the provider refused the MAG box). */
    private val streamIdentities: com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentityPolicy =
        com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentityPolicy.processWide,
    private val m3uChannelHeaders: ProviderM3uChannelHeadersLookup = ProviderM3uChannelHeadersLookup { _, _ -> null },
) : ProviderPlaybackResolver {

    private val mapper = PlaybackRequestMapper()
    /** One resolver per playback session: its tunes never share state with another session's. */
    private val sessionKey = nextSessionKey.incrementAndGet()
    private val catchUpWalk = CatchUpDialectWalk(winnerMemory)
    private val resolutionMutex = Mutex()
    private val activeCatchUpByAccount = mutableMapOf<String, ActiveCatchUp>()
    private val activeM3uCatchUpByAccount = mutableMapOf<String, ActiveM3uCatchUp>()

    override suspend fun resolve(
        selection: ProviderPlaybackSelection,
        context: ProviderResolutionContext,
    ): PlaybackResult<ResolvedPlaybackRequest> = try {
        resolutionMutex.withLock { resolveSerialized(selection, context) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        unavailable(deterministic = false)
    }

    override suspend fun remintSkipsSpacing(
        selection: ProviderPlaybackSelection,
        context: ProviderResolutionContext,
    ): Boolean = try {
        val account = accounts.find(selection.accountId.value)
        account != null && account.sourceType == XtreamAccount.SOURCE_STALKER &&
            selection.contentType == ContentType.LIVE &&
            streamIdentities.switchesOnRemint(
                playlistId = account.id,
                contentKey = selection.contentKey.value,
                trigger = context.trigger,
                previousFailure = context.previousFailure?.code,
                hasUserAgentOverride = com.nuvio.tv.core.iptv.StreamUserAgentPolicy.resolve(account) != null,
                sessionKey = sessionKey,
            )
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    override fun onPlaybackStarted(selection: ProviderPlaybackSelection) {
        if (selection.sourceType != ProviderSourceType.STALKER || selection.contentType != ContentType.LIVE) return
        streamIdentities.onPlaybackStarted(selection.accountId.value, selection.contentKey.value, sessionKey)
    }

    private suspend fun resolveSerialized(
        selection: ProviderPlaybackSelection,
        context: ProviderResolutionContext,
    ): PlaybackResult<ResolvedPlaybackRequest> {
        val account = accounts.find(selection.accountId.value)
            ?: return unavailable(deterministic = true)
        if (!account.availableOnDevice || !account.matches(selection.sourceType) || !account.enables(selection.contentType)) {
            return unavailable(deterministic = true)
        }
        val streamId = validatedStreamId(selection) ?: return unavailable(deterministic = true)

        return if (selection.contentType == ContentType.CATCH_UP) {
            resolveCatchUp(account, selection, streamId, context)
        } else {
            resolveLiveOrVod(account, selection, streamId, context)
        }
    }

    private suspend fun resolveLiveOrVod(
        account: XtreamAccount,
        selection: ProviderPlaybackSelection,
        streamId: Int,
        context: ProviderResolutionContext,
    ): PlaybackResult<ResolvedPlaybackRequest> {
        val kind = if (selection.contentType == ContentType.LIVE) "live" else "movie"
        // Bounded (BoundedLoad, LIVE_RESOLVE 20 s): a portal that never answers create_link — or trickles
        // it — used to hold the session in REQUEST_RESOLUTION, a spinner over black, for as long as the
        // viewer waited. A stall ends as the same retryable "unavailable" a null link gives; the work runs
        // detached, so the serialization mutex is released at the deadline even if the call ignores
        // cancellation.
        val bounded = com.nuvio.tv.core.iptv.BoundedLoad.run(
            surface = com.nuvio.tv.core.iptv.LoadSurface.LIVE_RESOLVE,
            isEmpty = { it is ProviderLinkResult.Unavailable },
            report = mapOf("source_type" to account.sourceType, "kind" to kind),
        ) {
            links.resolve(
                account = account,
                kind = kind,
                streamId = streamId,
                forceFresh = context.trigger != ProviderResolutionTrigger.INITIAL,
            )
        }
        return when (
            val link = bounded.valueOrNull() ?: ProviderLinkResult.Unavailable(
                (bounded as? com.nuvio.tv.core.iptv.LoadOutcome.Failed)?.let(ProviderLinkFailurePolicy::reasonOfFailure)
                    ?: ProviderLinkFailureReason.UNKNOWN,
            )
        ) {
            is ProviderLinkResult.Resolved -> mapped(
                account, selection, link.url, dialect = null, link.stalkerIdentity, context,
                channelHeaders = channelHeadersFor(account, selection, streamId),
                staticLink = link.staticLink,
                lineupFacts = link.lineupFacts,
            )
            is ProviderLinkResult.Unavailable -> unavailable(link.reason)
        }
    }

    private suspend fun resolveCatchUp(
        account: XtreamAccount,
        selection: ProviderPlaybackSelection,
        streamId: Int,
        context: ProviderResolutionContext,
    ): PlaybackResult<ResolvedPlaybackRequest> {
        if (selection.sourceType == ProviderSourceType.M3U && account.isM3UBacked()) {
            return resolveM3uCatchUp(account, selection, streamId, context)
        }
        if (selection.sourceType != ProviderSourceType.XTREAM || account.sourceType != XtreamAccount.SOURCE_XTREAM) {
            return unavailable(deterministic = true)
        }
        val window = selection.catchUpWindow ?: return unavailable(deterministic = true)
        val request = CatchUpDialectWalk.Request(
            accountId = account.id,
            baseUrl = activeServer(account).baseUrl,
            username = account.username,
            password = account.password,
            streamId = streamId,
            startMs = window.startEpochMs,
            endMs = window.endEpochMs,
            preferM3u8 = account.preferM3u8CatchUp,
            // B117: panel-local start (measured clock pair + manual correction), as the guide's replays.
            serverOffsetMs = com.nuvio.tv.core.iptv.XtreamCatchUp.replayOffsetMs(
                panelClock.offsetMs(account), account.catchUpCorrectionMinutes,
            ),
        )
        val key = CatchUpSelectionKey(selection)
        val previous = activeCatchUpByAccount[account.id]
        val step = if (
            context.previousFailure?.dialectAdvanceEligibility ==
            ProviderDialectAdvanceEligibility.TRANSPORT_OR_DEMUX_FAILURE
        ) {
            if (previous == null || previous.key != key || previous.request != request) {
                return unavailable(deterministic = false)
            }
            catchUpWalk.onFailure(previous.attempt.token, CatchUpDialectWalk.FailureKind.TRANSPORT)
        } else {
            // Decoder/render/audio/DRM handoff may remint, but it must keep the same dialect.
            catchUpWalk.begin(request)
        }
        return when (step) {
            is CatchUpDialectWalk.Step.Next -> {
                activeCatchUpByAccount[account.id] = ActiveCatchUp(key, request, step.attempt)
                mapped(account, selection, step.attempt.url, step.attempt.dialect)
            }
            CatchUpDialectWalk.Step.Done,
            CatchUpDialectWalk.Step.Stale,
            CatchUpDialectWalk.Step.Unavailable,
            -> {
                activeCatchUpByAccount.remove(account.id)
                unavailable(deterministic = false)
            }
        }
    }

    /**
     * M3U replay: the playlist's own style builds the link ([com.nuvio.tv.core.iptv.M3uCatchUp]); a
     * transport-shaped failure moves to the next candidate, anything else keeps the link it has. There
     * is no panel to ask, so the playlist's correction minutes are the whole clock offset.
     */
    private suspend fun resolveM3uCatchUp(
        account: XtreamAccount,
        selection: ProviderPlaybackSelection,
        streamId: Int,
        context: ProviderResolutionContext,
    ): PlaybackResult<ResolvedPlaybackRequest> {
        val window = selection.catchUpWindow ?: return unavailable(deterministic = true)
        val key = CatchUpSelectionKey(selection)
        val previous = activeM3uCatchUpByAccount[account.id]?.takeIf { it.key == key }
        if (
            context.previousFailure?.dialectAdvanceEligibility ==
            ProviderDialectAdvanceEligibility.TRANSPORT_OR_DEMUX_FAILURE
        ) {
            if (previous == null) return unavailable(deterministic = false)
            if (previous.index + 1 >= previous.urls.size) {
                activeM3uCatchUpByAccount.remove(account.id)
                return unavailable(deterministic = false)
            }
            previous.index++
            return mapped(account, selection, previous.urls[previous.index], dialect = null, channelHeaders = channelHeadersFor(account, selection, streamId))
        }
        if (previous != null) {
            return mapped(account, selection, previous.urls[previous.index], dialect = null, channelHeaders = channelHeadersFor(account, selection, streamId))
        }

        val channel = m3uChannels.find(account, streamId) ?: return unavailable(deterministic = true)
        val nowMs = System.currentTimeMillis()
        val windowEnd = com.nuvio.tv.core.contracts.CatchUpContinuationPolicy.replayWindowEndMs(
            com.nuvio.tv.core.contracts.CatchUpContinuationPolicy.Programme(window.startEpochMs, window.endEpochMs), nowMs,
        )
        val offsetMs = account.catchUpOffsetMs ?: 0L
        val primary = com.nuvio.tv.core.iptv.M3uCatchUp.build(
            channel.info, channel.liveUrl, window.startEpochMs, windowEnd, nowMs, offsetMs,
        ) ?: return unavailable(deterministic = true)
        val urls = listOf(primary) + com.nuvio.tv.core.iptv.M3uCatchUp.alternatives(
            url = primary,
            offsetMs = offsetMs,
            showMinutes = (window.endEpochMs - window.startEpochMs) / 60_000L,
            airedMinutes = if (window.endEpochMs > nowMs) (nowMs - window.startEpochMs) / 60_000L else null,
        )
        activeM3uCatchUpByAccount[account.id] = ActiveM3uCatchUp(key, urls)
        return mapped(account, selection, primary, dialect = null, channelHeaders = channelHeadersFor(account, selection, streamId))
    }

    /** An M3U live / replay channel's own headers; nothing for VOD rows or the panel source types. */
    private suspend fun channelHeadersFor(
        account: XtreamAccount,
        selection: ProviderPlaybackSelection,
        streamId: Int,
    ): com.nuvio.tv.core.iptv.content.M3uChannelHeaders? {
        if (selection.sourceType != ProviderSourceType.M3U || !account.isM3UBacked()) return null
        if (selection.contentType != ContentType.LIVE && selection.contentType != ContentType.CATCH_UP) return null
        return try {
            m3uChannelHeaders.find(account, streamId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A lookup that fails plays with the playlist-level request, as before per-channel headers.
            null
        }
    }

    private fun mapped(
        account: XtreamAccount,
        selection: ProviderPlaybackSelection,
        url: String,
        dialect: CatchUpDialectWalk.Dialect?,
        stalkerIdentity: com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentity? = null,
        context: ProviderResolutionContext? = null,
        channelHeaders: com.nuvio.tv.core.iptv.content.M3uChannelHeaders? = null,
        staticLink: Boolean = false,
        lineupFacts: Map<String, String> = emptyMap(),
    ): PlaybackResult<ResolvedPlaybackRequest> {
        if (url.isBlank()) return unavailable(deterministic = true)
        val declared = declaredTransport(selection, dialect)
        val channelRequest = M3uChannelRequestHeadersPolicy.decide(
            channel = channelHeaders,
            playlistUserAgent = com.nuvio.tv.core.iptv.StreamUserAgentPolicy.resolve(account),
        )
        val userAgentOverride = channelRequest.userAgent
        // B259: the portal identity only ever goes to the portal host (credentials origin-bound, enforced
        // per hop); everywhere else, and by default, the plain pre-1.21.3 request.
        val stalkerHeaders = if (account.sourceType == XtreamAccount.SOURCE_STALKER) {
            // Live: the pre-1.21.3 request by default; the portal identity on the re-mint after the
            // provider refused that request at open, and on every tune once the identity has played.
            // VOD and catch-up: always the pre-1.21.3 request.
            val streamIdentity = context?.takeIf { selection.contentType == ContentType.LIVE }?.let {
                streamIdentities.identityFor(
                    playlistId = account.id,
                    contentKey = selection.contentKey.value,
                    trigger = it.trigger,
                    previousFailure = it.previousFailure?.code,
                    hasUserAgentOverride = userAgentOverride != null,
                    onPortalHost = stalkerIdentity != null &&
                        com.nuvio.tv.core.iptv.stalker.StalkerStreamHeaderPolicy.isPortalHost(url, stalkerIdentity.portalBase),
                    sessionKey = sessionKey,
                )
            } ?: com.nuvio.tv.core.iptv.stalker.StalkerStreamIdentityPolicy.StreamIdentity.NEUTRAL
            com.nuvio.tv.core.iptv.stalker.StalkerStreamHeaderPolicy.decide(
                streamUrl = url,
                identity = stalkerIdentity,
                userAgentOverride = userAgentOverride,
                streamIdentity = streamIdentity,
            )
        } else {
            null
        }
        if (selection.contentType == ContentType.LIVE) {
            // B275: the failure report's Stalker categories for this tune (an empty map clears a previous channel's).
            com.nuvio.tv.core.iptv.stalker.StalkerFailureContext.set(
                if (stalkerHeaders != null) {
                    com.nuvio.tv.core.iptv.stalker.StalkerFailureFactsPolicy.facts(
                        profile = stalkerHeaders.profile,
                        staticUrl = staticLink,
                        remint = context != null && context.trigger != ProviderResolutionTrigger.INITIAL,
                        portalBase = stalkerIdentity?.portalBase,
                        streamUrl = url,
                    ) + lineupFacts
                } else {
                    emptyMap()
                },
            )
        }
        val dnsPolicy = account.cleanDnsPolicy()
        val mapped = mapper.map(
            NavigationPlaybackInput(
                url = url,
                headers = stalkerHeaders?.headers.orEmpty(),
                userAgent = stalkerHeaders?.userAgent ?: userAgentOverride,
                // Only an M3U channel sets these (Stalker's Referer/Origin stay origin-bound).
                referer = channelRequest.referer,
                origin = channelRequest.origin,
                originBoundHeaders = stalkerHeaders?.originBound,
                redirectPolicy = RedirectPolicy.FOLLOW,
                crossHostAuthorization = CrossHostAuthorization.STRIP,
                tlsPolicy = TlsPolicy.PLATFORM_DEFAULT,
                dnsPolicy = dnsPolicy,
                applicationDnsKey = account.dnsProvider
                    .takeIf { dnsPolicy == DnsPolicy.SHARED_APPLICATION_RESOLVER }
                    ?.let(::ApplicationDnsKey),
                network = ProviderLinkReusePolicy.network(selection.sourceType, selection.contentType),
                contentType = selection.contentType,
                contentKey = SecretValue(selection.contentKey.value),
                providerConnectionLimit = selection.providerConnectionLimit,
                providerDeclaredDelivery = declared.first,
                providerDeclaredContainer = declared.second,
                existingEvidence = selection.declaredEvidence,
            ),
        )
        val compatibilityScopeKey = CompatibilityScopeKeyFactory.create(
            CompatibilityScopeInput(
                providerScope = account.connectionIdentityScope(),
                streamScope = selection.streamIdentityScope(),
                contentType = selection.contentType,
                delivery = mapped.evidence.delivery?.value,
                container = mapped.evidence.container?.value,
                videoCodec = mapped.evidence.videoCodec?.value,
                audioCodec = mapped.evidence.audioCodec?.value,
            ),
        )
        return PlaybackResult.Success(
            ResolvedPlaybackRequest(
                request = mapped.request,
                summary = mapped.request.summary(),
                evidence = mapped.evidence,
                compatibilityScopeKey = compatibilityScopeKey,
            ),
        )
    }

    private fun declaredTransport(
        selection: ProviderPlaybackSelection,
        dialect: CatchUpDialectWalk.Dialect?,
    ): Pair<DeliveryType?, ContainerType?> = when {
        dialect?.container == CatchUpDialectWalk.Container.TS ->
            DeliveryType.RAW_TRANSPORT_STREAM to ContainerType.MPEG_TS
        dialect?.container == CatchUpDialectWalk.Container.M3U8 -> DeliveryType.HLS to null
        dialect != null -> null to null
        selection.sourceType == ProviderSourceType.XTREAM && selection.contentType == ContentType.LIVE ->
            DeliveryType.RAW_TRANSPORT_STREAM to ContainerType.MPEG_TS
        selection.sourceType == ProviderSourceType.XTREAM && selection.contentType == ContentType.VOD ->
            DeliveryType.PROGRESSIVE to ContainerType.MP4
        else -> null to null
    }

    private companion object {
        val nextSessionKey = java.util.concurrent.atomic.AtomicLong()
    }

    private fun validatedStreamId(selection: ProviderPlaybackSelection): Int? {
        val streamId = selection.itemId.value.toIntOrNull()?.takeIf { it > 0 } ?: return null
        val parsed = XtreamItemRegistry.parseId(selection.contentKey.value) ?: return null
        if (parsed.accountId != selection.accountId.value) return null
        val expectedKind = if (selection.contentType == ContentType.VOD) "vod" else "live"
        if (parsed.kind != expectedKind) return null
        val exact = parsed.streamId == streamId.toString()
        val catchUp = selection.catchUpWindow?.let { window ->
            parsed.streamId == "${streamId}r${window.startEpochMs / 60_000L}"
        } == true
        return streamId.takeIf { exact || catchUp }
    }

    private fun XtreamAccount.matches(source: ProviderSourceType): Boolean = when (source) {
        ProviderSourceType.XTREAM -> sourceType == XtreamAccount.SOURCE_XTREAM
        ProviderSourceType.M3U -> isM3UBacked()
        ProviderSourceType.STALKER -> sourceType == XtreamAccount.SOURCE_STALKER
    }

    private fun XtreamAccount.enables(contentType: ContentType): Boolean = when (contentType) {
        ContentType.LIVE, ContentType.CATCH_UP -> typeEnabled(XtreamAccount.TYPE_LIVE)
        ContentType.VOD -> typeEnabled(XtreamAccount.TYPE_MOVIES)
    }

    private fun XtreamAccount.isM3UBacked(): Boolean =
        sourceType == XtreamAccount.SOURCE_URL || sourceType == XtreamAccount.SOURCE_FILE

    private fun XtreamAccount.cleanDnsPolicy(): DnsPolicy =
        if (DnsProviderEndpoint.forProvider(dnsProvider) != null) {
            DnsPolicy.SHARED_APPLICATION_RESOLVER
        } else {
            DnsPolicy.SYSTEM
        }

    /** Mirrors [XtreamAccount.sameConnectionAs] without retaining or exposing its raw components. */
    private fun XtreamAccount.connectionIdentityScope(): String = exactScope(
        sourceType,
        baseUrl,
        username,
        password,
        portalUrl,
        macAddress,
        stalkerUsername,
        stalkerPassword,
        serialNumber,
        deviceId,
        sendDeviceId.toString(),
        deviceId2,
        deviceIdMode,
        signature,
        stbModel,
        hwVersion,
    )

    private fun ProviderPlaybackSelection.streamIdentityScope(): String = exactScope(
        itemId.value,
        contentKey.value,
    )

    /** Length framing prevents distinct provider values from colliding before the SHA-256 boundary. */
    private fun exactScope(vararg components: String): String = buildString {
        components.forEach { component ->
            append(component.length)
            append(':')
            append(component)
        }
    }

    private fun unavailable(reason: ProviderLinkFailureReason): PlaybackResult.Failure = when (reason) {
        ProviderLinkFailureReason.SESSION_LIMIT -> PlaybackResult.Failure(
            PlaybackFailure(
                code = FailureCode.PROVIDER_CONNECTION_LIMIT,
                domain = FailureDomain.AUTHORIZATION_PROVIDER_LIMIT,
                phase = FailurePhase.REQUEST_RESOLUTION,
                retryability = Retryability.FATAL,
                deterministic = true,
            ),
        )
        ProviderLinkFailureReason.LINK_FAULT -> unavailable(deterministic = true)
        // UX340: the same terminal, non-deterministic failure as UNKNOWN (the reconnect loop treats it
        // identically), with a code that says the provider could not be reached. No host crosses.
        ProviderLinkFailureReason.UNREACHABLE -> unreachable(FailureCode.NETWORK_UNREACHABLE)
        ProviderLinkFailureReason.TIMED_OUT -> unreachable(FailureCode.NETWORK_TIMEOUT)
        ProviderLinkFailureReason.UNKNOWN -> unavailable(deterministic = false)
    }

    private fun unreachable(code: FailureCode): PlaybackResult.Failure = PlaybackResult.Failure(
        PlaybackFailure(
            code = code,
            domain = FailureDomain.NETWORK,
            phase = FailurePhase.REQUEST_RESOLUTION,
            retryability = Retryability.FATAL,
            deterministic = false,
        ),
    )

    private fun unavailable(deterministic: Boolean): PlaybackResult.Failure = PlaybackResult.Failure(
        PlaybackFailure(
            code = FailureCode.UNKNOWN,
            domain = FailureDomain.UNKNOWN,
            phase = FailurePhase.REQUEST_RESOLUTION,
            retryability = Retryability.FATAL,
            deterministic = deterministic,
        ),
    )

    private class CatchUpSelectionKey(selection: ProviderPlaybackSelection) {
        private val accountId = selection.accountId.value
        private val itemId = selection.itemId.value
        private val contentKey = selection.contentKey.value
        private val start = selection.catchUpWindow?.startEpochMs
        private val end = selection.catchUpWindow?.endEpochMs

        override fun equals(other: Any?): Boolean = other is CatchUpSelectionKey &&
            accountId == other.accountId && itemId == other.itemId && contentKey == other.contentKey &&
            start == other.start && end == other.end

        override fun hashCode(): Int {
            var result = accountId.hashCode()
            result = 31 * result + itemId.hashCode()
            result = 31 * result + contentKey.hashCode()
            result = 31 * result + (start?.hashCode() ?: 0)
            result = 31 * result + (end?.hashCode() ?: 0)
            return result
        }
        override fun toString(): String = "CatchUpSelectionKey([REDACTED])"
    }

    private class ActiveM3uCatchUp(val key: CatchUpSelectionKey, val urls: List<String>, var index: Int = 0)

    private data class ActiveCatchUp(
        val key: CatchUpSelectionKey,
        val request: CatchUpDialectWalk.Request,
        val attempt: CatchUpDialectWalk.Attempt,
    ) {
        override fun toString(): String = "ActiveCatchUp(key=$key, hasRequest=true, hasAttempt=true)"
    }
}

/**
 * UX340: a link fetch that THREW (rather than returned "no link") is classified by the exception TYPE
 * only — never its message, which can name the host. "Never answered" (refused, unreachable, DNS,
 * connect/read timeout) or our own stall deadline are network failures; anything else stays UNKNOWN.
 */
internal object ProviderLinkFailurePolicy {
    fun reasonOfFailure(failed: com.nuvio.tv.core.iptv.LoadOutcome.Failed): ProviderLinkFailureReason = when {
        failed.timedOut -> ProviderLinkFailureReason.TIMED_OUT
        else -> reasonOfError(failed.error)
    }

    fun reasonOfError(error: Throwable?): ProviderLinkFailureReason {
        var cause = error
        var depth = 0
        while (cause != null && depth < 8) {
            when (cause) {
                // UX345: the open breaker refused without contacting the provider — because the
                // provider has not been answering. Same sentence as a refused connection.
                is com.nuvio.tv.core.iptv.PanelHostFastFailException,
                is com.nuvio.tv.core.iptv.PanelHostFastFailIOException,
                -> return ProviderLinkFailureReason.UNREACHABLE
                is java.net.SocketTimeoutException -> return ProviderLinkFailureReason.TIMED_OUT
                is java.net.ConnectException,
                is java.net.NoRouteToHostException,
                is java.net.PortUnreachableException,
                is java.net.UnknownHostException,
                -> return ProviderLinkFailureReason.UNREACHABLE
            }
            cause = cause.cause
            depth++
        }
        return ProviderLinkFailureReason.UNKNOWN
    }
}
