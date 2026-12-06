package com.nuvio.tv.core.profile

import com.nuvio.tv.domain.model.UserProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KidsProfilePolicyTest {

    private fun profile(isKids: Boolean) = UserProfile(id = 2, name = "P", avatarColorHex = "#000000", isKids = isKids)

    @Test
    fun anAdultActiveProfileCanChangeTheFlag() {
        assertTrue("adult active -> switch enabled", KidsProfilePolicy.canChangeKidsFlag(profile(isKids = false)))
    }

    @Test
    fun aKidsActiveProfileCannotChangeTheFlag() {
        assertFalse("kids active -> switch locked", KidsProfilePolicy.canChangeKidsFlag(profile(isKids = true)))
    }

    @Test
    fun noSessionProfileIsUnlocked() {
        // null = opened from the profile picker: nobody is inside a profile.
        assertTrue("no session -> enabled", KidsProfilePolicy.canChangeKidsFlag(null))
    }

    @Test
    fun kidsFlagToSaveAppliesTheRequestWhenUnlocked() {
        assertFalse("picker: clear", KidsProfilePolicy.kidsFlagToSave(null, current = true, requested = false))
        assertTrue("picker: set", KidsProfilePolicy.kidsFlagToSave(null, current = false, requested = true))
        assertTrue("adult session: set", KidsProfilePolicy.kidsFlagToSave(profile(isKids = false), current = false, requested = true))
    }

    @Test
    fun kidsFlagToSaveKeepsTheStoredValueInsideAKidsSession() {
        assertTrue("cannot clear", KidsProfilePolicy.kidsFlagToSave(profile(isKids = true), current = true, requested = false))
        assertFalse("cannot set", KidsProfilePolicy.kidsFlagToSave(profile(isKids = true), current = false, requested = true))
    }
}
