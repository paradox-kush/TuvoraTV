package com.nuvio.tv.core.iptv.stalker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * F76 (twin of Mobile's StalkerDeviceIdPolicyTest) — a Stalker playlist can send device_id /
 * device_id2 blank, or leave them out. Automatic must stay byte-for-byte what we sent before:
 * portals pin the first non-empty device id they see to the MAC.
 */
class StalkerDeviceIdPolicyTest {

    private val mac = "00:1A:79:58:B3:A6"
    private val derived = StalkerProtocol.deriveDeviceIdentity(mac)

    private fun params(mode: StalkerDeviceIdMode, sendSignature: Boolean = true, signature: String? = null) =
        StalkerDeviceIdPolicy.profileIdentityParams(derived, mode, sendSignature, signature)

    @Test
    fun `automatic sends the derived identity exactly as before`() {
        assertEquals(
            "automatic",
            listOf("device_id" to derived.deviceId, "device_id2" to derived.deviceId2, "signature" to derived.signature),
            params(StalkerDeviceIdMode.AUTOMATIC),
        )
        assertEquals(
            "signature off still sends both ids",
            listOf("device_id" to derived.deviceId, "device_id2" to derived.deviceId2),
            params(StalkerDeviceIdMode.AUTOMATIC, sendSignature = false),
        )
    }

    @Test
    fun `blank sends both device ids present and empty and blanks the derived signature`() {
        assertEquals("blank", listOf("device_id" to "", "device_id2" to "", "signature" to ""), params(StalkerDeviceIdMode.BLANK))
        assertEquals("typed signature still sent", "SIG", params(StalkerDeviceIdMode.BLANK, signature = " SIG ").toMap()["signature"])
        assertEquals("signature off", listOf("device_id" to "", "device_id2" to ""), params(StalkerDeviceIdMode.BLANK, sendSignature = false))
    }

    @Test
    fun `omit leaves the device ids and the derived signature out`() {
        assertEquals("omit", emptyList<Pair<String, String>>(), params(StalkerDeviceIdMode.OMIT))
        assertEquals("typed signature", listOf("signature" to "SIG"), params(StalkerDeviceIdMode.OMIT, signature = "SIG"))
        assertEquals("typed signature, switch off", emptyList<Pair<String, String>>(),
            params(StalkerDeviceIdMode.OMIT, sendSignature = false, signature = "SIG"))
    }

    @Test
    fun `unknown or missing wire values read as automatic`() {
        assertEquals("null", StalkerDeviceIdMode.AUTOMATIC, StalkerDeviceIdMode.fromWire(null))
        assertEquals("unknown", StalkerDeviceIdMode.AUTOMATIC, StalkerDeviceIdMode.fromWire("something-new"))
        assertEquals("blank", StalkerDeviceIdMode.BLANK, StalkerDeviceIdMode.fromWire(" Blank "))
        assertEquals("omit", StalkerDeviceIdMode.OMIT, StalkerDeviceIdMode.fromWire("omit"))
    }

    @Test
    fun `labels match the phone and fields show only for automatic`() {
        assertEquals("labels", listOf("Automatic", "Send blank", "Don't send"), StalkerDeviceIdPolicy.CHOICES.map { it.second })
        assertTrue("auto", StalkerDeviceIdPolicy.showsDeviceIdFields(StalkerDeviceIdMode.AUTOMATIC))
        assertFalse("blank", StalkerDeviceIdPolicy.showsDeviceIdFields(StalkerDeviceIdMode.BLANK))
    }
}
