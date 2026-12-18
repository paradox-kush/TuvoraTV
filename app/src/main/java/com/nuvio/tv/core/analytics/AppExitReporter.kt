package com.nuvio.tv.core.analytics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Process
import com.nuvio.tv.BuildConfig
import com.posthog.PostHog
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reports OS process-exit records as PostHog `app_exit` events on the next launch.
 *
 * ApplicationExitInfo covers failures an uncaught-exception handler cannot observe, including
 * native crashes, ANRs, and low-memory kills. Run metadata is kept separately because PostHog's
 * automatic app-version properties describe the launch that uploads the event, not necessarily
 * the process that failed.
 */
object AppExitReporter {

    private const val PREFS = "app_exit_reporter"
    private const val KEY_LAST_SEEN_TS = "last_seen_exit_ts"
    private const val KEY_SELF_EXIT = "self_exit_marker_v1"
    private const val KEY_SEEN_EXIT_IDS = "seen_exit_ids_v2"
    private const val KEY_RUN_STARTS = "run_starts_v2"
    private const val KEY_CURRENT_RUN_START = "current_run_start_v2"
    private const val MAX_EXITS = 16
    private const val MAX_SEEN_EXIT_IDS = 64
    private const val MAX_RUN_CONTEXTS = 32
    private const val MAX_DESCRIPTION_CHARS = 512
    private const val MAX_TRACE_CHARS = 6_000

    /** Header slice kept ahead of the thread stack: build fingerprint, `Heap:`, loaded libraries. */
    private const val TRACE_HEAD_CHARS = 1_500

    /** How far into a trace to look for the main thread before giving up and keeping the head. */
    private const val TRACE_SCAN_CHARS = 120_000
    private const val PROCESS_SAMPLE_INTERVAL_SECONDS = 30L
    private val lock = Any()

    /** Set by [reportPendingExits]; lets deliberate-exit call sites mark without threading a Context through. */
    @Volatile
    private var appContext: Context? = null

    /**
     * Call immediately before a deliberate self-kill (user Exit, restart, icon change). Written with `commit()`: an
     * `apply()` is asynchronous and would be lost to the SIGKILL that follows. Never throws.
     */
    fun markSelfExit(context: Context?, tag: String) {
        runCatching {
            val ctx = (context?.applicationContext ?: appContext) ?: return
            val raw = SelfExitMarker.encode(tag, Process.myPid(), System.currentTimeMillis()) ?: return
            // Under the lock so the reporter's read-compare-clear can never interleave with this write.
            synchronized(lock) {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SELF_EXIT, raw).commit()
            }
        }
    }
    /**
     * One writer thread for every run-context write (12-10 ANR study). `apply()` parks each write in QueuedWork,
     * which Android drains ON MAIN when a service or job stops or an Activity pauses — 16 TV ANRs sat in
     * QueuedWork.processPendingWork. A `commit()` here is synchronous on this thread and leaves nothing queued;
     * one thread keeps the writes in order.
     */
    private val prefsWriter = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "app-exit-prefs").apply { isDaemon = true }
    }

    private fun android.content.SharedPreferences.Editor.commitOff() {
        val editor = this
        runCatching { prefsWriter.execute { runCatching { editor.commit() } } }
    }

    /**
     * Read-modify-write of the current run's record, ON the writer thread. Callers are on Main (screen changes,
     * playback start/stop, Activity start/stop): a `getSharedPreferences(..).getLong` there waits for the whole
     * file to load (TUVORA-ANDROID-TV-1H). Queued behind [beginRun], so the run start read here is this run's.
     * [block] returns the edit to commit, or null for none.
     */
    private fun updateCurrentRun(
        context: Context,
        block: (prefs: android.content.SharedPreferences, runStart: Long) -> android.content.SharedPreferences.Editor?,
    ) {
        val appContext = context.applicationContext
        runCatching {
            prefsWriter.execute {
                runCatching {
                    synchronized(lock) {
                        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        val runStart = prefs.getLong(KEY_CURRENT_RUN_START, 0L)
                        if (runStart > 0L) block(prefs, runStart)?.commit()
                    }
                }
            }
        }
    }

    private val diagnosticsSampler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "AppDiagnosticsSampler").apply { isDaemon = true }
    }
    private val processSamplerStarted = AtomicBoolean(false)
    private var previousProcessSample: ProcessInventorySample? = null


    /** Call once from Application.onCreate, after PostHog setup. */
    fun reportPendingExits(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val appContext = context.applicationContext
        this.appContext = appContext

        // Snapshot the new run first, on the writer thread (TUVORA-ANDROID-TV-1H: reading the run list on Main
        // waited for this prefs file to load and timed out a headless start). Every later run-context write is
        // queued behind it on the same thread, so none can land in the previous run's record. The samplers start
        // once the new run exists. The binder query and trace reads stay off Main too.
        runCatching {
            prefsWriter.execute {
                runCatching { beginRun(appContext) }
                recordMemorySnapshot(appContext, "startup")
                startProcessSampling(appContext)
            }
        }
        Thread({ runCatching { doReport(appContext) } }, "AppExitReporter").start()
    }

    /**
     * Persist a privacy-safe destination name for attribution after a process death.
     * Navigation arguments and query parameters are intentionally discarded.
     */
    fun recordRoute(context: Context, route: String?) {
        val safeRoute = safeRouteName(route) ?: return
        val now = System.currentTimeMillis()
        updateCurrentRun(context) { prefs, runStart ->
            prefs.edit()
                .putString(runKey(runStart, "route"), safeRoute)
                .putString(runKey(runStart, "action"), "navigation")
                .putLong(runKey(runStart, "context_at"), now)
        }
        recordMemorySnapshot(context, "route_$safeRoute")
    }

    /**
     * Persist that playback is running. `app_exit` carries this as `was_playing` plus how long
     * the stream had been up — the difference between "crashed browsing" and "crashed streaming",
     * which no same-session event can answer for a next-launch report.
     */
    fun recordPlaybackStarted(context: Context, kind: String, engine: String, surface: String) {
        val now = System.currentTimeMillis()
        updateCurrentRun(context) { prefs, runStart ->
            prefs.edit()
                .putBoolean(runKey(runStart, "playing"), true)
                .putString(runKey(runStart, "pb_kind"), safeRouteName(kind))
                .putString(runKey(runStart, "pb_engine"), safeRouteName(engine))
                .putString(runKey(runStart, "pb_surface"), safeRouteName(surface))
                .putLong(runKey(runStart, "pb_at"), now)
                .putString(runKey(runStart, "action"), "playback")
                .putLong(runKey(runStart, "context_at"), now)
        }
        recordMemorySnapshot(context, "playback_started")
    }

    /**
     * Persists the newest playback-telemetry memory sample (compact, ~20 bytes) so the NEXT launch can attach
     * it to `app_exit`. `apply()` is asynchronous; callers pass it at most every 30 s while playing.
     */
    fun recordMemoryContext(context: Context, sample: com.nuvio.tv.core.telemetry.playback.MemorySample) {
        val compact = sample.toCompact()
        updateCurrentRun(context) { prefs, runStart -> prefs.edit().putString(runKey(runStart, "mem_ctx"), compact) }
    }

    /** Persists how many multiview tiles are open (0 on close), for `prev_tiles` on the next launch's `app_exit`. */
    fun recordMultiviewTiles(context: Context, tiles: Int) {
        updateCurrentRun(context) { prefs, runStart -> prefs.edit().putInt(runKey(runStart, "pb_tiles"), tiles.coerceAtLeast(0)) }
    }

    /**
     * Whether a screen of this process is showing (first Activity started / last stopped), so the next launch can
     * tell a kill the user saw from one of a job-bound process with no screen ([ExitUiState]). `apply()`: a lost
     * write only makes that one exit HIDDEN or HEADLESS instead of VISIBLE, never the other way round for long.
     */
    fun recordUiVisible(context: Context, visible: Boolean) {
        updateCurrentRun(context) { prefs, runStart ->
            val edit = prefs.edit().putBoolean(runKey(runStart, "ui_visible"), visible)
            if (visible) edit.putBoolean(runKey(runStart, "ui_shown"), true)
            edit
        }
    }

    /**
     * Persist which entry point started this process (`start_kind` on the next `app_exit`). First claimant
     * within [StartKindPolicy.WINDOW_MS] of process start wins, so a job
     * running inside a process the user opened is never named as its cause. Never throws.
     */
    fun recordStartKind(context: Context, kind: StartKind) {
        runCatching {
            val processAgeMs = android.os.SystemClock.uptimeMillis() - Process.getStartUptimeMillis()
            val appContext = context.applicationContext
            // Check and write on the writer thread: it runs every earlier write first, so "first claimant wins"
            // sees a claim made a moment ago (a deferred commit is not visible to an immediate read).
            prefsWriter.execute {
                runCatching {
                    synchronized(lock) {
                        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        val runStart = prefs.getLong(KEY_CURRENT_RUN_START, 0L)
                        if (runStart <= 0L) return@synchronized
                        val key = runKey(runStart, "start_kind")
                        if (StartKindPolicy.shouldRecord(prefs.getString(key, null), processAgeMs)) {
                            prefs.edit().putString(key, kind.wire).commit()
                        }
                    }
                }
            }
        }
    }

    fun recordPlaybackStopped(context: Context) {
        val now = System.currentTimeMillis()
        updateCurrentRun(context) { prefs, runStart ->
            prefs.edit()
                .putBoolean(runKey(runStart, "playing"), false)
                .putLong(runKey(runStart, "context_at"), now)
        }
        recordMemorySnapshot(context, "playback_stopped")
    }

    private fun beginRun(context: Context) {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val oldStarts = parseRunStarts(prefs.getString(KEY_RUN_STARTS, null))
            val now = System.currentTimeMillis()
            // Avoid a key collision in the extremely unlikely event of two process starts within
            // the same wall-clock millisecond.
            val runStart = maxOf(now, (oldStarts.maxOrNull() ?: 0L) + 1L)
            val retainedStarts = (oldStarts + runStart).distinct().sorted().takeLast(MAX_RUN_CONTEXTS)
            val removedStarts = oldStarts.filterNot { it in retainedStarts }
            val edit = prefs.edit()
                .putString(KEY_RUN_STARTS, retainedStarts.joinToString(","))
                .putLong(KEY_CURRENT_RUN_START, runStart)
                .putString(runKey(runStart, "version"), BuildConfig.VERSION_NAME)
                .putBoolean(runKey(runStart, "ui_tracked"), true)
                .putLong(runKey(runStart, "build"), BuildConfig.VERSION_CODE.toLong())
            removedStarts.forEach { removed ->
                RUN_FIELDS.forEach { field -> edit.remove(runKey(removed, field)) }
            }
            // Runs on the writer thread (reportPendingExits): commit in place, before any queued run write.
            edit.commit()
        }
    }

    private fun doReport(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val rawAtStart = synchronized(lock) { prefs.getString(KEY_SELF_EXIT, null) }
        var completed = false
        try {
            doReport(context, prefs, SelfExitMarker.decode(rawAtStart))
            completed = true
        } finally {
            // Consumed: one marker explains at most one earlier process. The decision is pure
            // (SelfExitMarker.shouldClearAfterReport); read-compare-clear runs under the same lock
            // markSelfExit writes under, so a marker written while this pass ran is never deleted.
            synchronized(lock) {
                val current = prefs.getString(KEY_SELF_EXIT, null)
                if (SelfExitMarker.shouldClearAfterReport(rawAtStart, current, completed, Process.myPid())) {
                    prefs.edit().remove(KEY_SELF_EXIT).commit()
                }
            }
        }
    }

    private fun doReport(context: Context, prefs: android.content.SharedPreferences, selfExitMarker: SelfExitMarker?) {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val exits = activityManager.getHistoricalProcessExitReasons(
            context.packageName,
            0,
            MAX_EXITS,
        )
        if (exits.isEmpty()) return

        val lastSeen = prefs.getLong(KEY_LAST_SEEN_TS, 0L)
        val seenIds = prefs.getStringSet(KEY_SEEN_EXIT_IDS, emptySet()).orEmpty().toMutableSet()
        val runContexts = readRunContexts(context)

        exits.asSequence()
            .filter { it.timestamp > lastSeen }
            .sortedBy { it.timestamp }
            .forEach { exit ->
                // Abnormal exit reasons worth reporting (incl. Android 17's memory limiter); the rest is lifecycle noise.
                val reason = AppExitReportPolicy.reasonName(exit.reason, exit.description) ?: return@forEach
                val exitId = exitFingerprint(
                    timestamp = exit.timestamp,
                    reason = exit.reason,
                    status = exit.status,
                    processName = exit.processName,
                )
                if (exitId in seenIds) return@forEach

                // Classification is pure (AppExitReportPolicy): our own tagged kill is counted, a cached/background
                // reclaim is dropped, everything else reports. The end-of-loop timestamp advance below still moves
                // past the skipped records.
                val selfTag = SelfExitMarker.tagFor(selfExitMarker, exit.pid, exit.timestamp)
                val failedRun = findRunContext(exit.timestamp, runContexts)
                val ui = ExitUiState.of(failedRun?.uiTracked, failedRun?.uiShown == true, failedRun?.uiVisible == true)
                val outcome = AppExitReportPolicy.classify(reason, exit.importance, selfTag, ui)
                if (outcome is AppExitReportPolicy.Outcome.CountOnly) {
                    PostHog.capture("app_exit", properties = mapOf("reason" to "self_exit", "kind" to outcome.tag))
                    return@forEach
                }
                if (outcome is AppExitReportPolicy.Outcome.Drop) {
                    return@forEach
                }
                val promote = (outcome as AppExitReportPolicy.Outcome.Report).promote

                val properties = buildProperties(context, exit, reason, failedRun) + ("ui_state" to ui.wire)
                PostHog.capture("app_exit", properties = properties)
                if (promote) {
                    captureExitIssue(reason, properties)
                }

                // Persist after each capture rather than once at the end, so another crash during
                // a crash-loop does not replay every earlier event on the next launch.
                seenIds += exitId
                val retainedIds = seenIds.sortedByDescending(::fingerprintTimestamp)
                    .take(MAX_SEEN_EXIT_IDS)
                    .toSet()
                prefs.edit()
                    .putStringSet(KEY_SEEN_EXIT_IDS, retainedIds)
                    .putLong(KEY_LAST_SEEN_TS, exit.timestamp)
                    .commit()
                seenIds.retainAll(retainedIds)
            }

        // Advance past normal lifecycle records too; they will never become reportable later.
        val newestTimestamp = exits.maxOf { it.timestamp }
        if (newestTimestamp > prefs.getLong(KEY_LAST_SEEN_TS, 0L)) {
            prefs.edit().putLong(KEY_LAST_SEEN_TS, newestTimestamp).commit()
        }
    }

    private fun buildProperties(
        context: Context,
        exit: ApplicationExitInfo,
        reason: String,
        failedRun: AppRunContext?,
    ): Map<String, Any> = buildMap {
        put("reason", reason)
        put("reason_code", exit.reason)
        put("status", exit.status)
        put("importance", exit.importance)
        put("importance_name", importanceName(exit.importance))
        put("pss_kb", exit.pss)
        put("rss_kb", exit.rss)
        put("package_name", context.packageName)
        put("package_uid", exit.packageUid)
        put("process_name", exit.processName)
        put("process_id", exit.pid)
        put("exit_timestamp_ms", exit.timestamp)

        sanitizeDiagnosticText(exit.description, MAX_DESCRIPTION_CHARS)?.let {
            put("description", it)
        }
        readTraceExcerpt(exit)?.let {
            put("trace_excerpt", it)
            // Names how the excerpt was produced so downstream never mistakes a best-effort native
            // string-scrape for a structured/complete decode.
            put("trace_format", traceFormatLabel(exit.reason))
        }

        failedRun?.let { run ->
            put("failed_app_version", run.versionName)
            put("failed_app_build", run.versionCode)
            put("failed_run_started_at_ms", run.startedAtMs)
            run.lastRoute?.let { put("last_route", it) }
            run.lastAction?.let { put("last_action", it) }
            run.startKind?.let { put("start_kind", it) }
            put("was_playing", run.wasPlaying)
            if (run.wasPlaying) {
                run.playbackKind?.let { put("playback_kind", it) }
                run.playbackEngine?.let { put("playback_engine", it) }
                run.playbackSurface?.let { put("playback_surface", it) }
                run.playbackStartedAtMs?.let {
                    put("playback_age_ms", (exit.timestamp - it).coerceAtLeast(0L))
                }
            }
            run.contextUpdatedAtMs?.let { updatedAt ->
                put("last_context_age_ms", (exit.timestamp - updatedAt).coerceAtLeast(0L))
            }
            run.memorySampledAtMs?.let { put("memory_sampled_at_ms", it) }
            run.memoryTrigger?.let { put("memory_sample_trigger", it) }
            run.memoryTrimLevel?.let { put("memory_trim_level", it) }
            run.lastPssKb?.let { put("last_sampled_pss_kb", it) }
            run.maxPssKb?.let { put("max_sampled_pss_kb", it) }
            run.lastJavaHeapKb?.let { put("last_java_heap_kb", it) }
            run.maxJavaHeapKb?.let { put("max_java_heap_kb", it) }
            run.lastNativeHeapKb?.let { put("last_native_heap_kb", it) }
            run.maxNativeHeapKb?.let { put("max_native_heap_kb", it) }
            run.lastGraphicsKb?.let { put("last_graphics_kb", it) }
            run.maxGraphicsKb?.let { put("max_graphics_kb", it) }
            run.lastCodeKb?.let { put("last_code_kb", it) }
            run.lastPrivateOtherKb?.let { put("last_private_other_kb", it) }
            run.lastTotalPssKb?.let { put("last_total_pss_kb", it) }
            run.maxTotalPssKb?.let { put("max_total_pss_kb", it) }
            run.processSampledAtMs?.let { put("process_sampled_at_ms", it) }
            run.processSampleTrigger?.let { put("process_sample_trigger", it) }
            run.processImportance?.let { put("sampled_app_importance", it) }
            run.processInventory?.let { put("uid_process_inventory", it) }
            run.processCount?.let { put("uid_process_count", it) }
            run.topCpuProcess?.let { put("top_cpu_process", it) }
            run.topCpuTicksDelta?.let { put("top_cpu_ticks_delta", it) }
            run.processSampleIntervalMs?.let { put("process_sample_interval_ms", it) }
            run.selfCpuTimeMs?.let { put("self_cpu_time_ms", it) }
            run.selfCpuDeltaMs?.let { put("self_cpu_delta_ms", it) }
            run.fdSampledAtMs?.let { put("fd_sampled_at_ms", it) }
            run.fdSampleTrigger?.let { put("fd_sample_trigger", it) }
            run.lastFdCount?.let { put("last_fd_count", it) }
            run.maxFdCount?.let { put("max_fd_count", it) }
            run.fdSoftLimit?.let { put("fd_soft_limit", it) }
            run.fdUtilizationPercent?.let { put("fd_utilization_percent", it) }
            run.fdInventory?.let { put("fd_inventory", it) }
            run.mpvInstanceId?.let { put("mpv_instance_id", it) }
            run.mpvLifecycleStage?.let { put("mpv_lifecycle_stage", it) }
            run.mpvLifecycleStageAtMs?.let { put("mpv_lifecycle_stage_at_ms", it) }
            run.mpvActiveInstances?.let { put("mpv_active_instances", it) }
            run.mpvWaitingInstances?.let { put("mpv_waiting_instances", it) }
            run.maxMpvActiveInstances?.let { put("max_mpv_active_instances", it) }
            run.mpvDestroyWaitMs?.let { put("mpv_destroy_wait_ms", it) }
            run.mpvLifecycleHistory?.let { put("mpv_lifecycle_history", it) }
            // Playback telemetry contract: memory context under the shared names (the last sample the run
            // persisted, else the older PSS / heap / fd breadcrumbs above) and the `prev_*` playback state.
            putAll(
                com.nuvio.tv.core.telemetry.playback.MemoryContext.forExit(
                    compact = run.memoryContext,
                    pssKb = run.lastPssKb,
                    javaKb = run.lastJavaHeapKb,
                    nativeKb = run.lastNativeHeapKb,
                    fds = run.lastFdCount,
                ),
            )
            putAll(
                com.nuvio.tv.core.telemetry.playback.MemoryContext.previousRun(
                    wasPlaying = run.wasPlaying,
                    kind = run.playbackKind,
                    surface = run.playbackSurface,
                    engine = run.playbackEngine,
                    tiles = run.multiviewTiles,
                ),
            )
        }
    }

    private fun readTraceExcerpt(exit: ApplicationExitInfo): String? = runCatching {
        exit.traceInputStream?.use { input ->
            if (isNativeTombstoneReason(exit.reason)) {
                // Native crash/signal: the trace is a debuggerd tombstone, a PROTOBUF whose schema
                // (system/core/debuggerd/proto/tombstone.proto) is NOT in the public SDK — and we
                // bundle no protobuf runtime — so STRUCTURED NATIVE DECODING IS UNSUPPORTED. We keep a
                // best-effort printable-string excerpt (signal, abort message, backtrace symbols),
                // chosen by exit.reason rather than by sniffing for a NUL byte: a valid protobuf that
                // happens to contain none would otherwise be misread as clean text and dumped verbatim.
                // The crashing thread need not be "main", so no main-thread focus is applied here.
                sanitizeDiagnosticText(readNativePrintableStrings(input, MAX_TRACE_CHARS), MAX_TRACE_CHARS)
            } else {
                // ANR / managed traces are text: keep a header slice + the blocked main-thread stack.
                val focused = focusTraceOnMainThread(
                    text = readDiagnosticExcerpt(input, TRACE_SCAN_CHARS),
                    headChars = TRACE_HEAD_CHARS,
                    mainChars = MAX_TRACE_CHARS,
                )
                sanitizeDiagnosticText(focused, TRACE_HEAD_CHARS + MAX_TRACE_CHARS + ELISION.length)
            }
        }
    }.getOrNull()

    private fun isNativeTombstoneReason(reason: Int): Boolean =
        reason == ApplicationExitInfo.REASON_CRASH_NATIVE || reason == ApplicationExitInfo.REASON_SIGNALED

    /**
     * ApplicationExitInfo failures are ordinary analytics events by default, so they never
     * populate PostHog's Error Tracking Issues page. Mirror each abnormal OS exit as a synthetic
     * exception with a stable fingerprint while retaining the richer `app_exit` event above.
     */
    private fun captureExitIssue(reason: String, properties: Map<String, Any>) {
        runCatching {
            PostHog.captureException(
                throwable = AndroidProcessExitException(reason),
                properties = properties + mapOf(
                    "\$exception_fingerprint" to processExitIssueFingerprint(reason),
                    "\$exception_level" to processExitIssueLevel(reason),
                    "diagnostic_source" to "application_exit_info",
                    "synthetic_process_exit" to true,
                ),
            )
        }
    }

    private fun readRunContexts(context: Context): List<AppRunContext> {
        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return parseRunStarts(prefs.getString(KEY_RUN_STARTS, null)).mapNotNull { startedAt ->
                val versionName = prefs.getString(runKey(startedAt, "version"), null)
                    ?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                AppRunContext(
                    startedAtMs = startedAt,
                    versionName = versionName,
                    versionCode = prefs.getLong(runKey(startedAt, "build"), 0L),
                    lastRoute = prefs.getString(runKey(startedAt, "route"), null),
                    lastAction = prefs.getString(runKey(startedAt, "action"), null),
                    contextUpdatedAtMs = prefs.getLong(runKey(startedAt, "context_at"), 0L)
                        .takeIf { it > 0L },
                    wasPlaying = prefs.getBoolean(runKey(startedAt, "playing"), false),
                    playbackKind = prefs.getString(runKey(startedAt, "pb_kind"), null),
                    playbackEngine = prefs.getString(runKey(startedAt, "pb_engine"), null),
                    playbackSurface = prefs.getString(runKey(startedAt, "pb_surface"), null),
                    playbackStartedAtMs = prefs.getLong(runKey(startedAt, "pb_at"), 0L)
                        .takeIf { it > 0L },
                    memorySampledAtMs = prefs.getLong(runKey(startedAt, "mem_at"), 0L)
                        .takeIf { it > 0L },
                    memoryTrigger = prefs.getString(runKey(startedAt, "mem_trigger"), null),
                    memoryTrimLevel = prefs.getInt(runKey(startedAt, "mem_trim"), -1)
                        .takeIf { it >= 0 },
                    lastPssKb = prefs.getLong(runKey(startedAt, "mem_pss"), 0L)
                        .takeIf { it > 0L },
                    maxPssKb = prefs.getLong(runKey(startedAt, "mem_pss_max"), 0L)
                        .takeIf { it > 0L },
                    lastJavaHeapKb = prefs.getLong(runKey(startedAt, "mem_java"), 0L)
                        .takeIf { it > 0L },
                    maxJavaHeapKb = prefs.getLong(runKey(startedAt, "mem_java_max"), 0L)
                        .takeIf { it > 0L },
                    lastNativeHeapKb = prefs.getLong(runKey(startedAt, "mem_native"), 0L)
                        .takeIf { it > 0L },
                    maxNativeHeapKb = prefs.getLong(runKey(startedAt, "mem_native_max"), 0L)
                        .takeIf { it > 0L },
                    lastGraphicsKb = prefs.getLong(runKey(startedAt, "mem_gfx"), 0L)
                        .takeIf { it > 0L },
                    maxGraphicsKb = prefs.getLong(runKey(startedAt, "mem_gfx_max"), 0L)
                        .takeIf { it > 0L },
                    lastCodeKb = prefs.getLong(runKey(startedAt, "mem_code"), 0L)
                        .takeIf { it > 0L },
                    lastPrivateOtherKb = prefs.getLong(runKey(startedAt, "mem_other"), 0L)
                        .takeIf { it > 0L },
                    lastTotalPssKb = prefs.getLong(runKey(startedAt, "mem_total_pss"), 0L)
                        .takeIf { it > 0L },
                    maxTotalPssKb = prefs.getLong(runKey(startedAt, "mem_total_pss_max"), 0L)
                        .takeIf { it > 0L },
                    processSampledAtMs = prefs.getLong(runKey(startedAt, "proc_at"), 0L)
                        .takeIf { it > 0L },
                    processSampleTrigger = prefs.getString(runKey(startedAt, "proc_trigger"), null),
                    processImportance = prefs.getString(runKey(startedAt, "proc_importance"), null),
                    uiTracked = prefs.getBoolean(runKey(startedAt, "ui_tracked"), false),
                    uiShown = prefs.getBoolean(runKey(startedAt, "ui_shown"), false),
                    uiVisible = prefs.getBoolean(runKey(startedAt, "ui_visible"), false),
                    processInventory = prefs.getString(runKey(startedAt, "proc_inventory"), null),
                    processCount = prefs.getInt(runKey(startedAt, "proc_count"), -1)
                        .takeIf { it >= 0 },
                    topCpuProcess = prefs.getString(runKey(startedAt, "proc_top"), null),
                    topCpuTicksDelta = prefs.getLong(runKey(startedAt, "proc_top_delta"), -1L)
                        .takeIf { it >= 0L },
                    processSampleIntervalMs = prefs.getLong(runKey(startedAt, "proc_interval"), 0L)
                        .takeIf { it > 0L },
                    selfCpuTimeMs = prefs.getLong(runKey(startedAt, "self_cpu"), 0L)
                        .takeIf { it > 0L },
                    selfCpuDeltaMs = prefs.getLong(runKey(startedAt, "self_cpu_delta"), -1L)
                        .takeIf { it >= 0L },
                    fdSampledAtMs = prefs.getLong(runKey(startedAt, "fd_at"), 0L)
                        .takeIf { it > 0L },
                    fdSampleTrigger = prefs.getString(runKey(startedAt, "fd_trigger"), null),
                    lastFdCount = prefs.getInt(runKey(startedAt, "fd_total"), -1)
                        .takeIf { it >= 0 },
                    maxFdCount = prefs.getInt(runKey(startedAt, "fd_max"), -1)
                        .takeIf { it >= 0 },
                    fdSoftLimit = prefs.getLong(runKey(startedAt, "fd_limit"), 0L)
                        .takeIf { it > 0L },
                    fdUtilizationPercent = prefs.getFloat(runKey(startedAt, "fd_pct"), -1f)
                        .takeIf { it >= 0f }
                        ?.toDouble(),
                    fdInventory = prefs.getString(runKey(startedAt, "fd_inventory"), null),
                    mpvInstanceId = prefs.getLong(runKey(startedAt, "mpv_id"), 0L)
                        .takeIf { it > 0L },
                    mpvLifecycleStage = prefs.getString(runKey(startedAt, "mpv_stage"), null),
                    mpvLifecycleStageAtMs = prefs.getLong(runKey(startedAt, "mpv_stage_at"), 0L)
                        .takeIf { it > 0L },
                    mpvActiveInstances = prefs.getInt(runKey(startedAt, "mpv_active"), -1)
                        .takeIf { it >= 0 },
                    mpvWaitingInstances = prefs.getInt(runKey(startedAt, "mpv_waiting"), -1)
                        .takeIf { it >= 0 },
                    maxMpvActiveInstances = prefs.getInt(runKey(startedAt, "mpv_active_max"), -1)
                        .takeIf { it >= 0 },
                    mpvDestroyWaitMs = prefs.getLong(runKey(startedAt, "mpv_destroy_wait"), -1L)
                        .takeIf { it >= 0L },
                    mpvLifecycleHistory = prefs.getString(runKey(startedAt, "mpv_history"), null),
                    memoryContext = prefs.getString(runKey(startedAt, "mem_ctx"), null),
                    multiviewTiles = prefs.getInt(runKey(startedAt, "pb_tiles"), 0),
                    startKind = prefs.getString(runKey(startedAt, "start_kind"), null),
                )
            }
        }
    }

    /** Peak PSS and java-heap (KB) sampled so far in the CURRENT run; zeros when nothing was sampled. */
    fun currentRunMemoryPeaks(context: Context): Pair<Long, Long> = runCatching {
        synchronized(lock) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val runStart = prefs.getLong(KEY_CURRENT_RUN_START, 0L)
            if (runStart <= 0L) 0L to 0L
            else prefs.getLong(runKey(runStart, "mem_pss_max"), 0L) to prefs.getLong(runKey(runStart, "mem_java_max"), 0L)
        }
    }.getOrDefault(0L to 0L)

    /** Samples off the main thread and keeps only the latest and peak values for this run. */
    fun recordMemorySnapshot(context: Context, trigger: String, trimLevel: Int? = null) {
        val appContext = context.applicationContext
        diagnosticsSampler.execute {
            runCatching {
                val runtime = Runtime.getRuntime()
                val javaHeapKb = (runtime.totalMemory() - runtime.freeMemory()) / 1_024L
                val nativeHeapKb = Debug.getNativeHeapAllocatedSize() / 1_024L
                val pssKb = Debug.getPss()
                // Java heap + native heap accounted for barely half of PSS at death (measured
                // 2026-08-14: 76 of 136 MB on low-memory kills, 118 of 272 on native crashes).
                // getNativeHeapAllocatedSize only counts malloc'd bytes, so it misses exactly
                // where a video player's memory lives — gralloc/GPU buffers and codec mmaps.
                // summary.graphics is the missing pool; the rest close the accounting.
                val memoryInfo = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
                val graphicsKb = memoryInfo.memoryStatKb("summary.graphics")
                val codeKb = memoryInfo.memoryStatKb("summary.code")
                val privateOtherKb = memoryInfo.memoryStatKb("summary.private-other")
                val totalPssKb = memoryInfo.memoryStatKb("summary.total-pss")
                synchronized(lock) {
                    val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val runStart = prefs.getLong(KEY_CURRENT_RUN_START, 0L)
                    if (runStart <= 0L) return@runCatching
                    prefs.edit()
                        .putLong(runKey(runStart, "mem_at"), System.currentTimeMillis())
                        .putString(runKey(runStart, "mem_trigger"), safeRouteName(trigger))
                        .putInt(runKey(runStart, "mem_trim"), trimLevel ?: -1)
                        .putLong(runKey(runStart, "mem_pss"), pssKb)
                        .putLong(
                            runKey(runStart, "mem_pss_max"),
                            maxOf(pssKb, prefs.getLong(runKey(runStart, "mem_pss_max"), 0L)),
                        )
                        .putLong(runKey(runStart, "mem_java"), javaHeapKb)
                        .putLong(
                            runKey(runStart, "mem_java_max"),
                            maxOf(javaHeapKb, prefs.getLong(runKey(runStart, "mem_java_max"), 0L)),
                        )
                        .putLong(runKey(runStart, "mem_native"), nativeHeapKb)
                        .putLong(
                            runKey(runStart, "mem_native_max"),
                            maxOf(nativeHeapKb, prefs.getLong(runKey(runStart, "mem_native_max"), 0L)),
                        )
                        .putLong(runKey(runStart, "mem_gfx"), graphicsKb ?: 0L)
                        .putLong(
                            runKey(runStart, "mem_gfx_max"),
                            maxOf(graphicsKb ?: 0L, prefs.getLong(runKey(runStart, "mem_gfx_max"), 0L)),
                        )
                        .putLong(runKey(runStart, "mem_code"), codeKb ?: 0L)
                        .putLong(runKey(runStart, "mem_other"), privateOtherKb ?: 0L)
                        .putLong(runKey(runStart, "mem_total_pss"), totalPssKb ?: 0L)
                        .putLong(
                            runKey(runStart, "mem_total_pss_max"),
                            maxOf(totalPssKb ?: 0L, prefs.getLong(runKey(runStart, "mem_total_pss_max"), 0L)),
                        )
                        .commitOff()
                }
            }
        }
    }

    /**
     * Persists a lifecycle breadcrumb together with a privacy-safe descriptor inventory. Normal
     * stages stay local and are attached to a later `app_exit`; teardown failures are also emitted
     * immediately because they prove a native core may still own resources after its view is gone.
     */
    fun recordMpvLifecycle(
        context: Context,
        instanceId: Long,
        stage: String,
        activeInstances: Int,
        waitingInstances: Int,
        peakActiveInstances: Int,
        destroyWaitMs: Long? = null,
    ) {
        val appContext = context.applicationContext
        val safeStage = safeRouteName(stage) ?: "unknown"
        diagnosticsSampler.execute {
            runCatching {
                val now = System.currentTimeMillis()
                val fdSnapshot = readFileDescriptorSnapshot()
                synchronized(lock) {
                    val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    val runStart = prefs.getLong(KEY_CURRENT_RUN_START, 0L)
                    if (runStart <= 0L) return@runCatching
                    val edit = prefs.edit()
                        .putLong(runKey(runStart, "mpv_id"), instanceId)
                        .putString(runKey(runStart, "mpv_stage"), safeStage)
                        .putLong(runKey(runStart, "mpv_stage_at"), now)
                        .putInt(runKey(runStart, "mpv_active"), activeInstances)
                        .putInt(runKey(runStart, "mpv_waiting"), waitingInstances)
                        .putInt(
                            runKey(runStart, "mpv_active_max"),
                            maxOf(
                                peakActiveInstances,
                                prefs.getInt(runKey(runStart, "mpv_active_max"), 0),
                            ),
                        )
                        .putLong(runKey(runStart, "mpv_destroy_wait"), destroyWaitMs ?: -1L)
                        .putString(
                            runKey(runStart, "mpv_history"),
                            appendMpvLifecycleHistory(
                                existing = prefs.getString(runKey(runStart, "mpv_history"), null),
                                timestampMs = now,
                                instanceId = instanceId,
                                stage = safeStage,
                                activeInstances = activeInstances,
                            ),
                        )
                    fdSnapshot?.let { snapshot ->
                        edit.putFileDescriptorSnapshot(
                            runStart = runStart,
                            trigger = "mpv_$safeStage",
                            snapshot = snapshot,
                            previousMax = prefs.getInt(runKey(runStart, "fd_max"), 0),
                            sampledAtMs = now,
                        )
                    }
                    edit.commitOff()
                }
                LogMpvLifecycle.write(
                    instanceId = instanceId,
                    stage = safeStage,
                    activeInstances = activeInstances,
                    waitingInstances = waitingInstances,
                    fdSnapshot = fdSnapshot,
                    destroyWaitMs = destroyWaitMs,
                )
                if (safeStage in MPV_WARNING_STAGES) {
                    PostHog.capture(
                        "mpv_lifecycle_warning",
                        properties = buildMap {
                            put("mpv_instance_id", instanceId)
                            put("mpv_lifecycle_stage", safeStage)
                            put("mpv_active_instances", activeInstances)
                            put("mpv_waiting_instances", waitingInstances)
                            destroyWaitMs?.let { put("mpv_destroy_wait_ms", it) }
                            fdSnapshot?.let { snapshot ->
                                put("fd_count", snapshot.total)
                                put("fd_inventory", snapshot.inventory())
                                snapshot.softLimit?.let { put("fd_soft_limit", it) }
                            }
                        },
                    )
                }
            }
        }
    }

    /**
     * Keeps a tiny rolling inventory of this app UID's processes. Android's excessive-CPU exit
     * description says only "child process"; this breadcrumb identifies which named process was
     * alive and accumulating the most CPU immediately before the OS killed the app.
     */
    private fun startProcessSampling(context: Context) {
        if (!processSamplerStarted.compareAndSet(false, true)) return
        diagnosticsSampler.scheduleAtFixedRate(
            { runCatching { recordProcessSnapshot(context, "periodic") } },
            0L,
            PROCESS_SAMPLE_INTERVAL_SECONDS,
            TimeUnit.SECONDS,
        )
    }

    /**
     * The foreground pressure source on API 34+, where RUNNING_* trims no longer arrive: this 30 s
     * sampler's MemoryInfo reading goes to AppMemory (policy decides; below 34 it only relaxes).
     */
    private fun feedSystemMemory(activityManager: ActivityManager) {
        runCatching {
            val info = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
            com.nuvio.tv.core.memory.AppMemory.onSystemMemory(
                com.nuvio.tv.core.memory.MemoryPressureSignalPolicy.SystemMemory(
                    lowMemory = info.lowMemory,
                    availBytes = info.availMem,
                    thresholdBytes = info.threshold,
                    totalBytes = info.totalMem,
                ),
                Build.VERSION.SDK_INT,
            )
        }
    }

    private fun recordProcessSnapshot(context: Context, trigger: String) {
        val now = System.currentTimeMillis()
        val fdSnapshot = readFileDescriptorSnapshot()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        feedSystemMemory(activityManager)
        val processes = activityManager.runningAppProcesses.orEmpty()
            .asSequence()
            .filter { it.uid == android.os.Process.myUid() }
            .map { process ->
                ProcessCpuSample(
                    pid = process.pid,
                    name = safeProcessName(context.packageName, process.processName),
                    importance = process.importance,
                    cpuTicks = readProcessCpuTicks(process.pid),
                )
            }
            .sortedBy { it.name }
            .toList()
        val selfCpuMs = android.os.Process.getElapsedCpuTime()
        val current = ProcessInventorySample(now, selfCpuMs, processes)
        val previous = previousProcessSample
        previousProcessSample = current
        val deltas = processCpuDeltas(previous, current)
        val top = deltas.maxByOrNull { it.second }
        val selfDelta = previous?.let { (selfCpuMs - it.selfCpuTimeMs).coerceAtLeast(0L) }
        val interval = previous?.let { (now - it.sampledAtMs).coerceAtLeast(0L) }
        val ownImportance = processes.firstOrNull { it.pid == android.os.Process.myPid() }?.importance

        synchronized(lock) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val runStart = prefs.getLong(KEY_CURRENT_RUN_START, 0L)
            if (runStart <= 0L) return
            val edit = prefs.edit()
                .putLong(runKey(runStart, "proc_at"), now)
                .putString(runKey(runStart, "proc_trigger"), safeRouteName(trigger))
                .putString(runKey(runStart, "proc_importance"), ownImportance?.let(::importanceName))
                .putString(runKey(runStart, "proc_inventory"), formatProcessInventory(processes))
                .putInt(runKey(runStart, "proc_count"), processes.size)
                .putString(runKey(runStart, "proc_top"), top?.first)
                .putLong(runKey(runStart, "proc_top_delta"), top?.second ?: -1L)
                .putLong(runKey(runStart, "proc_interval"), interval ?: 0L)
                .putLong(runKey(runStart, "self_cpu"), selfCpuMs)
                .putLong(runKey(runStart, "self_cpu_delta"), selfDelta ?: -1L)
            fdSnapshot?.let { snapshot ->
                edit.putFileDescriptorSnapshot(
                    runStart = runStart,
                    trigger = trigger,
                    snapshot = snapshot,
                    previousMax = prefs.getInt(runKey(runStart, "fd_max"), 0),
                    sampledAtMs = now,
                )
            }
            edit.commitOff()
        }
    }

    private fun android.content.SharedPreferences.Editor.putFileDescriptorSnapshot(
        runStart: Long,
        trigger: String,
        snapshot: FileDescriptorSnapshot,
        previousMax: Int,
        sampledAtMs: Long,
    ): android.content.SharedPreferences.Editor = this
        .putLong(runKey(runStart, "fd_at"), sampledAtMs)
        .putString(runKey(runStart, "fd_trigger"), safeRouteName(trigger))
        .putInt(runKey(runStart, "fd_total"), snapshot.total)
        .putInt(runKey(runStart, "fd_max"), maxOf(snapshot.total, previousMax))
        .putLong(runKey(runStart, "fd_limit"), snapshot.softLimit ?: 0L)
        .putFloat(runKey(runStart, "fd_pct"), snapshot.utilizationPercent?.toFloat() ?: -1f)
        .putString(runKey(runStart, "fd_inventory"), snapshot.inventory())

    private fun runKey(startedAt: Long, field: String): String = "run.$startedAt.$field"

    private val RUN_FIELDS = listOf(
        "version", "build", "route", "action", "context_at",
        "playing", "pb_kind", "pb_engine", "pb_surface", "pb_at",
        "mem_at", "mem_trigger", "mem_trim", "mem_pss", "mem_pss_max",
        "mem_java", "mem_java_max", "mem_native", "mem_native_max",
        "mem_gfx", "mem_gfx_max", "mem_code", "mem_other", "mem_total_pss", "mem_total_pss_max",
        "proc_at", "proc_trigger", "proc_importance", "proc_inventory", "proc_count",
        "proc_top", "proc_top_delta", "proc_interval", "self_cpu", "self_cpu_delta",
        "fd_at", "fd_trigger", "fd_total", "fd_max", "fd_limit", "fd_pct", "fd_inventory",
        "mpv_id", "mpv_stage", "mpv_stage_at", "mpv_active", "mpv_waiting",
        "mpv_active_max", "mpv_destroy_wait", "mpv_history", "mem_ctx", "pb_tiles",
        "ui_tracked", "ui_shown", "ui_visible",
        "start_kind",
    )

    private val MPV_WARNING_STAGES = setOf(
        "destroy_timeout",
        "destroy_failed",
        "destroy_queue_failed",
    )
}

internal data class AppRunContext(
    val startedAtMs: Long,
    val versionName: String,
    val versionCode: Long,
    val lastRoute: String?,
    val lastAction: String?,
    val contextUpdatedAtMs: Long?,
    val wasPlaying: Boolean = false,
    val playbackKind: String? = null,
    val playbackEngine: String? = null,
    val playbackSurface: String? = null,
    val playbackStartedAtMs: Long? = null,
    val memorySampledAtMs: Long? = null,
    val memoryTrigger: String? = null,
    val memoryTrimLevel: Int? = null,
    val lastPssKb: Long? = null,
    val maxPssKb: Long? = null,
    val lastJavaHeapKb: Long? = null,
    val maxJavaHeapKb: Long? = null,
    val lastNativeHeapKb: Long? = null,
    val maxNativeHeapKb: Long? = null,
    val lastGraphicsKb: Long? = null,
    val maxGraphicsKb: Long? = null,
    val lastCodeKb: Long? = null,
    val lastPrivateOtherKb: Long? = null,
    val lastTotalPssKb: Long? = null,
    val maxTotalPssKb: Long? = null,
    val processSampledAtMs: Long? = null,
    val processSampleTrigger: String? = null,
    val processImportance: String? = null,
    val uiTracked: Boolean = false,
    val uiShown: Boolean = false,
    val uiVisible: Boolean = false,
    val processInventory: String? = null,
    val processCount: Int? = null,
    val topCpuProcess: String? = null,
    val topCpuTicksDelta: Long? = null,
    val processSampleIntervalMs: Long? = null,
    val selfCpuTimeMs: Long? = null,
    val selfCpuDeltaMs: Long? = null,
    val fdSampledAtMs: Long? = null,
    val fdSampleTrigger: String? = null,
    val lastFdCount: Int? = null,
    val maxFdCount: Int? = null,
    val fdSoftLimit: Long? = null,
    val fdUtilizationPercent: Double? = null,
    val fdInventory: String? = null,
    val mpvInstanceId: Long? = null,
    val mpvLifecycleStage: String? = null,
    val mpvLifecycleStageAtMs: Long? = null,
    val mpvActiveInstances: Int? = null,
    val mpvWaitingInstances: Int? = null,
    val maxMpvActiveInstances: Int? = null,
    val mpvDestroyWaitMs: Long? = null,
    val mpvLifecycleHistory: String? = null,
    /** Last on-device memory sample of the run, compact (`MemorySample.toCompact`). */
    val memoryContext: String? = null,
    /** Tiles open in multiview when the run last reported; 0 outside multiview. */
    val multiviewTiles: Int = 0,
    /** Entry point that started the process (`StartKind.wire`); null for runs before this field existed. */
    val startKind: String? = null,
)

private object LogMpvLifecycle {
    fun write(
        instanceId: Long,
        stage: String,
        activeInstances: Int,
        waitingInstances: Int,
        fdSnapshot: FileDescriptorSnapshot?,
        destroyWaitMs: Long?,
    ) {
        android.util.Log.i(
            "MpvLifecycle",
            "id=$instanceId stage=$stage active=$activeInstances waiting=$waitingInstances " +
                "fds=${fdSnapshot?.total ?: -1}/${fdSnapshot?.softLimit ?: -1} " +
                "inventory=${fdSnapshot?.inventory().orEmpty()} waitMs=${destroyWaitMs ?: -1}",
        )
    }
}

internal data class ProcessCpuSample(
    val pid: Int,
    val name: String,
    val importance: Int,
    val cpuTicks: Long?,
)

private data class ProcessInventorySample(
    val sampledAtMs: Long,
    val selfCpuTimeMs: Long,
    val processes: List<ProcessCpuSample>,
)

internal fun safeProcessName(packageName: String, processName: String): String =
    processName.removePrefix(packageName).ifBlank { "main" }.take(64)

internal fun formatProcessInventory(processes: List<ProcessCpuSample>): String = processes
    .joinToString(",") { "${it.name}:${importanceName(it.importance)}:${it.pid}" }
    .take(512)

private fun processCpuDeltas(
    previous: ProcessInventorySample?,
    current: ProcessInventorySample,
): List<Pair<String, Long>> {
    if (previous == null) return emptyList()
    val oldTicks = previous.processes.associate { it.pid to it.cpuTicks }
    return current.processes.mapNotNull { process ->
        val before = oldTicks[process.pid] ?: return@mapNotNull null
        val after = process.cpuTicks ?: return@mapNotNull null
        process.name to (after - before).coerceAtLeast(0L)
    }
}

/** Reads Linux /proc stat fields 14+15 (user and kernel CPU ticks) for an app-owned process. */
internal fun parseProcessCpuTicks(stat: String): Long? {
    val fields = stat.substringAfterLast(')', missingDelimiterValue = "").trim().split(Regex("\\s+"))
    if (fields.size <= 12) return null
    return fields[11].toLongOrNull()?.plus(fields[12].toLongOrNull() ?: return null)
}

private fun readProcessCpuTicks(pid: Int): Long? = runCatching {
    java.io.File("/proc/$pid/stat").bufferedReader().use { parseProcessCpuTicks(it.readLine()) }
}.getOrNull()

internal fun findRunContext(exitTimestamp: Long, runs: List<AppRunContext>): AppRunContext? =
    runs.asSequence()
        .filter { it.startedAtMs <= exitTimestamp }
        .maxByOrNull { it.startedAtMs }

internal fun parseRunStarts(value: String?): List<Long> = value.orEmpty()
    .split(',')
    .mapNotNull { it.toLongOrNull() }
    .filter { it > 0L }
    .distinct()
    .sorted()

internal fun safeRouteName(route: String?): String? = route
    ?.substringBefore('?')
    ?.substringBefore('/')
    ?.trim()
    ?.lowercase(Locale.US)
    ?.replace(Regex("[^a-z0-9_-]"), "_")
    ?.take(64)
    ?.takeIf { it.isNotBlank() }

internal fun exitFingerprint(
    timestamp: Long,
    reason: Int,
    status: Int,
    processName: String,
): String = "$timestamp|$reason|$status|$processName"

private fun fingerprintTimestamp(value: String): Long = value.substringBefore('|').toLongOrNull() ?: 0L

internal fun readBoundedText(input: InputStream, maxChars: Int): String {
    if (maxChars <= 0) return ""
    return readBoundedBytes(input, maxChars).toString(Charsets.UTF_8).take(maxChars)
}

private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
    if (maxBytes <= 0) return ByteArray(0)
    val result = java.io.ByteArrayOutputStream(minOf(maxBytes, 1_024))
    val buffer = ByteArray(minOf(1_024, maxBytes))
    while (result.size() < maxBytes) {
        val count = input.read(buffer, 0, minOf(buffer.size, maxBytes - result.size()))
        if (count < 0) break
        result.write(buffer, 0, count)
    }
    return result.toByteArray()
}

internal const val ELISION = "\n[...]\n"

/**
 * Debug.MemoryInfo.getMemoryStat returns a decimal KB string, or null on a device that does not
 * publish that bucket. Parsed defensively: this is diagnostics, and a vendor ROM returning
 * something unexpected must not take the sampler down.
 */
internal fun parseMemoryStatKb(value: String?): Long? =
    value?.trim()?.toLongOrNull()?.takeIf { it >= 0L }

private fun Debug.MemoryInfo.memoryStatKb(name: String): Long? =
    runCatching { parseMemoryStatKb(getMemoryStat(name)) }.getOrNull()

private val MAIN_THREAD_MARKER = Regex("^\"main\" ", RegexOption.MULTILINE)

/**
 * Keeps the part of an ANR trace that says why the app hung.
 *
 * An ANR trace opens with the process header and then dumps cumulative GC timings — routinely
 * tens of thousands of characters before the first thread stack. Taking the head therefore
 * captured everything about the process except the one thing an ANR is about: what the main
 * thread was blocked in. Field evidence: every ANR excerpt collected up to 2026-08-14 stopped
 * inside the GC histograms, so a 10s main-thread wedge on player exit could only be inferred
 * from RSS numbers.
 *
 * The head still carries real signal (build fingerprint, `Heap:` usage, loaded libraries — how we
 * established that a 484 MB ANR was native, not Java heap), so keep a slice of it and then jump to
 * the `"main"` thread block.
 *
 * Native tombstones have no thread-name markers and fall back to the head, which is exactly where
 * a tombstone's signal and backtrace already live.
 */
internal fun focusTraceOnMainThread(text: String, headChars: Int, mainChars: Int): String {
    val mainIndex = MAIN_THREAD_MARKER.find(text)?.range?.first
        ?: return text.take(headChars + mainChars)
    // Already within the head slice: one contiguous excerpt beats stitching in an elision marker.
    if (mainIndex <= headChars) return text.take(headChars + mainChars)
    val head = text.take(headChars).trimEnd()
    val main = text.substring(mainIndex).take(mainChars)
    return head + ELISION + main
}

/**
 * The excerpt's provenance, decided by the OS exit reason (authoritative), NOT by content sniffing:
 * a native crash/signal carries a protobuf tombstone we can only scrape best-effort; everything else
 * is text we keep as-is (with main-thread focus applied by the caller).
 */
internal fun traceFormatLabel(reason: Int): String =
    if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE || reason == ApplicationExitInfo.REASON_SIGNALED) {
        "native_tombstone_best_effort"
    } else {
        "text"
    }

/**
 * Best-effort native excerpt: the printable ASCII runs (>= 4 chars) of a binary tombstone — its
 * signal line, abort message, and backtrace symbols. This is explicitly NOT a structured protobuf
 * decode (no bundled schema/runtime); it is chosen for native reasons regardless of whether the blob
 * contains a NUL byte, so a valid protobuf with none is still scraped rather than dumped as "text".
 */
internal fun readNativePrintableStrings(input: InputStream, maxChars: Int): String {
    val bytes = readBoundedBytes(input, maxChars * 4)
    return Regex("[\\x20-\\x7E]{4,}")
        .findAll(bytes.toString(Charsets.ISO_8859_1))
        .joinToString("\n") { it.value }
        .take(maxChars)
}

/**
 * Text-path reader for ANR / managed traces. Returns UTF-8 text; if the blob is unexpectedly binary
 * (a defensive fallback — the reason-based classifier already routes true tombstones away from here),
 * its printable strings are extracted instead so the excerpt is never raw binary.
 */
internal fun readDiagnosticExcerpt(input: InputStream, maxChars: Int): String {
    val bytes = readBoundedBytes(input, maxChars * 4)
    if (bytes.none { it == 0.toByte() }) return bytes.toString(Charsets.UTF_8).take(maxChars)
    return Regex("[\\x20-\\x7E]{4,}")
        .findAll(bytes.toString(Charsets.ISO_8859_1))
        .joinToString("\n") { it.value }
        .take(maxChars)
}

private val URL_PATTERN = Regex("(?i)\\b(?:https?|rtsp|rtmp|udp|file)://[^\\s\\\"'<>]+")
private val EMAIL_PATTERN = Regex("(?i)\\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\\.[A-Z]{2,}\\b")
private val SECRET_ASSIGNMENT_PATTERN = Regex(
    "(?i)\\b(authorization|password|passwd|token|api[_-]?key|secret|username|mac)" +
        "\\s*[:=]\\s*[^\\r\\n,;]+"
)
private val LONG_TOKEN_PATTERN = Regex("(?<![A-Za-z0-9_])[A-Za-z0-9_=-]{40,}(?![A-Za-z0-9_])")

internal fun sanitizeDiagnosticText(value: String?, maxChars: Int): String? {
    if (value.isNullOrBlank() || maxChars <= 0) return null
    val withoutControls = buildString(value.length) {
        value.forEach { char ->
            if (char == '\n' || char == '\t' || !char.isISOControl()) append(char)
        }
    }
    return withoutControls
        .replace(URL_PATTERN, "[redacted_url]")
        .replace(EMAIL_PATTERN, "[redacted_email]")
        .replace(SECRET_ASSIGNMENT_PATTERN) { match ->
            "${match.groupValues[1]}=[redacted]"
        }
        .replace(LONG_TOKEN_PATTERN, "[redacted_token]")
        .take(maxChars)
        .trim()
        .takeIf { it.isNotBlank() }
}

private fun importanceName(importance: Int): String = when (importance) {
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "foreground"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "foreground_service"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "visible"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "perceptible"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "service"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "cached"
    ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "gone"
    else -> "unknown"
}

internal fun processExitIssueFingerprint(reason: String): String = "android_process_exit:$reason"

internal fun shouldPromoteProcessExitToIssue(reason: String, importance: Int): Boolean =
    !(reason == "low_memory_kill" &&
        importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED)

internal fun processExitIssueLevel(reason: String): String = when (reason) {
    "low_memory_kill", "excessive_resource_usage" -> "warning"
    else -> "fatal"
}

private class AndroidProcessExitException(reason: String) :
    RuntimeException("Android process exited abnormally: $reason")
