package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.telemetry.DiagArea
import com.nuvio.tv.core.telemetry.DiagEntry
import com.nuvio.tv.core.telemetry.DiagTrailPolicy
import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys
import com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryPrivacy
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Owner report 12-13 (phone, ZCW9BCYB; TV has the same blind spot): an Xtream movie failed as "unsupported" and the
 * report could not say whether the provider sent a video at all. The Media3 stack now classes its own answer (never
 * keeps it) and the VOD report line carries the classes. Twin of NuvioMobile's PlaybackResponseLedgerTest.
 */
class PlaybackResponseLedgerTest {
    private val server = MockWebServer()
    private fun bytes(text: String) = text.toByteArray()

    @Before
    fun setUp() = PlaybackResponseLedger.shared.begin()

    @After
    fun tearDown() {
        server.shutdown()
        PlaybackResponseLedger.shared.begin()
    }

    @Test
    fun `body classes name containers by magic bytes and text by its shape`() {
        assertEquals("html page", "html", PlaybackTelemetryKeys.bodyClass(bytes("<html><head><title>Error</title>")))
        assertEquals("BOM and whitespace before html", "html", PlaybackTelemetryKeys.bodyClass(bytes("﻿  \n<!DOCTYPE html>")))
        assertEquals("mp4", "mp4", PlaybackTelemetryKeys.bodyClass(byteArrayOf(0, 0, 0, 0x20) + bytes("ftypisom")))
        assertEquals("mkv", "mkv", PlaybackTelemetryKeys.bodyClass(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 1)))
        assertEquals("ts", "ts", PlaybackTelemetryKeys.bodyClass(byteArrayOf(0x47, 0x40, 0x00, 0x10)))
        assertEquals("hls", "hls", PlaybackTelemetryKeys.bodyClass(bytes("#EXTM3U\n")))
        assertEquals("json", "json", PlaybackTelemetryKeys.bodyClass(bytes("{\"user_info\":{}}")))
        assertEquals("xml", "xml", PlaybackTelemetryKeys.bodyClass(bytes("<?xml version=\"1.0\"?>")))
        assertEquals("text", "text", PlaybackTelemetryKeys.bodyClass(bytes("Access denied")))
        assertEquals("empty", "empty", PlaybackTelemetryKeys.bodyClass(ByteArray(0)))
        assertEquals("binary", "binary", PlaybackTelemetryKeys.bodyClass(byteArrayOf(0x00, 0x01, 0xFF.toByte(), 0x7F)))
    }

    @Test
    fun `every body class passes the privacy validator`() {
        PlaybackTelemetryKeys.BODY_CLASS.forEach {
            assertTrue(it, PlaybackTelemetryPrivacy.violations(mapOf("body_class" to it)).isEmpty())
        }
    }

    @Test
    fun `the ledger gives the last answer only while fresh and forgets it on a new stream`() {
        val ledger = PlaybackResponseLedger()
        ledger.note(nowMs = 1_000L, contentType = "text/html; charset=utf-8", head = bytes("<html>"))
        assertEquals("fresh", mapOf("content_type_class" to "html", "body_class" to "html"), ledger.factsAt(2_000L))
        assertEquals("stale", emptyMap<String, String>(), ledger.factsAt(1_000L + PlaybackResponseLedger.FRESH_MS + 1))
        ledger.begin()
        assertEquals("new stream", emptyMap<String, String>(), ledger.factsAt(1_500L))
    }

    @Test
    fun `the VOD report line carries what came back and the trail keeps it`() {
        val fields = VodReportTrailPolicy.fields(
            engine = "media3", phase = "error", loadingElapsedMs = null,
            failureCode = "ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED", httpStatus = null, container = "mp4",
            response = mapOf("content_type_class" to "html", "body_class" to "html"),
        )
        val kept = DiagTrailPolicy.sanitize(fields)
        assertEquals("body class", "html", kept["body_class"])
        assertEquals("content type class", "html", kept["content_type_class"])
        DiagEntry(1L, DiagArea.PLAYBACK, VodReportTrailPolicy.CODE, kept) // builds
    }

    @Test
    fun `the sniffer notes an html page without an extra request or taking bytes from the player`() {
        val page = "<html><body>Stream not available</body></html>"
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody(page))
        server.start()
        val client = OkHttpClient.Builder().addInterceptor(PlaybackResponseSniffer).build()

        val body = client.newCall(Request.Builder().url(server.url("/movie/u/p/1.mp4")).build()).execute().use { it.body.string() }

        assertEquals("the player still reads every byte", page, body)
        assertEquals("no extra request", 1, server.requestCount)
        assertEquals(
            "noted",
            mapOf("content_type_class" to "html", "body_class" to "html"),
            PlaybackResponseLedger.shared.factsAt(System.currentTimeMillis()),
        )
    }
}
