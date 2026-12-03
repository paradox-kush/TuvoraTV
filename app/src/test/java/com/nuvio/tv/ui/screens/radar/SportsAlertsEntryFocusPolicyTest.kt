package com.nuvio.tv.ui.screens.radar

import com.nuvio.tv.ui.screens.radar.SportsAlertsEntryFocusPolicy.OkAction
import com.nuvio.tv.ui.screens.radar.SportsAlertsEntryFocusPolicy.Row
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Sports alerts settings must not open on a row where OK changes a setting. On a device pass, one stray OK on the
 * "Alerts" toggle (the old entry row) switched every alert off; "Teams you follow" then cycled its level on OK.
 */
class SportsAlertsEntryFocusPolicyTest {

    @Test
    fun `with alerts on, focus starts on the teams level row`() {
        assertEquals("entry row with alerts on", Row.TEAMS_LEVEL, SportsAlertsEntryFocusPolicy.entryRow(alertsEnabled = true))
    }

    @Test
    fun `OK on the entry row opens a picker and changes nothing`() {
        val entry = SportsAlertsEntryFocusPolicy.entryRow(alertsEnabled = true)
        assertEquals("OK on the entry row", OkAction.OPEN_PICKER, SportsAlertsEntryFocusPolicy.okAction(entry))
    }

    @Test
    fun `both level rows open the picker, as upstream multi-value rows do`() {
        assertEquals("teams level", OkAction.OPEN_PICKER, SportsAlertsEntryFocusPolicy.okAction(Row.TEAMS_LEVEL))
        assertEquals("leagues level", OkAction.OPEN_PICKER, SportsAlertsEntryFocusPolicy.okAction(Row.LEAGUES_LEVEL))
    }

    @Test
    fun `with alerts off the other rows are disabled, so entry stays on the only focusable row`() {
        assertEquals("entry row with alerts off", Row.ALERTS_TOGGLE, SportsAlertsEntryFocusPolicy.entryRow(alertsEnabled = false))
    }
}
