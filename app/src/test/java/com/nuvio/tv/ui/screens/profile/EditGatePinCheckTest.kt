package com.nuvio.tv.ui.screens.profile

import com.nuvio.tv.core.profile.ProfileEditPinCheck
import com.nuvio.tv.data.remote.supabase.SupabaseProfilePinVerifyResult
import org.junit.Assert.assertEquals
import org.junit.Test

/** `verify_profile_pin` -> gate outcome. Anything that is not an answer fails closed. */
class EditGatePinCheckTest {
    @Test
    fun answersMapToUnlockedOrRejected() {
        assertEquals("unlocked", ProfileEditPinCheck.Unlocked,
            editGatePinCheckOf(Result.success(SupabaseProfilePinVerifyResult(unlocked = true))))
        assertEquals("lockout delay kept", ProfileEditPinCheck.Rejected(30),
            editGatePinCheckOf(Result.success(SupabaseProfilePinVerifyResult(unlocked = false, retryAfterSeconds = 30))))
    }

    @Test
    fun errorsAndTimeoutsFailClosed() {
        assertEquals("RPC error", ProfileEditPinCheck.Failed, editGatePinCheckOf(Result.failure(RuntimeException("boom"))))
        assertEquals("deadline (null)", ProfileEditPinCheck.Failed, editGatePinCheckOf(null))
    }
}
