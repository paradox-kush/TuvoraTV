package com.nuvio.tv.ui.components

import com.nuvio.tv.domain.model.ExperienceMode

/**
 * Which of upstream's first-run setup screens ("Choose your Tuvora experience", "Set up add-ons") a launch needs.
 * Pure, so the store-posture rule (DR-59) is tested without Android.
 */
object FirstRunSetupPolicy {

    data class Decision(
        /** The mode to treat as chosen; null means "ask". */
        val effectiveMode: ExperienceMode?,
        val needsExperienceSelection: Boolean,
        val needsEssentialAddonSetup: Boolean,
        /** True when the mode must be stored now because the screen that would ask for it is skipped. */
        val persistEffectiveMode: Boolean,
    )

    fun decide(
        addonsEnabled: Boolean,
        storedMode: ExperienceMode?,
        layoutChosen: Boolean,
        hasInstalledAddons: Boolean,
        addonSetupSkipped: Boolean,
    ): Decision {
        val upstreamMode = storedMode ?: if (layoutChosen) ExperienceMode.ADVANCED else null
        // Without add-ons both screens only talk about add-ons, so a fresh install takes upstream's Essential path
        // (simple settings, Modern layout, straight to Home) as if it had been picked, and that choice is stored once.
        val resolveForStore = !addonsEnabled && upstreamMode == null
        val effectiveMode = if (resolveForStore) ExperienceMode.ESSENTIAL else upstreamMode
        return Decision(
            effectiveMode = effectiveMode,
            needsExperienceSelection = effectiveMode == null,
            needsEssentialAddonSetup = addonsEnabled &&
                effectiveMode == ExperienceMode.ESSENTIAL &&
                !hasInstalledAddons && !addonSetupSkipped,
            persistEffectiveMode = resolveForStore,
        )
    }
}
