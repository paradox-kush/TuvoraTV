package com.nuvio.tv.core.profile

import com.nuvio.tv.domain.model.UserProfile

/**
 * Who may flip a profile's kids marker (assistant design D52, research/assistant-ux/PATTERN.md §4.7).
 *
 * The marker only turns the Tuvora Assistant off; it does not filter content.
 *
 * `active` is the profile whose session the editor was opened FROM — never "the last-active
 * profile". From the profile picker nobody is inside a profile, so `active` is null and the flag
 * can change. Only an editor opened from inside a kids-profile session is locked. Same names and
 * rule as the KMP twins.
 */
object KidsProfilePolicy {
    fun canChangeKidsFlag(active: UserProfile?): Boolean = active?.isKids != true

    /**
     * Save-time backstop: the flag to store given the stored value ([current]) and what the editor
     * asked for ([requested]). Takes the same explicit [active] as the UI check, so a parent saving
     * from the picker is never silently overruled by whoever used the TV last.
     */
    fun kidsFlagToSave(active: UserProfile?, current: Boolean, requested: Boolean): Boolean =
        if (canChangeKidsFlag(active)) requested else current
}
