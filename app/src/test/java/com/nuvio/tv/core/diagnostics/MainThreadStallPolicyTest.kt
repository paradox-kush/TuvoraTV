package com.nuvio.tv.core.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MainThreadStallPolicyTest {
    private fun probe(
        atMs: Long,
        java: Thread.State? = Thread.State.RUNNABLE,
        kernel: Char? = 'S',
        cpuMs: Long? = 0L,
        faults: Long? = 0L,
    ) = MainThreadStallPolicy.Probe(atMs, java, kernel, cpuMs, faults)

    /** Starts a stall whose posted ack has been waiting since [since]; returns the policy. */
    private fun stalledPolicy(since: Long = 0L, now: Long = 1_000L): MainThreadStallPolicy {
        val policy = MainThreadStallPolicy()
        policy.onTick(nowMs = now, pendingSinceMs = since, lastAckMs = since, debuggerAttached = false)
        return policy
    }

    private fun causeOf(vararg probes: MainThreadStallPolicy.Probe): Any? {
        val policy = stalledPolicy()
        probes.forEach(policy::recordSample)
        return policy.summary()["cause"]
    }

    @Test
    fun aWaitBelowTheThresholdIsNotAStall() {
        val action = MainThreadStallPolicy().onTick(nowMs = 900L, pendingSinceMs = 0L, lastAckMs = 0L, debuggerAttached = false)

        assertEquals(MainThreadStallPolicy.TickAction.NONE, action)
    }

    @Test
    fun aStallStartsAtTheThresholdWithASampleAndAScopeWrite() {
        val action = MainThreadStallPolicy().onTick(nowMs = 1_000L, pendingSinceMs = 0L, lastAckMs = 0L, debuggerAttached = false)

        assertTrue(action.sample)
        assertTrue(action.writeScope)
        assertNull(action.recovery)
    }

    @Test
    fun scopeWritesAreThrottledWhileEveryTickSamples() {
        val policy = MainThreadStallPolicy()
        val actions = (2..6).map { tick ->
            policy.onTick(nowMs = tick * 500L, pendingSinceMs = 0L, lastAckMs = 0L, debuggerAttached = false)
        }

        assertEquals(listOf(true, true, true, true, true), actions.map { it.sample })
        assertEquals(listOf(true, false, false, false, true), actions.map { it.writeScope })
    }

    @Test
    fun aLongStallThatRecoversLeavesABreadcrumbWithItsCauseAndClearsTheScope() {
        val policy = stalledPolicy()
        policy.recordSample(probe(1_000L, cpuMs = 100L, kernel = 'R'))
        policy.onTick(nowMs = 3_000L, pendingSinceMs = 0L, lastAckMs = 0L, debuggerAttached = false)
        policy.recordSample(probe(3_000L, cpuMs = 1_900L, kernel = 'R'))

        val action = policy.onTick(nowMs = 4_500L, pendingSinceMs = null, lastAckMs = 4_200L, debuggerAttached = false)

        val recovery = assertNotNullAnd(action.recovery)
        assertEquals("main thread blocked 4200 ms, busy", recovery.breadcrumb)
        assertTrue(recovery.clearScope)
        assertFalse(action.sample)
    }

    @Test
    fun aShortStallThatRecoversClearsTheScopeWithoutABreadcrumb() {
        val policy = stalledPolicy(now = 1_500L)

        val recovery = assertNotNullAnd(
            policy.onTick(nowMs = 2_000L, pendingSinceMs = null, lastAckMs = 1_600L, debuggerAttached = false).recovery,
        )

        assertNull(recovery.breadcrumb)
        assertTrue(recovery.clearScope)
    }

    @Test
    fun anAckWithNoStallInProgressDoesNothing() {
        val action = MainThreadStallPolicy().onTick(nowMs = 500L, pendingSinceMs = null, lastAckMs = 10L, debuggerAttached = false)

        assertEquals(MainThreadStallPolicy.TickAction.NONE, action)
    }

    @Test
    fun aDebuggerPauseIsNeverSampledAndAbandonsAStallWithoutABreadcrumb() {
        assertEquals(
            MainThreadStallPolicy.TickAction.NONE,
            MainThreadStallPolicy().onTick(nowMs = 5_000L, pendingSinceMs = 0L, lastAckMs = 0L, debuggerAttached = true),
        )

        val recovery = assertNotNullAnd(
            stalledPolicy().onTick(nowMs = 6_000L, pendingSinceMs = 0L, lastAckMs = 0L, debuggerAttached = true).recovery,
        )
        assertNull(recovery.breadcrumb)
        assertTrue(recovery.clearScope)
    }

    @Test
    fun theCauseSeparatesOurWorkFromTheDeviceAndFromOtherThreads() {
        assertEquals("busy", causeOf(probe(0L, kernel = 'R'), probe(2_000L, kernel = 'R', cpuMs = 1_500L)))
        assertEquals("disk", causeOf(probe(0L, kernel = 'D'), probe(2_000L, kernel = 'D', cpuMs = 50L, faults = 400L)))
        assertEquals("lock", causeOf(probe(0L, Thread.State.BLOCKED), probe(2_000L, Thread.State.BLOCKED)))
        assertEquals("waiting", causeOf(probe(0L, Thread.State.WAITING), probe(2_000L, Thread.State.TIMED_WAITING), probe(3_000L, Thread.State.WAITING)))
        assertEquals("starved", causeOf(probe(0L, kernel = 'R'), probe(2_000L, kernel = 'R', cpuMs = 100L)))
        assertEquals("native_call", causeOf(probe(0L), probe(2_000L)))
        assertEquals("unknown", causeOf())
    }

    @Test
    fun aSecondStallStartsFromZero() {
        val policy = stalledPolicy()
        policy.recordSample(probe(1_000L, kernel = 'D', faults = 10L))
        policy.recordSample(probe(1_500L, kernel = 'D', faults = 900L))
        policy.onTick(nowMs = 2_000L, pendingSinceMs = null, lastAckMs = 1_900L, debuggerAttached = false)

        policy.onTick(nowMs = 9_000L, pendingSinceMs = 7_500L, lastAckMs = 7_000L, debuggerAttached = false)
        policy.recordSample(probe(9_000L, Thread.State.BLOCKED, faults = 900L))

        val summary = policy.summary()
        assertEquals(1, summary["samples"])
        assertEquals(0L, summary["disk_faults"])
        assertEquals("lock", summary["cause"])
    }

    @Test
    fun theSummaryCarriesOnlyDurationsCountsAndStateNames() {
        val policy = stalledPolicy(now = 1_750L)
        policy.recordSample(probe(1_750L, Thread.State.TIMED_WAITING))

        val summary = policy.summary()

        assertEquals(
            setOf("blocked_ms", "samples", "cause", "cpu_ms", "disk_faults", "disk_waits", "java_states"),
            summary.keys,
        )
        assertEquals(1_750L, summary["blocked_ms"])
        assertEquals(listOf("timed_waiting x1"), summary["java_states"])
    }

    @Test
    fun aProbeReadsTheKernelsCountersPastAThreadNameWithSpacesAndBrackets() {
        val stat = "4431 (tuvora (tv) x) R 1 4431 0 0 -1 1077936448 5000 0 321 0 250 50 0 0 10 -10 88 0 1 2 3"

        val probe = MainThreadStallPolicy.probeOf(10L, Thread.State.RUNNABLE, stat, ticksPerSecond = 100L)

        assertEquals(MainThreadStallPolicy.Probe(10L, Thread.State.RUNNABLE, 'R', 3_000L, 321L), probe)
    }

    @Test
    fun anUnreadableStatFileStillGivesTheJavaState() {
        val none = MainThreadStallPolicy.Probe(10L, Thread.State.BLOCKED, null, null, null)

        assertEquals(none, MainThreadStallPolicy.probeOf(10L, Thread.State.BLOCKED, null, 100L))
        assertEquals(none, MainThreadStallPolicy.probeOf(10L, Thread.State.BLOCKED, "", 100L))
        assertEquals("lock", causeOf(none))
        assertNotNull(stalledPolicy().summary())
    }

    private fun <T : Any> assertNotNullAnd(value: T?): T {
        assertNotNull(value)
        return value!!
    }
}
