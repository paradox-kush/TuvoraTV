package com.nuvio.tv.core.profile

import com.nuvio.tv.domain.model.UserProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class ProfileEditGatePolicyTest {

    private val parent = UserProfile(1, "Parent", "#111111")
    private val other = UserProfile(2, "Other adult", "#222222")
    private val kid = UserProfile(3, "Kid", "#333333", isKids = true)
    private val all = listOf(parent, other, kid)

    @Test
    fun noGuardianNeverRequiresAPin() {
        val pins = emptyMap<Int, Boolean>()
        assertEquals("no guardians", emptyList<UserProfile>(), ProfileEditGatePolicy.pinGuardians(all, pins))
        assertEquals("picker, no guardian -> open", false, ProfileEditGatePolicy.requiresPin(all, pins, null))
        assertEquals("start -> unlocked", ProfileEditGateState.Unlocked, ProfileEditGate.start(all, pins, null))
    }

    @Test
    fun oneGuardianGoesStraightToItsPin() {
        val pins = mapOf(parent.id to true)
        assertEquals("one guardian", listOf(parent), ProfileEditGatePolicy.pinGuardians(all, pins))
        assertEquals("start -> that PIN", ProfileEditGateState.EnterPin(parent), ProfileEditGate.start(all, pins, null))
    }

    @Test
    fun severalGuardiansAskWhichAdult() {
        val pins = mapOf(parent.id to true, other.id to true)
        val start = ProfileEditGate.start(all, pins, null)
        assertEquals("start -> choose", ProfileEditGateState.ChooseGuardian(listOf(parent, other)), start)
        assertEquals("choosing -> that PIN", ProfileEditGateState.EnterPin(other), ProfileEditGate.choose(start, other))
        assertEquals("a non-guardian can't be chosen", start, ProfileEditGate.choose(start, kid))
    }

    @Test
    fun aKidsProfileWithAPinIsNotAGuardian() {
        val pins = mapOf(kid.id to true)
        assertEquals("kids PIN doesn't count", emptyList<UserProfile>(), ProfileEditGatePolicy.pinGuardians(all, pins))
        assertEquals("not required", false, ProfileEditGatePolicy.requiresPin(all, pins, null))
        assertEquals("hint still shows: kids and no guardian", true, ProfileEditGatePolicy.noPinHint(all, pins))
    }

    @Test
    fun aGuardianSessionIsNotAskedButThePickerIs() {
        val pins = mapOf(parent.id to true)
        assertEquals("Settings inside the guardian's session", false, ProfileEditGatePolicy.requiresPin(all, pins, parent))
        assertEquals("picker (no session)", true, ProfileEditGatePolicy.requiresPin(all, pins, null))
        assertEquals("non-guardian adult session", true, ProfileEditGatePolicy.requiresPin(all, pins, other))
        assertEquals("kids session", true, ProfileEditGatePolicy.requiresPin(all, pins, kid))
    }

    @Test
    fun noPinHintOnlyWithKidsAndNoGuardian() {
        assertEquals("kids, no guardian", true, ProfileEditGatePolicy.noPinHint(all, emptyMap()))
        assertEquals("kids, guardian", false, ProfileEditGatePolicy.noPinHint(all, mapOf(parent.id to true)))
        assertEquals("no kids", false, ProfileEditGatePolicy.noPinHint(listOf(parent, other), emptyMap()))
    }

    private fun checking() = ProfileEditGate.submit(ProfileEditGateState.EnterPin(parent))

    @Test
    fun correctPinUnlocks() {
        assertEquals("submitted", ProfileEditGateState.EnterPin(parent, checking = true), checking())
        assertEquals("unlocked", ProfileEditGateState.Unlocked, ProfileEditGate.onPinChecked(checking(), ProfileEditPinCheck.Unlocked))
    }

    @Test
    fun wrongPinStaysOnThePinWithAnError() {
        assertEquals(
            "wrong PIN",
            ProfileEditGateState.EnterPin(parent, ProfileEditGateError.WrongPin),
            ProfileEditGate.onPinChecked(checking(), ProfileEditPinCheck.Rejected(0))
        )
    }

    @Test
    fun lockoutCarriesTheRetryDelay() {
        assertEquals(
            "lockout",
            ProfileEditGateState.EnterPin(parent, ProfileEditGateError.LockedOut(30)),
            ProfileEditGate.onPinChecked(checking(), ProfileEditPinCheck.Rejected(30))
        )
    }

    @Test
    fun anErrorOrDeadlineStaysLockedAndRetryAsksAgain() {
        val failed = ProfileEditGate.onPinChecked(checking(), ProfileEditPinCheck.Failed)
        assertEquals("error -> check failed, still shut", ProfileEditGateState.CheckFailed(parent), failed)
        assertEquals("deadline -> check failed", ProfileEditGateState.CheckFailed(parent), ProfileEditGate.onDeadline(checking()))
        assertEquals("a late success after the deadline is ignored", failed, ProfileEditGate.onPinChecked(failed, ProfileEditPinCheck.Unlocked))
        assertEquals("retry -> PIN again", ProfileEditGateState.EnterPin(parent), ProfileEditGate.retry(failed))
    }

    @Test
    fun cancelClosesUnlessAlreadyUnlocked() {
        assertEquals("cancel from PIN", ProfileEditGateState.Closed, ProfileEditGate.cancel(checking()))
        assertEquals("a late answer after cancel is ignored", ProfileEditGateState.Closed,
            ProfileEditGate.onPinChecked(ProfileEditGateState.Closed, ProfileEditPinCheck.Unlocked))
        assertEquals("unlocked stays", ProfileEditGateState.Unlocked, ProfileEditGate.cancel(ProfileEditGateState.Unlocked))
    }
}
