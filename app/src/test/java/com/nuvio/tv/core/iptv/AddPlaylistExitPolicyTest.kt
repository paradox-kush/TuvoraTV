package com.nuvio.tv.core.iptv

import org.junit.Assert.assertEquals
import org.junit.Test

/** B290: Back out of an Add playlist flow opened on the IPTV hub returns to the hub. */
class AddPlaylistExitPolicyTest {

    @Test
    fun `hub origin at the flow root returns to the hub`() {
        assertEquals("B290", AddPlaylistExitPolicy.Exit.RETURN_TO_HUB, AddPlaylistExitPolicy.onExit(AddPlaylistOrigin.HUB, atFlowRoot = true))
    }

    @Test
    fun `hub origin past the root goes back one step first`() {
        assertEquals("second step", AddPlaylistExitPolicy.Exit.POP_ONE, AddPlaylistExitPolicy.onExit(AddPlaylistOrigin.HUB, atFlowRoot = false))
    }

    @Test
    fun `settings origin always pops one`() {
        assertEquals("root", AddPlaylistExitPolicy.Exit.POP_ONE, AddPlaylistExitPolicy.onExit(AddPlaylistOrigin.SETTINGS, atFlowRoot = true))
        assertEquals("inside", AddPlaylistExitPolicy.Exit.POP_ONE, AddPlaylistExitPolicy.onExit(AddPlaylistOrigin.SETTINGS, atFlowRoot = false))
    }

    @Test
    fun `an add dialog opened on entry leaves the page when dismissed`() {
        assertEquals(
            "hub or Sports opened it", AddPlaylistExitPolicy.Exit.RETURN_TO_HUB,
            AddPlaylistExitPolicy.dialogDismissExit(openAddOnEntry = true, dialogOpenedOnEntry = true),
        )
    }

    @Test
    fun `an add dialog opened later from the list only closes`() {
        assertEquals(
            "entry dialog already used", AddPlaylistExitPolicy.Exit.POP_ONE,
            AddPlaylistExitPolicy.dialogDismissExit(openAddOnEntry = true, dialogOpenedOnEntry = false),
        )
    }

    @Test
    fun `a page opened from Settings keeps its list after the dialog closes`() {
        assertEquals(
            "Settings origin", AddPlaylistExitPolicy.Exit.POP_ONE,
            AddPlaylistExitPolicy.dialogDismissExit(openAddOnEntry = false, dialogOpenedOnEntry = false),
        )
        assertEquals("origin of a plain entry", AddPlaylistOrigin.SETTINGS, AddPlaylistExitPolicy.originOf(false))
        assertEquals("origin of an add entry", AddPlaylistOrigin.HUB, AddPlaylistExitPolicy.originOf(true))
    }
}
