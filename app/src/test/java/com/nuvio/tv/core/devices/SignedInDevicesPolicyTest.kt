package com.nuvio.tv.core.devices

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import kotlinx.serialization.json.Json

class SignedInDevicesPolicyTest {
    private val now = SignedInDevicesPolicy.parseEpochMs("2026-12-10T12:00:00Z")!!

    private fun row(
        id: String,
        platform: String = "unknown",
        name: String? = null,
        label: String? = null,
        active: String? = null,
        current: Boolean = false,
        ua: String? = null,
    ) = SignedInSessionRow(
        sessionId = id, platform = platform, deviceName = name, label = label,
        lastActiveAt = active, isCurrent = current, userAgent = ua,
    )

    @Test
    fun `the list_my_sessions row decodes with the backend's exact keys`() {
        // One row exactly as PostgREST serialises list_my_sessions (signed_in_devices_smoke.sql pins the keys).
        val json = """[{"session_id":"5e55a000-0000-4000-8000-0000000000a1","client_id":"nuvio-tv-0123456789abcdef",
            "platform":"tv","device_name":"Living room","label":null,"app_version":"1.30.0",
            "signed_in_at":"2026-12-07T12:00:00.123456+00:00","last_active_at":"2026-12-10T11:00:00+00:00",
            "user_agent":"Ktor client","is_current":true}]"""
        val rows = Json { ignoreUnknownKeys = true }.decodeFromString<List<SignedInSessionRow>>(json)
        assertEquals("Living room", rows.single().deviceName)
        assertEquals(true, rows.single().isCurrent)
        assertEquals(now - 3_600_000L, SignedInDevicesPolicy.parseEpochMs(rows.single().lastActiveAt))
    }

    @Test
    fun `a name always renders - label then reported name then platform then browser`() {
        assertEquals("Bedroom", SignedInDevicesPolicy.displayName(row("a", "tv", name = "Onn 4K", label = "Bedroom")))
        assertEquals("Onn 4K", SignedInDevicesPolicy.displayName(row("a", "tv", name = "Onn 4K", label = "  ")))
        assertEquals("Apple TV", SignedInDevicesPolicy.displayName(row("a", "tvos")))
        assertEquals("Firefox browser", SignedInDevicesPolicy.displayName(row("a", ua = "Mozilla/5.0 (Macintosh) Firefox/133.0")))
        assertEquals("Unknown device", SignedInDevicesPolicy.displayName(row("a", ua = "Ktor client")))
    }

    @Test
    fun `this device comes first and says so`() {
        val devices = SignedInDevicesPolicy.toDevices(
            listOf(
                row("tv", "tv", name = "Living room", active = "2026-12-10T11:58:30Z"),
                row("me", "mobile", name = "Pixel 9", active = "2026-12-01T00:00:00Z", current = true),
                row("old", "desktop", active = "2026-12-08T12:00:00Z"),
            ),
            now,
        )
        assertEquals(listOf("me", "tv", "old"), devices.map { it.sessionId })
        assertEquals("This device", devices[0].detail)
        assertEquals("Android TV · Active now", devices[1].detail)
        // The platform is not repeated when it already is the name.
        assertEquals("Desktop", devices[2].name)
        assertEquals("Active 2 days ago", devices[2].detail)
    }

    @Test
    fun `active labels are plain words`() {
        assertEquals("Active 5 minutes ago", SignedInDevicesPolicy.activeLabel(now - 5 * 60_000L, now))
        assertEquals("Active 1 hour ago", SignedInDevicesPolicy.activeLabel(now - 61 * 60_000L, now))
        assertEquals("Active 1 day ago", SignedInDevicesPolicy.activeLabel(now - 25 * 3_600_000L, now))
        assertEquals("Active now", SignedInDevicesPolicy.activeLabel(now + 60_000L, now))
        assertNull(SignedInDevicesPolicy.activeLabel(null, now))
        assertNull(SignedInDevicesPolicy.parseEpochMs("not a date"))
    }

    @Test
    fun `revoke answers map to what the screen does`() {
        assertEquals(RevokeOutcome.SIGNED_OUT, SignedInDevicesPolicy.revokeOutcome(true, null))
        assertEquals(RevokeOutcome.ALREADY_GONE, SignedInDevicesPolicy.revokeOutcome(false, null))
        assertEquals(RevokeOutcome.IS_THIS_DEVICE, SignedInDevicesPolicy.revokeOutcome(null, "use_sign_out"))
        assertNull(SignedInDevicesPolicy.revokeOutcome(null, "HTTP 500"))
    }
}
