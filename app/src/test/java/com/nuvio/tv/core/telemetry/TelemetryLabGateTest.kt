package com.nuvio.tv.core.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * QA lab (owner decision 2026-12-01): with `debug.tuvora.qa_lab` = 1 the app sends NO telemetry at all. Before this gate
 * the lab's nightly installs sent real first launches, errors and session summaries (hundreds of fake installs a fortnight).
 */
class TelemetryLabGateTest {

    @Test
    fun onlyALiteralOneIsTheLab() {
        assertTrue("1", TelemetryLabGate.isLab("1"))
        assertTrue("1 with blanks", TelemetryLabGate.isLab(" 1\n"))
        assertFalse("unset property reads as empty", TelemetryLabGate.isLab(""))
        assertFalse("unreadable", TelemetryLabGate.isLab(null))
        assertFalse("0", TelemetryLabGate.isLab("0"))
        assertFalse("true is not 1", TelemetryLabGate.isLab("true"))
        assertFalse("11", TelemetryLabGate.isLab("11"))
    }

    @Test
    fun thePropertyNameStaysWhatTheLabSets() {
        assertEquals("property", "debug.tuvora.qa_lab", TelemetryLabGate.ANDROID_PROPERTY)
    }

    @Test
    fun theLabOverridesTheUsersReportsSwitch() {
        assertFalse("lab + switch on", TelemetryLabGate.effectiveConsent(userConsent = true, lab = true))
        assertFalse("lab + switch off", TelemetryLabGate.effectiveConsent(userConsent = false, lab = true))
        assertTrue("user + switch on", TelemetryLabGate.effectiveConsent(userConsent = true, lab = false))
        assertFalse("user + switch off", TelemetryLabGate.effectiveConsent(userConsent = false, lab = false))
    }
}
