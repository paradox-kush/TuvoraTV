package com.nuvio.tv.core.network

import com.nuvio.tv.core.auth.SessionRefreshResult
import com.nuvio.tv.core.auth.sessionRefreshResultForMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Signed-in devices: only the backend's marked 401 ends this TV's session (recover-not-eject for everything else). */
class SessionRevocationPolicyTest {
    @Test
    fun `the backend's marked 401 is a revocation`() {
        assertTrue("401 + revoked", SessionRevocationPolicy.isRevoked(401, "revoked"))
        assertTrue("case and spaces", SessionRevocationPolicy.isRevoked(401, " Revoked "))
    }

    @Test
    fun `a bare 401 or another status is never a revocation`() {
        assertFalse("bare 401 (expired JWT)", SessionRevocationPolicy.isRevoked(401, null))
        assertFalse("other header value", SessionRevocationPolicy.isRevoked(401, "other"))
        assertFalse("403 edge", SessionRevocationPolicy.isRevoked(403, "revoked"))
        assertFalse("200", SessionRevocationPolicy.isRevoked(200, "revoked"))
    }

    @Test
    fun `the revocation body is one the refresh classifier already treats as a dead session`() {
        // nuvio-backend check_request() message: any path that surfaces the RPC error also ejects correctly.
        assertEquals(
            "revocation message must classify as INVALID_SESSION",
            SessionRefreshResult.INVALID_SESSION,
            sessionRefreshResultForMessage("invalid session: this device was signed out from another device"),
        )
    }
}
