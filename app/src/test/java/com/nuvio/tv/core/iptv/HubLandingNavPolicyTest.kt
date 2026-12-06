package com.nuvio.tv.core.iptv

import org.junit.Assert.assertEquals
import org.junit.Test

class HubLandingNavPolicyTest {
    private val hub = "xtream_hub"
    private val pops = setOf("settings", "iptv_settings?add={add}", "iptv_pairing", "iptv_setup_code")

    @Test
    fun `an add from Settings pops Settings so Back from the hub is a normal hub visit`() {
        assertEquals(
            "Settings is popped, not left under the hub",
            HubLandingNavPolicy.Plan.NavigateAndPop("settings"),
            HubLandingNavPolicy.plan("settings", hubInStack = false, hub, pops),
        )
    }

    @Test
    fun `an add from the settings add route pops that route`() {
        assertEquals(
            HubLandingNavPolicy.Plan.NavigateAndPop("iptv_settings?add={add}"),
            HubLandingNavPolicy.plan("iptv_settings?add={add}", hubInStack = false, hub, pops),
        )
    }

    @Test
    fun `a hub already in the stack is returned to never duplicated`() {
        assertEquals(
            "No second hub entry",
            HubLandingNavPolicy.Plan.ReturnToHub,
            HubLandingNavPolicy.plan("iptv_settings?add={add}", hubInStack = true, hub, pops),
        )
    }

    @Test
    fun `any other screen just opens the hub`() {
        assertEquals(HubLandingNavPolicy.Plan.NavigateOnly, HubLandingNavPolicy.plan("home", hubInStack = false, hub, pops))
        assertEquals(HubLandingNavPolicy.Plan.NavigateOnly, HubLandingNavPolicy.plan(null, hubInStack = false, hub, pops))
    }
}
