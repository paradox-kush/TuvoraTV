package com.nuvio.tv.core.assistant.pairing

import com.nuvio.tv.core.assistant.internal.pairing.PairingCountdown
import com.nuvio.tv.core.assistant.internal.pairing.PairingWaitPolicy
import org.junit.Assert.assertEquals
import org.junit.Test

class PairingCountdownTest {
    @Test
    fun `a fresh code is good for 5 00`() {
        assertEquals("5:00", PairingCountdown.format(PairingCountdown.remainingMs(PairingWaitPolicy.TTL_MS, 0L)))
    }

    @Test
    fun `the last second shows 0 01 and 0 00 only means ran out`() {
        assertEquals("rounded up", "0:01", PairingCountdown.format(1L))
        assertEquals("0:00", PairingCountdown.format(0L))
        assertEquals("never negative", 0L, PairingCountdown.remainingMs(1_000L, 5_000L))
        assertEquals("4:32", PairingCountdown.format(271_500L))
    }

    @Test
    fun `it ticks on the second boundaries and never spins`() {
        assertEquals(500L, PairingCountdown.nextTickMs(271_500L))
        assertEquals("a whole second left waits a whole second", 1_000L, PairingCountdown.nextTickMs(3_000L))
    }
}
