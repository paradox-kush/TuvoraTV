package com.nuvio.tv.core.recordings

import android.app.Application
import android.content.Intent
import android.os.Looper
import com.nuvio.tv.core.recordings.api.FireResult
import com.nuvio.tv.core.recordings.api.ListingInfo
import com.nuvio.tv.core.recordings.api.Recording
import com.nuvio.tv.core.recordings.api.RecordingCapabilities
import com.nuvio.tv.core.recordings.api.RecordingChannel
import com.nuvio.tv.core.recordings.api.RecordingSchedule
import com.nuvio.tv.core.recordings.api.CaptureMode
import com.nuvio.tv.core.recordings.api.RecordingProblem
import com.nuvio.tv.core.recordings.api.RecordingStatus
import com.nuvio.tv.core.recordings.api.RecordingsAccess
import com.nuvio.tv.core.recordings.api.RecordingsPort
import com.nuvio.tv.core.recordings.api.RecordingsState
import com.nuvio.tv.core.recordings.api.ScheduleResult
import com.nuvio.tv.core.recordings.internal.AndroidRecordingAlarms
import com.nuvio.tv.core.recordings.internal.RecordingInterruptionPolicy
import com.nuvio.tv.core.recordings.internal.RecordingService
import com.nuvio.tv.core.recordings.internal.RecordingSystemReceiver
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

private class FakePort(
    stateFlow: MutableStateFlow<RecordingsState> = MutableStateFlow(RecordingsState()),
    val progressFlow: MutableStateFlow<Map<String, Long>> = MutableStateFlow(emptyMap()),
    val onFire: suspend (String) -> FireResult = { FireResult.Saved },
    val onRearm: suspend () -> Unit = {},
    val onNotStarted: (String, RecordingProblem) -> Recording? = { _, _ -> null },
    val onInterrupt: suspend (String, RecordingProblem) -> Recording? = { _, _ -> null },
) : RecordingsPort {
    val cancelled = ArrayList<String>()
    val notStartedCalls = java.util.Collections.synchronizedList(ArrayList<Pair<String, RecordingProblem>>())
    val interruptCalls = java.util.Collections.synchronizedList(ArrayList<Pair<String, RecordingProblem>>())
    override suspend fun notStarted(scheduleId: String, problem: RecordingProblem, nowMs: Long): Recording? {
        notStartedCalls += scheduleId to problem
        return onNotStarted(scheduleId, problem)
    }
    override suspend fun interrupt(scheduleId: String, problem: RecordingProblem): Recording? {
        interruptCalls += scheduleId to problem
        return onInterrupt(scheduleId, problem)
    }
    override val state: StateFlow<RecordingsState> = stateFlow
    override val capabilities = RecordingCapabilities.ANDROID
    override fun playableUri(recording: Recording): String? = null
    override val progress: StateFlow<Map<String, Long>> = progressFlow
    override suspend fun start(nowMs: Long) {}
    override suspend fun scheduleProgramme(channel: RecordingChannel, title: String, episode: String?, description: String?, startMs: Long, endMs: Long, nowMs: Long): ScheduleResult = ScheduleResult.CannotRecord
    override suspend fun addSeriesRule(channel: RecordingChannel, title: String, keepLast: Int, listings: List<ListingInfo>, nowMs: Long, onlyNew: Boolean): List<RecordingSchedule> = emptyList()
    override suspend fun saveRule(rule: com.nuvio.tv.core.recordings.api.RecordingRule) {}
    override suspend fun applyRule(ruleId: String, candidates: List<com.nuvio.tv.core.recordings.api.RuleCandidate>, nowMs: Long): List<RecordingSchedule> = emptyList()
    override suspend fun skip(scheduleId: String) {}
    override suspend fun expandSeries(ruleId: String, listings: List<ListingInfo>, nowMs: Long): List<RecordingSchedule> = emptyList()
    override suspend fun cancel(scheduleId: String) { cancelled += scheduleId }
    override suspend fun removeSeriesRule(ruleId: String, cancelUpcoming: Boolean) {}
    override suspend fun deleteRecording(id: String) {}
    override suspend fun retry(recordingId: String, nowMs: Long) {}
    override suspend fun rearmAll(nowMs: Long) = onRearm()
    override suspend fun overdueIds(nowMs: Long): List<String> = emptyList()
    override suspend fun sweepOverdue(nowMs: Long) {}
    override suspend fun fire(scheduleId: String, nowMs: Long): FireResult = onFire(scheduleId)
}

/** Counts the foreground promotions and progress refreshes the real service performs. */
private class CountingRecordingService : RecordingService() {
    var startForegroundCalls = 0
    var refreshCalls = 0
    override val notificationIntervalMs: Long get() = 20L
    override fun enterForeground(notification: android.app.Notification) {
        startForegroundCalls++
        super.enterForeground(notification)
    }
    override fun refresh(notification: android.app.Notification) {
        refreshCalls++
        super.refresh(notification)
    }
}

/** Android refuses the foreground (no exemption, or the budget is spent): startForeground throws. */
private class RefusedRecordingService : RecordingService() {
    val notices = java.util.Collections.synchronizedList(ArrayList<Pair<String, RecordingInterruptionPolicy.Notice>>())
    override fun enterForeground(notification: android.app.Notification) {
        throw IllegalStateException("ForegroundServiceStartNotAllowedException")
    }
    override fun showProblem(notice: RecordingInterruptionPolicy.Notice, scheduleId: String) {
        notices += scheduleId to notice
    }
}

/** Captures what the user is told; stops quickly after onTimeout. */
private class TimeoutRecordingService : RecordingService() {
    val notices = java.util.Collections.synchronizedList(ArrayList<Pair<String, RecordingInterruptionPolicy.Notice>>())
    override val timeoutStopGraceMs: Long get() = 50L
    override fun showProblem(notice: RecordingInterruptionPolicy.Notice, scheduleId: String) {
        notices += scheduleId to notice
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class RecordingServiceTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private fun intent(action: String, id: String) =
        Intent(app, RecordingService::class.java).setAction(action).putExtra(AndroidRecordingAlarms.EXTRA_SCHEDULE_ID, id)

    private fun awaitStopped(shadow: org.robolectric.shadows.ShadowService): Boolean {
        val end = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (shadow.isStoppedBySelf) return true
            Thread.sleep(20)
        }
        return false
    }

    @Test
    fun `a stale notification Cancel for nothing running stops the service`() {
        val port = FakePort().also { RecordingsAccess.register(it) }
        val ctl = Robolectric.buildService(RecordingService::class.java, intent(RecordingService.ACTION_CANCEL, "gone")).create()
        ctl.startCommand(0, 7)
        val shadow = shadowOf(ctl.get())
        assertTrue("the service must not stay started with nothing to do", awaitStopped(shadow))
        assertEquals(listOf("gone"), port.cancelled)
    }

    @Test
    fun `the service stops itself with the latest start id not blindly`() {
        RecordingsAccess.register(FakePort())
        val ctl = Robolectric.buildService(RecordingService::class.java, intent(RecordingService.ACTION_FIRE, "s1")).create()
        ctl.startCommand(0, 3)
        val shadow = shadowOf(ctl.get())
        assertTrue(awaitStopped(shadow))
        assertEquals("stopSelf(startId): a newer start must not be killed by an older finish", 3, shadow.stopSelfId)
    }

    @Test
    fun `an exception in rearmAll is contained and the broadcast is always finished`() = runBlocking {
        var finished = 0
        RecordingSystemReceiver.rearmAndFinish(FakePort(onRearm = { throw IOException("disk") }), 1L) { finished++ }
        assertEquals(1, finished)
    }

    @Test
    fun `cancellation in rearmAll is rethrown and the broadcast still finished`() = runBlocking {
        var finished = 0
        var thrown: Throwable? = null
        try {
            RecordingSystemReceiver.rearmAndFinish(FakePort(onRearm = { throw CancellationException("x") }), 1L) { finished++ }
        } catch (e: CancellationException) {
            thrown = e
        }
        assertTrue("cancellation must propagate", thrown is CancellationException)
        assertEquals(1, finished)
    }

    @Test
    fun `progress samples refresh the notification and startForeground is called once per start`() {
        val recording = Recording(
            id = "r1", scheduleId = "s1", channelKey = "c", channelName = "C", title = "Show", episode = null,
            description = null, programmeStartMs = 0, programmeEndMs = 3_600_000, startedAtMs = 0, endedAtMs = null,
            status = RecordingStatus.RECORDING, mode = CaptureMode.values().first(), fileName = "f.ts",
        )
        val progress = MutableStateFlow<Map<String, Long>>(emptyMap())
        val release = java.util.concurrent.CountDownLatch(1)
        RecordingsAccess.register(
            FakePort(
                stateFlow = MutableStateFlow(RecordingsState(recordings = listOf(recording))),
                progressFlow = progress,
                onFire = { release.await(5, java.util.concurrent.TimeUnit.SECONDS); FireResult.Saved },
            ),
        )
        val ctl = Robolectric.buildService(CountingRecordingService::class.java, intent(RecordingService.ACTION_FIRE, "s1")).create()
        ctl.startCommand(0, 1)
        val service = ctl.get()
        for (i in 1..6) {
            progress.value = mapOf("r1" to i * 1_000_000L)
            Thread.sleep(80)
            shadowOf(Looper.getMainLooper()).idle()
        }
        release.countDown()
        assertTrue("progress must be pushed through notify, got ${service.refreshCalls}", service.refreshCalls >= 2)
        assertEquals("startForeground once per start, never per progress sample", 1, service.startForegroundCalls)
        awaitStopped(shadowOf(service))
    }

    private fun recordingRow(status: RecordingStatus, problem: RecordingProblem?) = Recording(
        id = "rec:s1", scheduleId = "s1", channelKey = "c", channelName = "C", title = "The Match", episode = null,
        description = null, programmeStartMs = 0, programmeEndMs = 3_600_000, startedAtMs = 0, endedAtMs = 1,
        status = status, mode = CaptureMode.values().first(), fileName = "f.ts", problem = problem,
    )

    private fun awaitUntil(what: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + 3_000
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (what()) return true
            Thread.sleep(20)
        }
        return false
    }

    @Test
    fun `a refused startForeground records BACKGROUND_NOT_ALLOWED and tells the user which programme`() {
        val port = FakePort(onNotStarted = { _, p -> recordingRow(RecordingStatus.FAILED, p) }).also { RecordingsAccess.register(it) }
        val ctl = Robolectric.buildService(RefusedRecordingService::class.java, intent(RecordingService.ACTION_FIRE, "s1")).create()
        ctl.startCommand(0, 4)
        val service = ctl.get()
        assertTrue("the service stops once the outcome is recorded", awaitStopped(shadowOf(service)))
        assertEquals("recorded in the ledger as not allowed", listOf("s1" to RecordingProblem.BACKGROUND_NOT_ALLOWED), port.notStartedCalls.toList())
        assertTrue("the user is told", awaitUntil { service.notices.isNotEmpty() })
        assertEquals("names the programme", "Couldn't record The Match", service.notices.single().second.title)
    }

    @Test
    fun `onTimeout ends the capture with TIME_LIMIT, says the saved part is kept, and stops in time`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val port = FakePort(
            onFire = { release.await(5, java.util.concurrent.TimeUnit.SECONDS); FireResult.Saved },
            onInterrupt = { _, p -> release.countDown(); recordingRow(RecordingStatus.DONE, p) },
        ).also { RecordingsAccess.register(it) }
        val ctl = Robolectric.buildService(TimeoutRecordingService::class.java, intent(RecordingService.ACTION_FIRE, "s1")).create()
        ctl.startCommand(0, 9)
        val service = ctl.get()
        service.onTimeout(9, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        assertTrue("stopSelf within Android's few seconds", awaitStopped(shadowOf(service)))
        assertEquals("the capture is ended for the time limit", listOf("s1" to RecordingProblem.TIME_LIMIT), port.interruptCalls.toList())
        assertTrue("the user is told", awaitUntil { service.notices.isNotEmpty() })
        assertEquals(
            "what happened, and that the part is kept",
            "Android's daily background limit was reached. The part recorded so far is saved.",
            service.notices.single().second.text,
        )
    }

    @Test
    fun `onTimeout stops the service even when a capture never settles`() {
        val port = FakePort(
            onFire = { kotlinx.coroutines.awaitCancellation() },
            onInterrupt = { _, _ -> null },
        ).also { RecordingsAccess.register(it) }
        val ctl = Robolectric.buildService(TimeoutRecordingService::class.java, intent(RecordingService.ACTION_FIRE, "s1")).create()
        ctl.startCommand(0, 2)
        val service = ctl.get()
        service.onTimeout(2)
        // The backstop is a delayed post: move the looper clock past the grace period.
        val shadow = shadowOf(service)
        assertTrue("the grace backstop stops it", awaitUntil {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100))
            shadow.isStoppedBySelf
        })
        assertEquals(listOf("s1" to RecordingProblem.TIME_LIMIT), port.interruptCalls.toList())
        assertTrue("nothing settled: no claim about what was saved", service.notices.isEmpty())
    }
}
