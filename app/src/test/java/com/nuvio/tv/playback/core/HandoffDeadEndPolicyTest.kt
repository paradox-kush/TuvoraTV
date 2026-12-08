package com.nuvio.tv.playback.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** B307 / B273: a refused connection must not end as "no compatible playback path". */
class HandoffDeadEndPolicyTest {

    private val deadEnd = PlaybackFailure(
        code = FailureCode.NO_ELIGIBLE_GRAPH,
        domain = FailureDomain.UNKNOWN,
        phase = FailurePhase.GRAPH_SELECTION,
        retryability = Retryability.FATAL,
        deterministic = true,
        graphRejection = GraphRejection(
            rejectedBy = GraphRejectionReason.HANDOFF_EXCLUDED,
            removedBy = mapOf(GraphRejectionReason.HANDOFF_EXCLUDED to 2),
        ),
    )

    private fun failure(code: FailureCode, retryability: Retryability = Retryability.HANDOFF_ELIGIBLE) =
        PlaybackFailure(code, FailureDomain.NETWORK, FailurePhase.ENGINE_START, retryability)

    @Test
    fun `refused connection then an unreadable-format guess reports the connection failure`() {
        // P5-T4d: Media3 could not connect, libmpv then said "loading failed" (DEMUX_FAILED), both excluded.
        val cause = HandoffDeadEndPolicy.connectionCause(
            deadEnd,
            listOf(failure(FailureCode.NETWORK_UNREACHABLE), failure(FailureCode.DEMUX_FAILED)),
            lastAttemptReceivedBytes = false,
        )
        assertEquals("the connection failure is what the viewer is told", FailureCode.NETWORK_UNREACHABLE, cause?.code)
        assertEquals("reported terminal so no further hand-off starts", Retryability.FATAL, cause?.retryability)
    }

    @Test
    fun `a timeout or TLS failure in the chain is also a connection cause`() {
        listOf(FailureCode.NETWORK_TIMEOUT, FailureCode.TLS_HANDSHAKE_FAILED).forEach { code ->
            assertEquals(
                "cause for $code",
                code,
                HandoffDeadEndPolicy.connectionCause(deadEnd, listOf(failure(code)), lastAttemptReceivedBytes = false)?.code,
            )
        }
    }

    /**
     * Lab P5-T4d re-run 2026-12-08: the refused port was retried by the live reconnect loop first; its exhaustion
     * (LIVE_RECONNECT_EXHAUSTED, which hands off only after a connection failure) started the hand-off, so the chain
     * held no raw connection code and the viewer got "Can't play" with no Retry.
     */
    @Test
    fun `an exhausted live reconnect loop is a connection cause`() {
        val cause = HandoffDeadEndPolicy.connectionCause(
            deadEnd,
            listOf(failure(FailureCode.LIVE_RECONNECT_EXHAUSTED)),
            lastAttemptReceivedBytes = false,
        )
        assertEquals("the reconnect give-up is what the viewer is told", FailureCode.LIVE_RECONNECT_EXHAUSTED, cause?.code)
        assertEquals("reported terminal so no further hand-off starts", Retryability.FATAL, cause?.retryability)
    }

    @Test
    fun `a chain with no connection failure keeps the dead end`() {
        assertNull(
            "a decoder chain keeps its own sentence",
            HandoffDeadEndPolicy.connectionCause(
                deadEnd,
                listOf(failure(FailureCode.VIDEO_DECODER_FAILED), failure(FailureCode.DEMUX_FAILED)),
                lastAttemptReceivedBytes = false,
            ),
        )
    }

    @Test
    fun `bytes on the last attempt mean the network worked`() {
        assertNull(
            HandoffDeadEndPolicy.connectionCause(
                deadEnd,
                listOf(failure(FailureCode.NETWORK_UNREACHABLE)),
                lastAttemptReceivedBytes = true,
            ),
        )
    }

    @Test
    fun `a rejection that is not a hand-off dead end is never replaced`() {
        val deviceLimit = deadEnd.copy(
            graphRejection = GraphRejection(
                rejectedBy = GraphRejectionReason.DECODER_PREFERENCE,
                removedBy = mapOf(GraphRejectionReason.DECODER_PREFERENCE to 2),
            ),
        )
        assertNull(
            HandoffDeadEndPolicy.connectionCause(
                deviceLimit,
                listOf(failure(FailureCode.NETWORK_UNREACHABLE)),
                lastAttemptReceivedBytes = false,
            ),
        )
    }
}
