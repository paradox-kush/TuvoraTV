package com.nuvio.tv.ui.components

import com.nuvio.tv.domain.model.ExperienceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** DR-59: builds without add-ons (store flavour) never show upstream's experience or add-on setup screens. */
class FirstRunSetupPolicyTest {

    private fun decide(
        addonsEnabled: Boolean,
        storedMode: ExperienceMode? = null,
        layoutChosen: Boolean = false,
        hasInstalledAddons: Boolean = false,
        addonSetupSkipped: Boolean = false,
    ) = FirstRunSetupPolicy.decide(addonsEnabled, storedMode, layoutChosen, hasInstalledAddons, addonSetupSkipped)

    @Test
    fun `store build fresh install skips the experience screen and stores essential`() {
        val d = decide(addonsEnabled = false)
        assertFalse("experience screen must not show without add-ons", d.needsExperienceSelection)
        assertEquals("skipped screen resolves to essential", ExperienceMode.ESSENTIAL, d.effectiveMode)
        assertTrue("the resolved mode is stored once", d.persistEffectiveMode)
    }

    @Test
    fun `store build essential with no add-ons never asks to set up add-ons`() {
        val d = decide(addonsEnabled = false, storedMode = ExperienceMode.ESSENTIAL)
        assertFalse("add-on setup must not show without add-ons", d.needsEssentialAddonSetup)
        assertFalse("nothing to store when a mode exists", d.persistEffectiveMode)
    }

    @Test
    fun `store build keeps a mode the user already chose`() {
        val d = decide(addonsEnabled = false, storedMode = ExperienceMode.ADVANCED)
        assertEquals("chosen mode is kept", ExperienceMode.ADVANCED, d.effectiveMode)
        assertFalse(d.needsExperienceSelection)
        assertFalse(d.persistEffectiveMode)
    }

    @Test
    fun `store build with a layout already chosen keeps upstream's advanced fallback`() {
        val d = decide(addonsEnabled = false, layoutChosen = true)
        assertEquals("existing installs keep advanced", ExperienceMode.ADVANCED, d.effectiveMode)
        assertFalse(d.persistEffectiveMode)
    }

    @Test
    fun `full build fresh install still asks for the experience`() {
        val d = decide(addonsEnabled = true)
        assertTrue(d.needsExperienceSelection)
        assertEquals(null, d.effectiveMode)
        assertFalse(d.persistEffectiveMode)
    }

    @Test
    fun `full build essential with no add-ons still offers add-on setup`() {
        assertTrue(decide(addonsEnabled = true, storedMode = ExperienceMode.ESSENTIAL).needsEssentialAddonSetup)
    }

    @Test
    fun `full build essential setup is not shown when skipped or add-ons exist`() {
        assertFalse(decide(true, ExperienceMode.ESSENTIAL, addonSetupSkipped = true).needsEssentialAddonSetup)
        assertFalse(decide(true, ExperienceMode.ESSENTIAL, hasInstalledAddons = true).needsEssentialAddonSetup)
    }
}
