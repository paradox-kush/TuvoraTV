package com.nuvio.tv.core.profile

import com.nuvio.tv.domain.model.UserProfile

/**
 * Who may flip a profile's kids marker (assistant design D52, research/assistant-ux/PATTERN.md §4.7).
 *
 * The marker only turns the Tuvora Assistant off; it does not filter content. A kids profile must
 * not be able to clear it on itself or on any other profile, so the switch is locked whenever the
 * ACTIVE profile is a kids profile. Same name and rule as the KMP twins.
 */
object KidsProfilePolicy {
    fun canChangeKidsFlag(active: UserProfile?): Boolean = active?.isKids != true
}
