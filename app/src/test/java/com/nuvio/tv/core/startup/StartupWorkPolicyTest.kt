package com.nuvio.tv.core.startup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupWorkPolicyTest {

    @Test
    fun `headless process start runs no first-UI task`() {
        val atStart = StartupWorkPolicy.tasksFor(StartupTrigger.PROCESS_START)
        assertEquals(
            "process start runs only BACKGROUND work",
            emptyList<StartupTask>(),
            atStart.filter { StartupWorkPolicy.phase(it) != StartupPhase.BACKGROUND },
        )
    }

    @Test
    fun `network and heavy-graph starters wait for the first visible activity`() {
        val firstUi = StartupWorkPolicy.tasksFor(StartupTrigger.FIRST_ACTIVITY)
        listOf(
            StartupTask.STARTUP_SYNC, StartupTask.REALTIME_SYNC, StartupTask.DEVICE_CLAIM,
            StartupTask.XTREAM_MATCH_WARMUP, StartupTask.REC_EVENT_LOGGER, StartupTask.M3U_REKEY,
            StartupTask.SERVER_USER_STATE, StartupTask.TV_CHANNEL_SYNC, StartupTask.CALENDAR_HOME_ROW,
            StartupTask.DOWNLOADS_RESUME, StartupTask.TRACKER_SIGN_INS,
            // Upstream sync 21 starters (were MainActivity-created / startDeferredServices upstream).
            StartupTask.HOME_CATALOG_PREFETCH, StartupTask.LIBRARY_STATUS_AUTOMATION,
        ).forEach { assertTrue("$it must wait for a UI start", it in firstUi) }
    }

    @Test
    fun `work headless components need still runs in every process`() {
        val atStart = StartupWorkPolicy.tasksFor(StartupTrigger.PROCESS_START)
        listOf(
            StartupTask.IPTV_PANEL_HOSTS, StartupTask.LIVE_ENGINE_MEMORY,
            StartupTask.PLAYLIST_DNS, StartupTask.IPTV_REFRESH_SCHEDULER, StartupTask.DOWNLOADS_PORT,
            StartupTask.RECORDING_RULES,
        ).forEach { assertTrue("$it must run at process start", it in atStart) }
    }

    @Test
    fun `every task runs under exactly one trigger`() {
        val atStart = StartupWorkPolicy.tasksFor(StartupTrigger.PROCESS_START)
        val firstUi = StartupWorkPolicy.tasksFor(StartupTrigger.FIRST_ACTIVITY)
        assertEquals("all tasks covered", StartupTask.entries.toSet(), (atStart + firstUi).toSet())
        assertEquals("no task runs twice", emptySet<StartupTask>(), atStart.toSet() intersect firstUi.toSet())
    }

    @Test
    fun `first-UI work runs exactly once per process`() {
        val gate = FirstUiGate()
        assertTrue("first activity claims", gate.claim())
        assertFalse("second activity does not", gate.claim())
        assertFalse("nor any later one", gate.claim())
    }

    /**
     * B322: 1.27.0 TRANSPEED (Android 11, 32-bit, GC-starved) ANRs had Main blocked in Dagger's DoubleCheck lock
     * inside runFirstUiWork -> STARTUP_SYNC, waiting on a background PROCESS_START task building the same singletons.
     * Only hook registration that must exist before the first frame / Home may run on Main; every starter that
     * builds a service graph runs off Main.
     */
    @Test
    fun `starters that build a service graph never run on the main thread`() {
        listOf(
            StartupTask.STARTUP_SYNC, StartupTask.REALTIME_SYNC, StartupTask.DEVICE_CLAIM,
            StartupTask.XTREAM_MATCH_WARMUP, StartupTask.REC_EVENT_LOGGER, StartupTask.M3U_REKEY,
            StartupTask.SERVER_USER_STATE, StartupTask.TV_CHANNEL_SYNC,
            StartupTask.HOME_CATALOG_PREFETCH, StartupTask.LIBRARY_STATUS_AUTOMATION,
        ).forEach { assertFalse("$it must not build its graph on Main", StartupWorkPolicy.runsOnMainThread(it)) }
        StartupWorkPolicy.tasksFor(StartupTrigger.PROCESS_START)
            .forEach { assertFalse("$it is background work", StartupWorkPolicy.runsOnMainThread(it)) }
    }

    @Test
    fun `only hooks that must precede the first frame stay on the main thread`() {
        assertEquals(
            "Main-thread first-UI work",
            listOf(StartupTask.CALENDAR_HOME_ROW, StartupTask.DOWNLOADS_RESUME),
            StartupWorkPolicy.tasksFor(StartupTrigger.FIRST_ACTIVITY).filter(StartupWorkPolicy::runsOnMainThread),
        )
    }

    /**
     * Sync 21: the Home catalog prefetch waits at most 1.5 s for the add-ons, so it only helps if it starts before
     * Home composes. Queued behind the sync graph (STARTUP_SYNC, REALTIME_SYNC, XTREAM_MATCH_WARMUP...) on a budget
     * box it started after Home had already asked for the same catalogs. It is the first off-Main first-UI task.
     */
    @Test
    fun `the home catalog prefetch is the first off-main first-UI work`() {
        val offMain = StartupWorkPolicy.tasksFor(StartupTrigger.FIRST_ACTIVITY).filterNot(StartupWorkPolicy::runsOnMainThread)
        assertEquals("runs before any sync graph is built", StartupTask.HOME_CATALOG_PREFETCH, offMain.first())
        assertTrue("before the startup sync pull",
            offMain.indexOf(StartupTask.HOME_CATALOG_PREFETCH) < offMain.indexOf(StartupTask.STARTUP_SYNC))
    }
}
