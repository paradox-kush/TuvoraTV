package com.nuvio.tv.core.telemetry

/**
 * QA lab switch (owner decision 2026-12-01): an install the QA lab drives sends NO telemetry at all — no analytics, no
 * error or crash reports, no recommendation usage events. Nothing is tagged; nothing leaves the device.
 *
 * The lab runs `adb shell setprop debug.tuvora.qa_lab 1` after the emulator boots and before the app's first launch;
 * `Application.onCreate` reads it before the analytics SDK is set up, so not even the first event goes out. A system
 * property, not a marker file in the app's external dir: the lab's `pm clear` before each flow wipes that dir, while
 * `debug.*` properties are settable by the adb shell user on user builds and readable by every app. Twin of NuvioMobile's
 * `TelemetryLabGate` (Desktop and Apple read `TUVORA_QA_LAB=1` from the environment instead).
 *
 * [isLab] and [effectiveConsent] are the pure decisions; [active] is the process-wide answer, set once at start.
 */
object TelemetryLabGate {
    const val ANDROID_PROPERTY = "debug.tuvora.qa_lab"

    /** One logcat line (tag `TuvoraQa`) so the lab can assert the switch took. */
    const val QA_LAB_LINE = """{"ev":"qa_lab","telemetry":"off"}"""

    /** Only a literal `1` (surrounding blanks ignored) turns the lab mode on; anything else, or no value, is a user. */
    fun isLab(flagValue: String?): Boolean = flagValue?.trim() == "1"

    /** The reports switch as telemetry must obey it: the user's choice, and always off under the lab. */
    fun effectiveConsent(userConsent: Boolean, lab: Boolean): Boolean = userConsent && !lab

    @Volatile
    var active: Boolean = false
        private set

    /** Reads the property once and records the answer. Call first thing in `Application.onCreate`. */
    fun initFromSystem(): Boolean {
        active = isLab(readProperty())
        return active
    }

    internal fun setActiveForTest(value: Boolean) { active = value }

    /** Reflection on the framework's SystemProperties, else `getprop` (same reader as the QA mirror). Null when unreadable. */
    private fun readProperty(): String? = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java, String::class.java)
            .invoke(null, ANDROID_PROPERTY, "") as? String
    }.getOrNull() ?: runCatching {
        val process = ProcessBuilder("getprop", ANDROID_PROPERTY).redirectErrorStream(true).start()
        process.inputStream.bufferedReader().use { it.readText() }.trim()
    }.getOrNull()
}
