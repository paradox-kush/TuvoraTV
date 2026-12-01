package com.nuvio.tv.core.auth.diagnostics

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** JUnit: `assertEquals(message, expected, actual)`. */
class AuthNetworkErrorFamilyTest {
    /** Stands in for an R8-renamed app class: the old fallback reported its runtime name, lowercased (`h3`). */
    private class h3(message: String) : IllegalStateException(message)

    @Test
    fun `a renamed non-network failure reports a readable family`() {
        assertEquals("never the minified class name", "illegalstateexception", authNetworkErrorFamily(h3("boom")))
    }

    @Test
    fun `network families are unchanged`() {
        assertEquals("dns", "dns", authNetworkErrorFamily(RuntimeException(UnknownHostException("h"))))
        assertEquals("timeout", "timeout", authNetworkErrorFamily(SocketTimeoutException("t")))
        assertNull("no error, no family", authNetworkErrorFamily(null))
    }
}
