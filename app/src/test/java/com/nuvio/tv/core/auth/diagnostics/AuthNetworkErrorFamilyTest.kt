package com.nuvio.tv.core.auth.diagnostics

import com.nuvio.tv.ui.screens.account.restException
import io.github.jan.supabase.exceptions.RestException
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.mockk.every
import io.mockk.mockk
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

    /** Stands in for an R8-renamed supabase-kt RestException subclass (e.g. UnauthorizedRestException). */
    private class q(response: HttpResponse) : RestException("e", "d", response)

    /**
     * Regression: the "server answered" check compared the class NAME against
     * `com.nuvio.tv.core.auth.AuthHttpException`, which does not exist in TV, so an HTTP answer was given a
     * family ("exception"-like) instead of none.
     */
    @Test
    fun `an http answer from the auth backend has no network family`() {
        assertNull("rest 401", authNetworkErrorFamily(restException(401)))
        assertNull("wrapped rest 503", authNetworkErrorFamily(RuntimeException("x", restException(503))))
        val response = mockk<HttpResponse>(relaxed = true)
        every { response.status } returns HttpStatusCode.Unauthorized
        assertNull("renamed subclass", authNetworkErrorFamily(q(response)))
    }

    @Test
    fun `network families are unchanged`() {
        assertEquals("dns", "dns", authNetworkErrorFamily(RuntimeException(UnknownHostException("h"))))
        assertEquals("timeout", "timeout", authNetworkErrorFamily(SocketTimeoutException("t")))
        assertNull("no error, no family", authNetworkErrorFamily(null))
    }
}
