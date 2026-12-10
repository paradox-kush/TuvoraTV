package com.nuvio.tv.core.iptv

import com.posthog.PostHog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * THE loading rule for IPTV and Live TV on TV (repo-root CLAUDE.md, "every loading state has a deadline
 * and a terminal outcome"). The TV twin of NuvioMobile's `features/iptv/BoundedLoad.kt` — same behaviour,
 * hand-ported (TV is its own codebase).
 *
 * Why it exists: "Live TV spins forever" was fixed three times, one path at a time — B76 (Stalker lineup),
 * 10-08 (direct-source autoplay never settling), 10-09 (a channel that failed to open reconnecting
 * forever) — and came back a fourth time as an IPTV page waiting on a provider that trickled bytes. Each
 * fix closed one path; the cause stayed: any loading flag could be switched on with nothing guaranteeing
 * it ever switched off, and a failure was often read as "empty".
 *
 * The invariants, all enforced here (and by ArchitectureTest R7, which forbids entering a loading state
 * anywhere else in the IPTV / Live TV packages):
 *  1. Every load ends: [LoadStatus.Loaded], [LoadStatus.Empty] or [LoadStatus.Failed]. A failure is never Empty.
 *  2. A load that makes no progress for its surface's [LoadSurface.stallMs] ends as Failed(timedOut) — a stall
 *     deadline, not a total one, so a big but healthy playlist import keeps going while it reports progress.
 *  3. [LoadStatus.Loading] carries its own deadline, so the UI ends the wait at it even if the work never
 *     returns (a blocking call that ignores cancellation) — see [BoundedLoad.effectiveAt].
 *  4. Every page-level outcome is reported (`iptv_load`), so a regression shows up in PostHog within a day.
 */
enum class LoadSurface(val key: String, val stallMs: Long, val reportsEveryOutcome: Boolean, val reportsEmpty: Boolean = false) {
    /** The IPTV page's category list (the Live guide's category column included). For M3U/Stalker this
     *  is the playlist import itself. */
    HUB_CATEGORIES("hub_categories", 25_000L, reportsEveryOutcome = true),
    /** One category row on the IPTV page. Only failures are reported (a visit loads dozens). */
    HUB_ROW("hub_row", 20_000L, reportsEveryOutcome = false, reportsEmpty = true),
    /**
     * The Live guide's channel list. Usually the WHOLE lineup ("All channels" is the default view, one
     * un-paged get_live_streams), so it gets the page's 25 s rather than a row's 20 s. Failures only.
     */
    GUIDE_CHANNELS("guide_channels", 25_000L, reportsEveryOutcome = false),
    /** Resolving a channel's stream URL to play it (Stalker create_link, an M3U lookup). Every zap
     *  resolves, so only failures are reported; a started channel is already a playback event. */
    LIVE_RESOLVE("live_resolve", 20_000L, reportsEveryOutcome = false),
    /** IPTV settings: hidden items, content categories, setup-code preview, phone pairing. */
    /** The IPTV hub's Movies/Series search inside one playlist. Every query would report, so only failures do. */
    HUB_SEARCH("hub_search", 20_000L, reportsEveryOutcome = false),
    SETTINGS("settings", 25_000L, reportsEveryOutcome = false),
    /**
     * A manual "Refresh now" of one playlist (UX179). A big M3U or catalog legitimately takes minutes, so this is a
     * STALL deadline fed by import progress; past it the screen stops waiting (the rebuild keeps going behind it).
     */
    PLAYLIST_REFRESH("playlist_refresh", 90_000L, reportsEveryOutcome = true),
    /** Starting a live pause / rewind buffer: the first playable piece (or a Failed the viewer can Retry). */
    LIVE_PAUSE("live_pause", 20_000L, reportsEveryOutcome = true),
    /** UX275: the focused channel's catch-up history (get_simple_data_table) behind a past guide window. Failures only. */
    GUIDE_HISTORY("guide_history", 20_000L, reportsEveryOutcome = false),
    /**
     * B134: one Xtream `get_series_info` call behind a series' sources or episode list. Failures only: a TMDB title
     * fans out to one call per matched edition. The report carries `path` and `source_type`; `error_type` is
     * `http_<status>` or the exception type, never a host or message.
     */
    SERIES_INFO("series_info", 20_000L, reportsEveryOutcome = false),
    /** F5 "Shows in the guide": a programme search of the stored guide (local reads only). Failures only. */
    GUIDE_SEARCH("guide_search", 15_000L, reportsEveryOutcome = false),
    /**
     * B256: one live viewing's terminal outcome (a channel that played and then failed, or a wait the
     * session never ended). Not a [run] surface: the playback owner reports it through [BoundedLoad.report]
     * once per incident ([com.nuvio.tv.playback.live.LivePlaybackOutcomePolicy]). Failures only.
     * [stallMs] mirrors the policy's WAIT_BACKSTOP_MS (4 x the 90 s tune deadline).
     */
    LIVE_PLAYBACK("live_playback", 360_000L, reportsEveryOutcome = false),
    /**
     * One multiview tile's open: ends in a picture (Loaded) or a typed failure within [stallMs] of no
     * progress. Reported by [com.nuvio.tv.core.multiview.TileLoadBounds] through [BoundedLoad.report] /
     * [BoundedLoad.reportLoaded]; every outcome, so the share of tiles that open at all is a number.
     */
    MULTIVIEW_TILE("multiview_tile", 20_000L, reportsEveryOutcome = true),
    /**
     * One Ask turn (core/assistant, PATTERN 2.2): the model's stream and its tool calls. A STALL deadline (25 s with no
     * stream event or tool reply -> Failed(stalled)) restarted by every event; the 120 s whole-turn cap sits on top of it
     * in the assistant's own policy. Not IPTV content; failures only.
     */
    ASSISTANT_TURN("assistant_turn", 25_000L, reportsEveryOutcome = false),
    /** One Ask DEVICE tool call (titles, watch data, stored guide): 15 s, then the tool returns what it has. Failures only. */
    ASSISTANT_DEVICE_TOOL("assistant_device_tool", 15_000L, reportsEveryOutcome = false),
    /**
     * One call to the Ask pairing relay (assistant_pairing_create / take, PAIRING_CONTRACT 2): a single short RPC, so a
     * 20 s whole-call bound. The 5-minute pairing wait itself is PairingWaitPolicy's, against expires_at. Failures only.
     */
    ASSISTANT_PAIRING("assistant_pairing", 20_000L, reportsEveryOutcome = false),
    /** Settings › Account › Signed-in devices (core/devices): one list_my_sessions call. Not IPTV content; failures only. */
    SIGNED_IN_DEVICES("signed_in_devices", 20_000L, reportsEveryOutcome = false),
}

sealed interface LoadStatus {
    data object Idle : LoadStatus

    /** In flight. Shown as failed at [deadlineAtMs] whatever the work does ([BoundedLoad.effectiveAt]).
     *  Built only by [BoundedLoad] (ArchitectureTest R7). */
    class Loading internal constructor(val startedAtMs: Long, val deadlineAtMs: Long) : LoadStatus {
        override fun equals(other: Any?): Boolean =
            other is Loading && other.startedAtMs == startedAtMs && other.deadlineAtMs == deadlineAtMs
        override fun hashCode(): Int = 31 * startedAtMs.hashCode() + deadlineAtMs.hashCode()
        override fun toString(): String = "Loading(startedAtMs=$startedAtMs, deadlineAtMs=$deadlineAtMs)"
    }

    data object Loaded : LoadStatus
    data object Empty : LoadStatus

    /** [timedOut] = the deadline passed (stalled provider), as opposed to a request that failed outright. */
    data class Failed(val timedOut: Boolean) : LoadStatus
}

sealed interface LoadOutcome<out T> {
    val status: LoadStatus

    data class Loaded<T>(val value: T) : LoadOutcome<T> {
        override val status: LoadStatus get() = LoadStatus.Loaded
    }

    data class Empty<T>(val value: T) : LoadOutcome<T> {
        override val status: LoadStatus get() = LoadStatus.Empty
    }

    data class Failed(val error: Throwable?, val timedOut: Boolean) : LoadOutcome<Nothing> {
        override val status: LoadStatus get() = LoadStatus.Failed(timedOut)
    }

    fun valueOrNull(): T? = when (this) {
        is Loaded -> value
        is Empty -> value
        is Failed -> null
    }
}

/** A load that hit its stall deadline. Classified like any unreachable provider ([IptvLoadFailurePolicy]). */
class IptvLoadTimeoutException(surface: LoadSurface, stallMs: Long) :
    RuntimeException("timed out after ${stallMs / 1000}s without progress (${surface.key})")

object BoundedLoad {
    /** Test seam: shortens every stall deadline so a real-time test can watch a load end quickly. */
    @Volatile internal var stallOverrideMsForTests: Long? = null

    /** The clock the UI-facing deadlines on [LoadStatus.Loading] are stamped with (not the run() windows). */
    @Volatile internal var clock: () -> Long = { System.currentTimeMillis() }

    /** Where `iptv_load` goes. TV's analytics path is PostHog directly (see EpgTelemetry); a test swaps it. */
    @Volatile internal var sink: (String, Map<String, Any>) -> Unit = { event, properties ->
        PostHog.capture(event = event, properties = properties)
    }

    private val reportedFailures = mutableMapOf<LoadSurface, Int>()
    private const val MAX_FAILURE_REPORTS_PER_SURFACE = 10

    internal fun resetReportsForTests() = synchronized(reportedFailures) { reportedFailures.clear() }

    fun stallMs(surface: LoadSurface): Long = stallOverrideMsForTests ?: surface.stallMs

    /** The status to publish when a load starts. */
    fun begin(surface: LoadSurface, nowMs: Long = clock()): LoadStatus.Loading =
        LoadStatus.Loading(startedAtMs = nowMs, deadlineAtMs = nowMs + stallMs(surface))

    /** Progress pushes a Loading status's deadline out; any other status is returned unchanged. */
    fun progressed(status: LoadStatus, surface: LoadSurface, nowMs: Long = clock()): LoadStatus =
        if (status is LoadStatus.Loading) LoadStatus.Loading(status.startedAtMs, nowMs + stallMs(surface)) else status

    /** What the UI shows at [nowMs]: a Loading past its deadline is Failed(timedOut), whatever the work is doing. */
    fun effectiveAt(status: LoadStatus, nowMs: Long): LoadStatus =
        if (status is LoadStatus.Loading && nowMs >= status.deadlineAtMs) LoadStatus.Failed(timedOut = true) else status

    /**
     * Runs [work] under [surface]'s stall deadline. Each emission of [progress] restarts the deadline and is
     * passed to [onProgress] (publish the extended [LoadStatus.Loading] from there). On a timeout the work is
     * cancelled unless [cancelOnTimeout] is false — a playlist import keeps running in the background and the
     * page picks its result up when [IptvImportProgress.completed] says it landed.
     *
     * [report] adds closed-vocabulary properties to `iptv_load` (source_type, section) — never a host,
     * URL, playlist or channel name.
     */
    suspend fun <T> run(
        surface: LoadSurface,
        progress: Flow<*>? = null,
        onProgress: ((LoadStatus.Loading) -> Unit)? = null,
        isEmpty: (T) -> Boolean = { false },
        cancelOnTimeout: Boolean = true,
        report: Map<String, Any> = emptyMap(),
        work: suspend () -> T,
    ): LoadOutcome<T> {
        val stall = stallMs(surface)
        val startedAt = clock()
        var progressTicks = 0L
        var timedOut = false
        // The work runs on the CALLER's dispatcher (same thread semantics as calling it directly, and a test
        // scheduler still drives it) but is NOT the caller's child: the deadline returns without waiting for
        // it, even when the work is a blocking call that ignores cancellation (it is cancelled, not awaited).
        val detached = CoroutineScope(currentCoroutineContext().minusKey(Job) + SupervisorJob())
        val pending = detached.async { runCatching { work() } }
        val outcome: LoadOutcome<T> = try {
            coroutineScope {
                val watcher = progress?.let { flow ->
                    launch {
                        flow.collect {
                            progressTicks++
                            onProgress?.invoke(LoadStatus.Loading(startedAt, clock() + stall))
                        }
                    }
                }
                // Windows of [stall] on the coroutine timer (virtual under a test scheduler, never the wall
                // clock): a window with no answer and no progress ends the load. Worst case a stall is caught
                // within two windows of the last progress.
                var settled: LoadOutcome<T>? = null
                while (settled == null) {
                    val seen = progressTicks
                    val result = withTimeoutOrNull(stall) { pending.await() }
                    if (result == null) {
                        if (progressTicks != seen) continue
                        timedOut = true
                        settled = LoadOutcome.Failed(IptvLoadTimeoutException(surface, stall), timedOut = true)
                        break
                    }
                    settled = result.fold(
                        onSuccess = { value -> if (isEmpty(value)) LoadOutcome.Empty(value) else LoadOutcome.Loaded(value) },
                        // The work runs in its own scope, so even a CancellationException from it (its own
                        // inner timeout) is the work failing, never this caller being cancelled.
                        onFailure = { error -> LoadOutcome.Failed(error, timedOut = false) },
                    )
                }
                watcher?.cancel()
                checkNotNull(settled)
            }
        } finally {
            // Caller gone (switched playlist, left the screen): nothing will read the work, so stop it.
            // Deadline passed: stop it too, unless it is an import the caller will pick up when it lands.
            if (!pending.isCompleted && (cancelOnTimeout || !timedOut)) pending.cancel()
        }
        reportOutcome(surface, outcome, clock() - startedAt, report)
        return outcome
    }

    /**
     * Reports an outcome decided outside [run] (B256: a live viewing that failed or timed out after it
     * started). Same event, same per-surface failure cap, same closed vocabulary: [extra] carries enum
     * names and source types only — never a host, URL, playlist, channel name or engine message.
     */
    fun report(surface: LoadSurface, timedOut: Boolean, durationMs: Long, extra: Map<String, Any> = emptyMap()) {
        reportOutcome(surface, LoadOutcome.Failed(error = null, timedOut = timedOut), durationMs, extra)
    }

    /** Reports a load that reached its picture, decided outside [run] (a multiview tile). */
    fun reportLoaded(surface: LoadSurface, durationMs: Long, extra: Map<String, Any> = emptyMap()) {
        reportOutcome(surface, LoadOutcome.Loaded(Unit), durationMs, extra)
    }

    private fun reportOutcome(surface: LoadSurface, outcome: LoadOutcome<*>, durationMs: Long, extra: Map<String, Any>) {
        // First-run funnel: BEFORE the per-surface report filter, so a quiet surface's success still counts. Settings
        // loads (a setup-code preview, phone pairing) are not IPTV content and must not use up the one-time step.
        if (outcome is LoadOutcome.Loaded && surface != LoadSurface.SETTINGS &&
            surface != LoadSurface.ASSISTANT_TURN && surface != LoadSurface.ASSISTANT_DEVICE_TOOL && surface != LoadSurface.ASSISTANT_PAIRING &&
            surface != LoadSurface.SIGNED_IN_DEVICES
        ) {
            com.nuvio.tv.core.telemetry.FirstRun.contentLoaded(surface.key)
        }
        val failed = outcome is LoadOutcome.Failed
        if (!surface.reportsEveryOutcome) {
            // B294: an EMPTY row is worth a count too (a Series row that came back with nothing reads like one that
            // never loaded); a full one is not. Empties share the failure cap.
            if (!failed && !(surface.reportsEmpty && outcome is LoadOutcome.Empty)) return
            val admitted = synchronized(reportedFailures) {
                val sent = reportedFailures[surface] ?: 0
                (sent < MAX_FAILURE_REPORTS_PER_SURFACE).also { if (it) reportedFailures[surface] = sent + 1 }
            }
            if (!admitted) return
        }
        val label = when (outcome) {
            is LoadOutcome.Loaded -> "loaded"
            is LoadOutcome.Empty -> "empty"
            is LoadOutcome.Failed -> if (outcome.timedOut) "timeout" else "failed"
        }
        val properties = buildMap<String, Any> {
            put("surface", surface.key)
            put("outcome", label)
            put("duration_ms", durationMs)
            // The exception TYPE only (messages can carry hosts or credentials), named so R8 cannot rename it:
            // `simpleName` shipped `h3`/`o3`/`y0` for guide_history. An HTTP failure reads `http_<status>`.
            (outcome as? LoadOutcome.Failed)?.error?.let {
                put("error_type", com.nuvio.tv.core.analytics.TelemetryErrorName.of(it))
            }
            putAll(extra)
        }
        runCatching { sink("iptv_load", properties) }
    }
}

/**
 * Rows arriving for a playlist import (an M3U download, a Stalker lineup) and the "catalog landed" signal.
 * Each tick restarts the import's stall deadline, so a big but healthy import is never cut off; [completed]
 * tells an IPTV page that gave up waiting that the catalog is now local (an import finished, or the Xtream
 * catalog index finished building), so it shows the result without the viewer doing anything — an event,
 * never a poll.
 */
object IptvImportProgress {
    private val ticks = MutableStateFlow<Map<String, Long>>(emptyMap())
    private val _completed = MutableSharedFlow<String>(extraBufferCapacity = 8)

    val completed: SharedFlow<String> = _completed

    /** Cheap and thread-safe; call it per chunk (or every few thousand rows), never per byte. */
    fun tick(accountId: String) {
        ticks.update { it + (accountId to ((it[accountId] ?: 0L) + 1L)) }
    }

    fun finished(accountId: String) {
        _completed.tryEmit(accountId)
    }

    /** Emits once per tick for [accountId] after subscription (the current count is skipped). */
    fun of(accountId: String): Flow<Long> =
        ticks.map { it[accountId] ?: 0L }.distinctUntilChanged().drop(1)
}
