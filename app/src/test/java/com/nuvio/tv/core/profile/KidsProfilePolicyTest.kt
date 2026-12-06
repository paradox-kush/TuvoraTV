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
    fun noResolvedActiveProfileIsTreatedAsAdult() {
        // Active id not in the list yet (first launch / mid-pull): there is no kids profile to protect.
        assertTrue("unknown active -> enabled", KidsProfilePolicy.canChangeKidsFlag(null))
    }
}
