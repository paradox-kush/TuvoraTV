package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.AssistantConnectedTelemetry
import com.nuvio.tv.core.assistant.connection.api.ConnectMethod
import com.nuvio.tv.core.telemetry.TelemetrySendPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** `assistant_connected` (12-10), hand-ported from the KMP AssistantConnectedTelemetryTest. */
class AssistantConnectedTelemetryTest {
    @Test
    fun theEventCarriesOnlyThePlatformAndTheMethod() {
        assertEquals(
            "platform and method, nothing else",
            mapOf("platform" to "android_tv", "method" to "tv_pairing"),
            AssistantConnectedTelemetry.props(AssistantConnectedTelemetry.PLATFORM, ConnectMethod.TvPairing),
        )
    }

    @Test
    fun theReporterSendsTheEventAndSwallowsATelemetryFailure() {
        val sent = mutableListOf<Pair<String, Map<String, Any>>>()
        AssistantConnectedTelemetry.reporter("android_tv") { e, p -> sent += e to p }(ConnectMethod.TvPairing)
        assertEquals("one event", listOf("assistant_connected" to mapOf<String, Any>("platform" to "android_tv", "method" to "tv_pairing")), sent)
        AssistantConnectedTelemetry.reporter("android_tv") { _, _ -> error("down") }(ConnectMethod.TvPairing)
    }

    @Test
    fun theSendPolicyAlwaysSendsItWithoutATrail() {
        assertTrue("explicitly listed, so the error-only gate never folds it into a count", AssistantConnectedTelemetry.EVENT in TelemetrySendPolicy.explicitSendEvents)
        val d = TelemetrySendPolicy.decide(AssistantConnectedTelemetry.EVENT, AssistantConnectedTelemetry.props("android_tv", ConnectMethod.TvPairing))
        assertEquals("sent", TelemetrySendPolicy.Action.SEND, d.action)
        assertFalse("no diag trail", d.withTrail)
    }
}
