package com.nuvio.tv.core.telemetry

import java.net.SocketTimeoutException
import java.net.UnknownHostException
import org.junit.Assert.assertEquals
import org.junit.Test

class ErrorClassPolicyTest {
    // Stands in for an R8-renamed class: the runtime name is meaningless ("u7"), the JDK parent is not.
    private class u7(m: String) : java.io.IOException(m)

    @Test fun `jdk exception keeps its own name`() {
        assertEquals("UnknownHostException", ErrorClassPolicy.of(UnknownHostException("host.example")))
        assertEquals("SocketTimeoutException", ErrorClassPolicy.of(SocketTimeoutException("t")))
    }

    @Test fun `renamed class reports its nearest readable ancestor, not the minified name`() {
        assertEquals("IOException", ErrorClassPolicy.of(u7("secret")))
    }

    // Stand-ins for bundled-library classes R8 renamed inside their surviving package: the old policy trusted
    // any `kotlin.`/`kotlinx.`/`okhttp3.`/moshi/retrofit2 class and reported its own (shortened) name.
    @Test fun `a renamed bundled-library class never leaks its minified name`() {
        assertEquals("IOException", ErrorClassPolicy.of(okhttp3.y3("reset")))
        assertEquals("IllegalStateException", ErrorClassPolicy.of(kotlinx.coroutines.u7("x")))
    }

    @Test fun `known library types keep a fixed readable name`() {
        assertEquals(
            "SerializationException",
            ErrorClassPolicy.of(kotlinx.serialization.SerializationException("bad json")),
        )
    }

    @Test fun `never contains message text`() {
        val out = ErrorClassPolicy.of(IllegalStateException("user:pass@host"))
        assertEquals("IllegalStateException", out)
    }
}
