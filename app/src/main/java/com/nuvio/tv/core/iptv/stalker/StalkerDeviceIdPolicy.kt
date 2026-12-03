package com.nuvio.tv.core.iptv.stalker

/**
 * F76 — what a Stalker playlist sends as `device_id` / `device_id2` (and the signature derived from
 * them) on get_profile. Pure, so every platform's Stalker client builds the same request.
 *
 *  - [AUTOMATIC] (default, unchanged behaviour): the ids derived from the MAC, or the Device ID /
 *    Device ID 2 the user typed (F46), and the signature when "Send signature" is on.
 *  - [BLANK]: `device_id=` and `device_id2=` go out present but empty — what some STB apps send, and
 *    the only identity some portals accept. The derived signature is blanked too (it would be a hash
 *    over ids the portal never saw); a signature the user typed is still sent verbatim.
 *  - [OMIT]: the two params are left out of the request entirely; the derived signature is left out
 *    as well, a typed signature is still sent.
 *
 * Stock Ministra pins the FIRST non-empty device id it sees to the MAC, so neither non-default mode
 * is ever chosen automatically — switching a working playlist can lock it out.
 */
enum class StalkerDeviceIdMode(val wire: String) {
    AUTOMATIC("auto"),
    BLANK("blank"),
    OMIT("omit");

    companion object {
        /** Unknown / missing / older-build values read as [AUTOMATIC] — today's behaviour. */
        fun fromWire(value: String?): StalkerDeviceIdMode {
            val v = value?.trim()?.lowercase() ?: return AUTOMATIC
            return entries.firstOrNull { it.wire == v } ?: AUTOMATIC
        }
    }
}

object StalkerDeviceIdPolicy {

    /** The form's choices, in order, with the label every platform shows. */
    val CHOICES: List<Pair<StalkerDeviceIdMode, String>> = listOf(
        StalkerDeviceIdMode.AUTOMATIC to "Automatic",
        StalkerDeviceIdMode.BLANK to "Send blank",
        StalkerDeviceIdMode.OMIT to "Don't send",
    )

    const val TITLE = "Device ID"

    /** One plain explanation under the choice, shared by every platform's form. */
    const val HELP =
        "Automatic sends the Device ID made from your MAC, or the ones you type below. Some portals only " +
            "work with a blank Device ID — pick Send blank (or Don't send) only if your provider or another " +
            "app works that way. Changing this on a playlist that already works can lock the MAC out."

    /** The Device ID / Device ID 2 text fields only mean something in [StalkerDeviceIdMode.AUTOMATIC]. */
    fun showsDeviceIdFields(mode: StalkerDeviceIdMode): Boolean = mode == StalkerDeviceIdMode.AUTOMATIC

    /**
     * The identity params get_profile carries, in request order. [identity] is today's derivation
     * ([StalkerProtocol.deriveDeviceIdentity]); [sendSignature] is the playlist's "Send signature"
     * switch; [signatureOverride] is a signature the user typed (F46), if any.
     */
    fun profileIdentityParams(
        identity: StalkerProtocol.DeviceIdentity,
        mode: StalkerDeviceIdMode,
        sendSignature: Boolean,
        signatureOverride: String?,
    ): List<Pair<String, String>> {
        val typedSignature = signatureOverride?.trim()?.takeIf { it.isNotEmpty() }
        return buildList {
            when (mode) {
                StalkerDeviceIdMode.AUTOMATIC -> {
                    add("device_id" to identity.deviceId)
                    add("device_id2" to identity.deviceId2)
                    if (sendSignature) add("signature" to identity.signature)
                }
                StalkerDeviceIdMode.BLANK -> {
                    add("device_id" to "")
                    add("device_id2" to "")
                    if (sendSignature) add("signature" to (typedSignature ?: ""))
                }
                StalkerDeviceIdMode.OMIT -> {
                    if (sendSignature && typedSignature != null) add("signature" to typedSignature)
                }
            }
        }
    }
}
