package com.nuvio.tv.core.iptv.stalker

import com.nuvio.tv.core.telemetry.DiagTrailPolicy
import com.nuvio.tv.core.analytics.PostHogPrivacy
import com.nuvio.tv.playback.core.EngineType
import com.nuvio.tv.playback.core.FailureCode
import com.nuvio.tv.playback.core.FailureDomain
import com.nuvio.tv.playback.core.FailurePhase
import com.nuvio.tv.playback.core.PlaybackDiagnosticCode
import com.nuvio.tv.playback.core.PlaybackDiagnosticEvent
import com.nuvio.tv.playback.core.PlaybackFailure
import com.nuvio.tv.playback.core.Retryability
import com.nuvio.tv.playback.wiring.PlaybackDiagnosticFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StalkerFailureFactsPolicyTest {
    private val p = StalkerFailureFactsPolicy

    @Test
    fun `the portal identity profile reads as mag_fallback and the player profile as neutral`() {
        assertEquals("mag", "mag_fallback", p.identity(StalkerStreamHeaderPolicy.Profile.PORTAL_IDENTITY))
        assertEquals("neutral", "neutral", p.identity(StalkerStreamHeaderPolicy.Profile.NEUTRAL_PLAYER))
        assertEquals("B275: the MAG User-Agent pair on another host", "mag_fallback", p.identity(StalkerStreamHeaderPolicy.Profile.MAG_USER_AGENT))
    }

    @Test
    fun `the link is remint after a failure else static or minted`() {
        assertEquals("remint wins", "remint", p.link(staticUrl = true, remint = true))
        assertEquals("remint", "remint", p.link(staticUrl = false, remint = true))
        assertEquals("static cmd", "static", p.link(staticUrl = true, remint = false))
        assertEquals("first mint", "minted", p.link(staticUrl = false, remint = false))
    }

    @Test
    fun `the stream host is portal for the same host on any port and other for another host`() {
        assertEquals("same host", "portal", p.streamHost("http://portal.example:8080", "http://Portal.Example:80/live/1.ts"))
        assertEquals("cdn", "other", p.streamHost("http://portal.example", "http://cdn.example/live/1.ts"))
    }

    @Test
    fun `the stream host is unknown when either side cannot be parsed`() {
        assertEquals("no portal", "unknown", p.streamHost(null, "http://cdn.example/x.ts"))
        assertEquals("no stream", "unknown", p.streamHost("http://portal.example", null))
        assertEquals("bad stream", "unknown", p.streamHost("http://portal.example", "not a url"))
    }

    @Test
    fun `a failure event carries the categories and the trail keeps them`() {
        val facts = p.facts(
            profile = StalkerStreamHeaderPolicy.Profile.PORTAL_IDENTITY,
            staticUrl = false, remint = true,
            portalBase = "http://secret-portal.example", streamUrl = "http://cdn-secret.example/live/1.ts?token=abc",
        )
        val formatted = PlaybackDiagnosticFormatter.format(failureEvent(), stalker = facts)
        assertEquals("identity", "mag_fallback", formatted.properties["stalker_identity"])
        assertEquals("link", "remint", formatted.properties["stalker_link"])
        assertEquals("host", "other", formatted.properties["stream_host"])
        val sanitized = PostHogPrivacy.sanitize(formatted.properties)
        assertEquals("survives the privacy filter", "other", sanitized["stream_host"])
        val trail = DiagTrailPolicy.sanitize(formatted.properties)
        assertEquals("survives the trail allow-list", facts, trail.filterKeys { it in facts.keys })
        assertTrue("no host or token text", formatted.properties.values.none { "secret" in it.toString() || "abc" in it.toString() })
    }

    @Test
    fun `the channel list's age and last fetch are closed words`() {
        val h = 3_600_000L
        val now = 1_000 * h
        fun age(built: Long?) = StalkerFailureFactsPolicy.lineupFacts(built, now, null).getValue("lineup_age")
        assertEquals("ages", listOf("lt1h", "lt6h", "lt24h", "lt72h", "ge72h"), listOf(now, now - h, now - 23 * h, now - 24 * h, now - 72 * h).map(::age))
        assertEquals("no list, or a clock that moved back", listOf("unknown", "unknown", "unknown"), listOf(null, 0L, now + h).map(::age))
        val fetch = listOf(null, true, false).map { StalkerFailureFactsPolicy.lineupFacts(now, now, it).getValue("lineup_fetch") }
        assertEquals("fetch", listOf("none", "landed", "failed"), fetch)
        assertEquals("the trail keeps both", 2, DiagTrailPolicy.sanitize(StalkerFailureFactsPolicy.lineupFacts(now, now, true)).size)
    }

    @Test
    fun `an event with no failure never carries the categories`() {
        val event = PlaybackDiagnosticEvent(generation = 1, code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED, engine = EngineType.LIBMPV)
        val formatted = PlaybackDiagnosticFormatter.format(event, stalker = mapOf("stalker_link" to "static"))
        assertFalse("not a failure", formatted.properties.containsKey("stalker_link"))
    }

    @Test
    fun `a non-stalker failure adds no stalker fields and the context clears`() {
        StalkerFailureContext.set(mapOf("stalker_identity" to "neutral"))
        StalkerFailureContext.set(emptyMap())
        val formatted = PlaybackDiagnosticFormatter.format(failureEvent(), stalker = StalkerFailureContext.properties())
        assertTrue("none", formatted.properties.keys.none { it.startsWith("stalker_") || it == "stream_host" })
        StalkerFailureContext.resetForTest()
    }

    private fun failureEvent() = PlaybackDiagnosticEvent(
        generation = 1,
        code = PlaybackDiagnosticCode.ENGINE_OPERATION_FAILED,
        engine = EngineType.LIBMPV,
        failure = PlaybackFailure(
            code = FailureCode.VIDEO_DECODER_FAILED,
            domain = FailureDomain.VIDEO_DECODER,
            phase = FailurePhase.ENGINE_START,
            retryability = Retryability.HANDOFF_ELIGIBLE,
            deterministic = true,
        ),
    )
}
