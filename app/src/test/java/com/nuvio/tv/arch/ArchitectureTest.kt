package com.nuvio.tv.arch

import com.lemonappdev.konsist.api.Konsist
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Architecture firewall for NuvioTV — ported from the KMP repos (2026-08-19). NuvioTV is a fork of
 * NuvioMedia/NuvioTV; this test keeps upstream-aligned code from naming a fork-only feature directly,
 * so upstream merges stay clean and fork features stay isolated behind a contract / Hilt-bound seam.
 *
 * Fork set = UPSTREAM-ABSENT packages, verified via `git cat-file -t origin/dev:<path>` (2026-08-19):
 * core/{iptv,epg,radar,rec,memory} + ui/screens/{iptv,radar,livetv}. core/analytics is fork-only but
 * EXEMPT (cross-cutting telemetry, thin diff — same call the KMP firewall made). Wiring layer = the
 * Hilt modules under core/di (they bind fork impls) + NuvioApplication.
 *
 * Baseline-and-ratchet: the pre-existing crossings are frozen in [ArchBaseline]; this test fails only
 * on NEW crossings, and the baseline only SHRINKS as fork references move behind a contract or a
 * Hilt-bound interface. Do not add entries to silence a rule; fix the crossing.
 */
class ArchitectureTest {

    private val userDirectory =
        requireNotNull(System.getProperty("user.dir")) { "JVM user.dir is unavailable" }

    private val projectRoot: File =
        generateSequence(File(userDirectory).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("Cannot locate NuvioTV project root from user.dir=$userDirectory")

    private val productionSourceRoot = File(projectRoot, "app/src/main").canonicalFile.toPath()

    private val files: List<Pair<String, String>> =
        Konsist.scopeFromDirectory("app/src/main").files
            .map { File(it.path).canonicalFile to it.text }
            // The scope is the canonical source root for this Gradle invocation. It therefore
            // includes this checkout when it is under .../wt/<lane>, without scanning sibling or
            // nested worktrees at all.
            .map { (file, text) -> file.path to text }

    // Fork side = upstream-absent paths, not a directory-naming convention.
    private val forkPaths = listOf(
        "/core/iptv/", "/core/epg/", "/core/radar/", "/core/rec/", "/core/memory/", "/core/recordings/",
        "/core/sports/", // game-detail core + screen state: upstream-absent sports feature (2026-11)
        "/core/livepause/", // live pause / rewind: upstream-absent, reached from the player only via core/contracts/LivePauseControl
        "/core/analytics/", // cross-cutting fork telemetry — its files may reference fork features
        "/ui/screens/iptv/", "/ui/screens/radar/", "/ui/screens/livetv/", "/ui/screens/gamedetail/",
        "/ui/screens/multiview/", // multiview screen: upstream-absent; it reuses the guide's playlist, group and channel lists
        "/core/assistant/", "/ui/screens/assistant/", // Ask (2026-12): upstream-absent; the shell reaches it via core/contracts/AssistantPanel
        "/core/devices/", "/ui/screens/devices/", // Signed-in devices (2026-12): upstream-absent; the Account screen reaches it via core/contracts/SignedInDevices
    )
    private fun isForkFile(path: String) = forkPaths.any { path.contains(it) }

    // Composition root: the Hilt modules that bind fork impls, plus the Application entry point.
    private fun isWiringFile(path: String) =
        "/core/di/" in path || path.endsWith("/NuvioApplication.kt")

    // Fork-feature references. core.analytics is fork-only but DELIBERATELY EXEMPT (cross-cutting
    // telemetry), so it is not part of this pattern.
    private val forkRef = Regex(
        """\bcom\.nuvio\.tv\.core\.(iptv|epg|radar|rec|recordings|memory|livepause|sports|assistant|devices)\.""" +
            """|\bcom\.nuvio\.tv\.ui\.screens\.(iptv|radar|livetv|gamedetail|multiview|assistant|devices)\.""",
    )

    // Strip block + WHOLE-LINE // comments only. A naive //.* eats the // in "https://…" literals and
    // silently disables enforcement for that line (an invisible false negative).
    private fun stripComments(text: String): String =
        text.replace(Regex("""/\*[\s\S]*?\*/"""), "").replace(Regex("""(?m)^\s*//.*$"""), "")

    private fun rel(path: String) = path.substringAfter("/app/src/main/java/")

    // Clean playback is isolated from the finite/VOD legacy player. Keep these predicates
    // path-based so a package cannot evade a boundary by choosing a convenient class name.
    private fun isCleanPlaybackFile(path: String) =
        rel(path).startsWith("com/nuvio/tv/playback/")

    private fun isCleanPlaybackPackage(path: String, packageName: String) =
        rel(path).startsWith("com/nuvio/tv/playback/$packageName/")

    private fun isCleanPlaybackUiFile(path: String) =
        rel(path).startsWith("com/nuvio/tv/ui/screens/player/clean/")

    private fun isLegacyPlaybackOrchestration(path: String): Boolean {
        if (isCleanPlaybackUiFile(path)) return false
        val relative = rel(path)
        return relative.startsWith("com/nuvio/tv/core/player/") ||
            relative.startsWith("com/nuvio/tv/player/") ||
            relative.startsWith("com/nuvio/tv/ui/screens/player/") ||
            relative.startsWith("com/nuvio/tv/ui/screens/iptv/player/")
    }

    private fun imports(text: String): List<String> =
        Regex("""(?m)^\s*import\s+([^\s]+)""")
            .findAll(stripComments(text))
            .map { it.groupValues[1] }
            .toList()

    private fun assertProductionFilesCollected() {
        assertTrue(
            "Architecture scan found no production files under $productionSourceRoot; " +
                "the firewall must fail closed rather than silently pass.",
            files.isNotEmpty(),
        )
    }

    private fun assertCleanPlaybackFilesCollected() {
        assertProductionFilesCollected()
        assertTrue(
            "Architecture scan found no clean playback files under " +
                "$productionSourceRoot/java/com/nuvio/tv/playback; the clean firewall must fail closed.",
            files.any { (path, _) -> isCleanPlaybackFile(path) },
        )
    }

    @Test
    fun `neutral contracts are not fork packages`() {
        // The lists are explicit (fork side = upstream absence): a new fork feature must be ADDED to both
        // before its first file lands, or upstream-aligned code could reference it unchecked.
        assertFalse("neutral contracts stay reachable", forkRef.containsMatchIn("com.nuvio.tv.core.contracts.IptvStreamSources"))
    }

    @Test
    fun `upstream-aligned code never references a fork-only feature directly`() {
        assertProductionFilesCollected()
        val violations = files
            .filter { (p, _) -> !isForkFile(p) && !isWiringFile(p) }
            .filter { (_, text) -> forkRef.containsMatchIn(stripComments(text)) }
            .map { (p, _) -> rel(p) }
            .filterNot { it in ArchBaseline.crossings }
            .sorted()
        assertTrue(
            "NEW firewall crossing(s) — reach the fork feature through a contract / Hilt-bound " +
                "interface, not a direct reference:\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    // ── mpv-engine seam (research/tv-player-mpv-engine-ownership.md, Part A, D5) ──────────────────

    /**
     * Rule A — libmpv containment. Only the frozen legacy mpv engine shell/package and the clean
     * playback.mpv adapter may name the `is.xyz.mpv` bindings / BaseMPVView, so libmpv calls can
     * never be sprayed into controllers, UI, or the engine-neutral clean core.
     * Matches the backtick-quoted `is` package reference — the plain string `"is.xyz.mpv.MPVActivity.result"`
     * (an Intent action for the *external* mpv-android app in ExternalPlayerResultContract) is not a
     * binding use and is correctly ignored.
     */
    @Test
    fun `only mpv adapter boundaries name libmpv`() {
        assertProductionFilesCollected()
        // The shell (declares the SurfaceView) + the fork-owned engine package (extracted internals:
        // property shadow, and later the ctl queue / lifecycle) are the only places libmpv is named.
        // Upstream's VOD player (converged 2026-11-04) also names libmpv in its event relay
        // (MpvEventRelay / MPV_EVENT_* constants); that file is its libmpv event boundary.
        fun isEnginePackage(rel: String) =
            rel == "com/nuvio/tv/ui/screens/player/NuvioMpvSurfaceView.kt" ||
                // Upstream's mpv-android-lib 0.2.1 lifecycle base of the shell above (sync 16).
                rel == "com/nuvio/tv/ui/screens/player/NuvioBaseMpvView.kt" ||
                rel == "com/nuvio/tv/ui/screens/player/PlayerRuntimeControllerMpvEvents.kt" ||
                rel.startsWith("com/nuvio/tv/player/mpv/") ||
                rel.startsWith("com/nuvio/tv/playback/mpv/")
        val libmpvRef = Regex("`is`\\.xyz\\.mpv|\\bBaseMPVView\\b")
        val violations = files
            .filter { (p, _) -> !isEnginePackage(rel(p)) }
            .filter { (_, text) -> libmpvRef.containsMatchIn(stripComments(text)) }
            .map { (p, _) -> rel(p) }
            .sorted()
        assertTrue(
            "Only the legacy mpv shell/package and clean playback.mpv adapter may name libmpv " +
                "(`is.xyz.mpv` / BaseMPVView):\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /**
     * Rule B — concrete-type containment. The VOD mpv view (NuvioMpvSurfaceView) belongs to the
     * VOD player package. Until 2026-11-04 this rule also forced the fork's own VOD controllers through
     * an `MpvSurface` interface; that seam (audit D4) retired with the fork VOD player, since upstream's
     * player talks to its view directly. What still matters: nothing outside the VOD player — the
     * clean live pipeline included — may reach for it.
     */
    @Test
    fun `only the VOD player package names the concrete NuvioMpvSurfaceView`() {
        assertProductionFilesCollected()
        fun inVodPlayer(rel: String) =
            rel.startsWith("com/nuvio/tv/ui/screens/player/") &&
                !rel.startsWith("com/nuvio/tv/ui/screens/player/clean/")
        val concreteRef = Regex("\\bNuvioMpvSurfaceView\\b")
        val violations = files
            .filter { (p, _) -> !inVodPlayer(rel(p)) }
            .filter { (_, text) -> concreteRef.containsMatchIn(stripComments(text)) }
            .map { (p, _) -> rel(p) }
            .sorted()
        assertTrue(
            "Only the VOD player package may name the concrete NuvioMpvSurfaceView:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    // -- clean-slate playback boundary -------------------------------------------------------------

    /**
     * The playback core is a pure Kotlin decision engine. Platform facts, persistence, provider
     * models, telemetry, dependency injection, and UI are all reached through ports defined by the
     * core; none of their implementation types may leak back into it.
     */
    @Test
    fun `clean playback core has only pure engine-neutral imports`() {
        assertCleanPlaybackFilesCollected()
        val forbiddenImport = Regex(
            """^(?:android(?:x)?\.|org\.jetbrains\.compose\.|com\.posthog\.|dagger\.|""" +
                """javax\.inject\.|jakarta\.inject\.|com\.nuvio\.tv\.ui\.|""" +
                """com\.nuvio\.tv\.data\.|com\.nuvio\.tv\.domain\.repository\.|""" +
                """com\.nuvio\.tv\.core\.(?:analytics|iptv)\.|""" +
                """com\.nuvio\.tv\.(?:core\.player|player)\.|.*\.(?:provider|storage)\.)""",
        )
        val violations = files
            .filter { (path, _) -> isCleanPlaybackPackage(path, "core") }
            .mapNotNull { (path, text) ->
                imports(text).filter(forbiddenImport::containsMatchIn).takeIf(List<String>::isNotEmpty)
                    ?.let { rel(path) + " -> " + it.joinToString() }
            }
            .sorted()
        assertTrue(
            "playback.core must stay pure Kotlin and engine-neutral; depend on core ports instead:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `live channel ports stay provider platform storage and UI neutral`() {
        assertCleanPlaybackFilesCollected()
        val forbiddenImport = Regex(
            """^(?:android(?:x)?\.|com\.nuvio\.tv\.(?:core\.iptv|data|ui|core\.di)\.|""" +
                """com\.nuvio\.tv\.playback\.(?:media3|mpv|provider|wiring)\.|dagger\.|javax\.inject\.)""",
        )
        val violations = files
            .filter { (path, _) -> isCleanPlaybackPackage(path, "live") }
            .mapNotNull { (path, text) ->
                imports(text).filter(forbiddenImport::containsMatchIn)
                    .takeIf(List<String>::isNotEmpty)
                    ?.let { rel(path) + " -> " + it.joinToString() }
            }
            .sorted()
        assertTrue(
            "playback.live contains provider-neutral contracts only:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /** Direct SDK use is legal only inside the matching adapter package. */
    @Test
    fun `clean playback engine APIs stay inside their adapters`() {
        assertCleanPlaybackFilesCollected()
        val media3Ref = Regex("""\bandroidx\.media3\.""")
        val libmpvRef = Regex("""(?:`is`|is)\.xyz\.mpv\.|\bBaseMPVView\b""")
        val violations = files
            .filter { (path, _) -> isCleanPlaybackFile(path) }
            .flatMap { (path, text) ->
                val source = stripComments(text)
                buildList {
                    val ownsMedia3Boundary = isCleanPlaybackPackage(path, "media3") ||
                        isCleanPlaybackPackage(path, "mediasession")
                    if (!ownsMedia3Boundary && media3Ref.containsMatchIn(source)) {
                        add(rel(path) + " -> Media3 API")
                    }
                    if (!isCleanPlaybackPackage(path, "mpv") && libmpvRef.containsMatchIn(source)) {
                        add(rel(path) + " -> libmpv API")
                    }
                }
            }
            .sorted()
        assertTrue(
            "Only playback.media3/mediasession may use Media3 APIs and only playback.mpv may use libmpv APIs:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /** MediaSession is a system-control projection and must remain independent of both engines. */
    @Test
    fun `clean MediaSession boundary never references a playback engine or backend`() {
        assertCleanPlaybackFilesCollected()
        val forbidden = Regex(
            """\b(?:ExoPlayer|AndroidMedia3Backend|Media3Engine|AndroidMpvBackend|MpvEngine|""" +
                """MpvSurfaceHost|Media3SurfaceHost|PlaybackEngine)\b|""" +
                """\bcom\.nuvio\.tv\.playback\.(?:media3|mpv)\.""",
        )
        val violations = files
            .filter { (path, _) -> isCleanPlaybackPackage(path, "mediasession") }
            .filter { (_, text) -> forbidden.containsMatchIn(stripComments(text)) }
            .map { (path, _) -> rel(path) }
            .sorted()
        assertTrue(
            "playback.mediasession must project PlaybackSessionController only, never an engine/backend:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /**
     * The production clean implementation and the finite/VOD legacy player cannot import one
     * another in either direction. Product ingress owners may depend on clean playback contracts.
     */
    @Test
    fun `clean and legacy playback orchestration never depend on each other`() {
        assertCleanPlaybackFilesCollected()
        val legacyRef = Regex(
            """\bcom\.nuvio\.tv\.(?:core\.player|player|ui\.screens\.player|""" +
                """ui\.screens\.iptv\.player)\.""",
        )
        val cleanRef = Regex("""\bcom\.nuvio\.tv\.playback\.""")
        val violations = files.flatMap { (path, text) ->
            val source = stripComments(text)
            buildList {
                if (isCleanPlaybackFile(path) && legacyRef.containsMatchIn(source)) {
                    add(rel(path) + " -> legacy playback")
                }
                if (
                    isCleanPlaybackUiFile(path) &&
                    imports(text)
                        .filterNot { it.startsWith("com.nuvio.tv.ui.screens.player.clean.") }
                        .any(legacyRef::containsMatchIn)
                ) {
                    add(rel(path) + " -> legacy playback")
                }
                if (isLegacyPlaybackOrchestration(path) && cleanRef.containsMatchIn(source)) {
                    add(rel(path) + " -> clean playback")
                }
            }
        }.sorted()
        assertTrue(
            "Clean playback and finite/VOD legacy playback must remain isolated:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `clean player UI is distinct from frozen legacy player paths`() {
        val cleanUi = "/repo/app/src/main/java/com/nuvio/tv/ui/screens/player/clean/CleanLivePlayerScreen.kt"
        val legacyUi = "/repo/app/src/main/java/com/nuvio/tv/ui/screens/player/PlayerScreen.kt"

        assertTrue(isCleanPlaybackUiFile(cleanUi))
        assertFalse(isLegacyPlaybackOrchestration(cleanUi))
        assertFalse(isCleanPlaybackUiFile(legacyUi))
        assertTrue(isLegacyPlaybackOrchestration(legacyUi))
    }

    /** Device identity may describe a verified quirk; it may never become an inline policy branch. */
    @Test
    fun `clean device identity checks live only in Android capability and quirk providers`() {
        assertCleanPlaybackFilesCollected()
        val deviceIdentityRef = Regex(
            """\b(?:android\.os\.)?Build\.(?:MODEL|MANUFACTURER|BRAND|DEVICE|HARDWARE|PRODUCT|""" +
                """SOC_MODEL|SOC_MANUFACTURER)\b""",
        )
        val violations = files
            .filter { (path, _) ->
                isCleanPlaybackFile(path) && !isCleanPlaybackPackage(path, "android")
            }
            .filter { (_, text) -> deviceIdentityRef.containsMatchIn(stripComments(text)) }
            .map { (path, _) -> rel(path) }
            .sorted()
        assertTrue(
            "Device model/manufacturer checks belong in playback.android capability/quirk providers:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /**
     * Settings persist intent and UI sends session commands. Neither layer may construct an adapter
     * or invoke an engine-shaped mutable API directly.
     */
    @Test
    fun `clean settings and UI never construct or configure engines`() {
        assertCleanPlaybackFilesCollected()
        val adapterRef = Regex("""\bcom\.nuvio\.tv\.playback\.(?:media3|mpv)\.""")
        val engineConstruction = Regex(
            """\b(?:ExoPlayer\s*\.\s*Builder|SimpleExoPlayer|Media3Engine|LibmpvEngine|MpvEngine)\s*\(""",
        )
        val directEngineCall = Regex(
            """\b(?:engine|player|exoPlayer|mpv)\s*\.\s*(?:set[A-Z]\w*|prepare|build|""" +
                """release|stop|play|pause)\s*\(""",
        )
        val violations = files
            .filter { (path, _) ->
                isCleanPlaybackPackage(path, "settings") || isCleanPlaybackPackage(path, "ui")
            }
            .mapNotNull { (path, text) ->
                val source = stripComments(text)
                buildList {
                    if (adapterRef.containsMatchIn(source)) add("adapter dependency")
                    if (engineConstruction.containsMatchIn(source)) add("engine construction")
                    if (directEngineCall.containsMatchIn(source)) add("direct engine mutation")
                }.takeIf(List<String>::isNotEmpty)?.let { rel(path) + " -> " + it.joinToString() }
            }
            .sorted()
        assertTrue(
            "playback.settings/ui must use preferences and PlaybackSessionController, not engines:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `clean settings view model only owns preference presentation`() {
        assertCleanPlaybackFilesCollected()
        val target = "com/nuvio/tv/ui/screens/settings/CleanPlaybackSettingsViewModel.kt"
        val forbidden = Regex(
            """\b(?:PlaybackSessionController|PlaybackSession|PlaybackEngine|PlayerSettingsDataStore)\b|""" +
                """\bcom\.nuvio\.tv\.playback\.(?:media3|mpv)\.""",
        )
        val violations = files
            .filter { (path, _) -> rel(path) == target }
            .filter { (_, text) -> forbidden.containsMatchIn(stripComments(text)) }
            .map { (path, _) -> rel(path) }
        assertTrue(
            "Clean settings ViewModel persists/resolves intent and never owns a player or engine:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /** The live presentation projection is a pure view of snapshots, never a new decision owner. */
    @Test
    fun `clean live presentation never depends on platform engine or provider implementations`() {
        assertCleanPlaybackFilesCollected()
        val target = "com/nuvio/tv/playback/ui/LivePlaybackUiPresentation.kt"
        val forbidden = Regex(
            """^(?:android\.|androidx\.|com\.nuvio\.tv\.playback\.(?:media3|mpv|provider)\.|""" +
                """com\.nuvio\.tv\.core\.iptv\.|com\.nuvio\.tv\.ui\.)""",
        )
        val violations = files
            .filter { (path, _) -> rel(path) == target }
            .flatMap { (_, text) -> imports(text).filter(forbidden::containsMatchIn) }
            .sorted()
        assertTrue(
            "Live playback presentation may import only engine-neutral clean contracts:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    // ── R7: every IPTV / Live TV loading state has a deadline and a terminal outcome ─────────────

    /** The IPTV / Live TV sources R7 covers: the fork's IPTV packages, live-channel playback, and the IPTV
     *  settings screens (TV keeps those under ui/screens/settings, named for the playlist feature). */
    private fun isIptvOrLiveTvFile(path: String): Boolean {
        val relative = rel(path)
        val name = relative.substringAfterLast('/')
        return relative.startsWith("com/nuvio/tv/core/iptv/") ||
            relative.startsWith("com/nuvio/tv/ui/screens/iptv/") ||
            relative.startsWith("com/nuvio/tv/ui/screens/livetv/") ||
            relative.startsWith("com/nuvio/tv/playback/live/") ||
            // DR-53: Ask adopts BoundedLoad, so R7 covers it as it does IPTV.
            relative.startsWith("com/nuvio/tv/core/assistant/") ||
            relative.startsWith("com/nuvio/tv/ui/screens/assistant/") ||
            (relative.startsWith("com/nuvio/tv/ui/screens/settings/") &&
                (name.startsWith("Xtream") || name.startsWith("Iptv") || name.startsWith("Playlist")))
    }

    /**
     * R7 — the TV twin of the KMP repos' ArchitectureTest R7 (repo-root CLAUDE.md, "every loading state has a
     * deadline and a terminal outcome"). "Live TV spins forever" was fixed path by path three times and came
     * back each time, because any code could switch a loading flag on with nothing guaranteeing it ever
     * switched off. So a loading state is entered only through BoundedLoad (core/iptv/BoundedLoad.kt:
     * deadline + Loaded/Empty/Failed, failure never "empty"): this forbids a raw Boolean loading flag set to
     * true, a `loading by remember { mutableStateOf(true) }`, and building a LoadStatus.Loading anywhere but
     * BoundedLoad.kt. Main sources only; tests may build any state. No baseline — every hit was migrated when
     * the rule landed, so there is nothing to grandfather.
     */
    @Test
    fun `IPTV and Live TV loading states are entered only through BoundedLoad (R7)`() {
        assertProductionFilesCollected()
        val scoped = files.filter { (p, _) -> isIptvOrLiveTvFile(p) }
        assertTrue("R7 found no IPTV sources to scan; it must fail closed", scoped.size > 20)
        val rawFlagOn = Regex("""\b\w*[lL]oading\w*\s*=\s*true\b""")
        val rememberedOn = Regex("""\b\w*[lL]oading\w*\s+by\s+remember[^\n]*mutableStateOf\(\s*true\s*\)""")
        val builtLoading = Regex("""\bLoadStatus\.Loading\s*\(""")
        val violations = scoped
            .filterNot { (p, _) -> rel(p) == "com/nuvio/tv/core/iptv/BoundedLoad.kt" }
            .flatMap { (p, text) ->
                // Comments blanked line-for-line, so a hit reports its real line number.
                text.replace(Regex("""/\*[\s\S]*?\*/""")) { m -> "\n".repeat(m.value.count { it == '\n' }) }
                    .replace(Regex("""(?m)^\s*//.*$"""), "")
                    .lines().withIndex()
                    .filter { (_, line) -> rawFlagOn.containsMatchIn(line) || rememberedOn.containsMatchIn(line) || builtLoading.containsMatchIn(line) }
                    .map { (i, line) -> "${rel(p)}:${i + 1}: ${line.trim()}" }
            }
        assertTrue(
            "IPTV/Live TV loading state entered outside BoundedLoad — use BoundedLoad.begin/run so it always ends:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    // ── R8: Application.onCreate stays off the headless-start critical path ─────────────────────

    /**
     * R8 — `Application.onCreate` runs for every process start, including headless JobService, receiver
     * and bind starts that must finish inside the system's bindApplication timeout. PostHog app_exit
     * traces (2026-11, 257 TV `anr` exits at importance 300) put the main thread inside Hilt field
     * injection of NuvioApplication: eager `@Inject lateinit var` fields built the Supabase/Ktor client,
     * Room and every sync service before the first line of onCreate. So:
     * - no `runBlocking` in NuvioApplication (a bounded off-main read is StartupPrefetch's job);
     * - every injected field is `dagger.Lazy<…>` unless it is on the short, cheap allow-list below.
     *   A new starter goes into core/startup/StartupWorkPolicy's table, not into an eager field.
     */
    @Test
    fun `NuvioApplication does not block or build heavy graphs on the main thread (R8)`() {
        assertProductionFilesCollected()
        val app = files.firstOrNull { (p, _) -> p.endsWith("/com/nuvio/tv/NuvioApplication.kt") }
        assertTrue("R8 could not find NuvioApplication.kt; it must fail closed", app != null)
        val text = stripComments(app!!.second)
        val violations = r8Violations(text)
        assertTrue(
            "NuvioApplication must stay cheap on Main for headless starts — use dagger.Lazy + StartupWorkPolicy:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /** R8 must not be bypassable by annotation use-site targets, extra modifiers or annotations. */
    @Test
    fun `R8 catches eager injection written in bypass forms`() {
        val bypasses = listOf(
            "@field:Inject lateinit var a: com.example.Heavy",
            "@Inject internal lateinit var b: com.example.Heavy",
            "@Inject\n    private lateinit var c: com.example.Heavy",
            "@set:Inject @Named(\"x\") lateinit var d: com.example.Heavy",
            "@Inject @JvmField var e: com.example.Heavy? = null",
        )
        bypasses.forEach { field ->
            val src = "class NuvioApplication : Application() {\n    $field\n}"
            assertFalse("R8 must flag: $field", r8Violations(src).isEmpty())
        }
        assertTrue(
            "lazy and allow-listed fields stay legal",
            r8Violations(
                "@Inject lateinit var x: dagger.Lazy<com.example.Heavy>\n" +
                    "@field:Inject lateinit var y: com.nuvio.tv.data.mediaserver.ServerTrust",
            ).isEmpty(),
        )
    }

    private val r8CheapEager = setOf(
        "com.nuvio.tv.core.lifecycle.AppForegroundTracker", // empty constructor
        "SentrySettingsDataStore", // DataStore handle, no I/O
        "com.nuvio.tv.core.telemetry.TelemetryService", // context + consent store
        "com.nuvio.tv.data.local.ProfileDataStoreFactory", // context only
        "com.nuvio.tv.data.mediaserver.ServerTrust", // one SharedPreferences handle
        "com.nuvio.tv.core.recordings.api.RecordingsPort", // "cheap (no I/O)"; receivers need it headless
    )

    /** Any use-site target (`@field:`/`@set:`), then any annotations or modifiers, then `var name: Type`. */
    private val r8InjectField = Regex(
        """@(?:\w+:)?Inject\b(?:\s+(?:@[\w.:]+(?:\([^)]*\))?|private|internal|protected|public|override|open|final|lateinit))*\s+var\s+(\w+)\s*:\s*([\w.]+(?:<[\w.<>, ?]*>)?)""",
    )

    private fun r8Violations(text: String): List<String> {
        val violations = mutableListOf<String>()
        if (Regex("""\brunBlocking\b""").containsMatchIn(text)) violations += "runBlocking in NuvioApplication"
        val fields = r8InjectField.findAll(text).toList()
        fields.forEach { m ->
            val type = m.groupValues[2]
            if (!type.startsWith("dagger.Lazy<") && type !in r8CheapEager) violations += "eager field ${m.groupValues[1]}: $type"
        }
        // Fail closed: an @Inject site the field pattern could not read is a violation, not a pass.
        val sites = Regex("""@(?:\w+:)?Inject\b""").findAll(text).count()
        if (sites != fields.size) violations += "unrecognised @Inject form ($sites sites, ${fields.size} parsed)"
        return violations
    }
}
