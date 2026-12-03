package com.nuvio.tv.ui.screens.radar

import com.nuvio.tv.ui.screens.radar.SportsAlertsEntryFocusPolicy.Row
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Sports alerts settings must not open with focus on a toggle: on a device pass, one stray OK on the "Alerts" toggle
 * (the old entry row, always) switched every alert off.
 */
class SportsAlertsEntryFocusPolicyTest {

    @Test
    fun `with alerts on, focus starts on a row that switches nothing off`() {
        assertEquals("entry row with alerts on", Row.TEAMS_LEVEL, SportsAlertsEntryFocusPolicy.entryRow(alertsEnabled = true))
    }

    @Test
    fun `with alerts off the other rows are disabled, so entry stays on the only focusable row`() {
        assertEquals("entry row with alerts off", Row.ALERTS_TOGGLE, SportsAlertsEntryFocusPolicy.entryRow(alertsEnabled = false))
    }
}
