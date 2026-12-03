package com.nuvio.tv.playback.core

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

// Fork (B316): live HDMI refresh-rate switching obeys the box's own "Match content frame rate" setting
// and the app's own "Live TV: Match frame rate" choice. Pure, so it tests without a display.

/** The app's "Live TV: Match frame rate" choice. [FOLLOW_DEVICE] is the default. */
enum class LiveFrameRateSetting(val wire: String) {
    FOLLOW_DEVICE("follow"),
    OFF("off"),
    ON_START("start"),
    ON_START_STOP("start_stop");

    /** What the frame-rate requirement carries for a live session; the device gate runs at apply time. */
    fun toFrameRatePreference(): FrameRatePreference = when (this) {
        OFF -> FrameRatePreference.OFF
        FOLLOW_DEVICE, ON_START, ON_START_STOP -> FrameRatePreference.ON_START
    }

    companion object {
        val DEFAULT = FOLLOW_DEVICE

        /** Unknown or missing stored text is the default, never an error. */
        fun fromStored(name: String?): LiveFrameRateSetting =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** The box's system "Match content frame rate" choice (DisplayManager, API 31+). */
enum class DeviceMatchPreference(val wire: String) {
    NEVER("never"),
    SEAMLESS_ONLY("seamless_only"),
    ALWAYS("always"),
    UNKNOWN("unknown"),
    PRE_31("pre31");

    companion object {
        /** [value] is DisplayManager.getMatchContentFrameRateUserPreference(); null when it could not be read. */
        fun fromPlatform(sdkInt: Int, value: Int?): DeviceMatchPreference = when {
            sdkInt < 31 -> PRE_31
            value == 0 -> NEVER
            value == 1 -> SEAMLESS_ONLY
            value == 2 -> ALWAYS
            else -> UNKNOWN
        }
    }
}

/**
 * Fork (B316): whether leaving Live TV puts the display back to the mode it had before the first live switch.
 *
 * "Leaving" is the session's terminal [ActiveWorkReleaseReason.STOP] (the live host is released: fullscreen
 * closed and the Live TV screen left, guide preview included). Not a zap (REPLACE_REQUEST) and not a
 * guide/fullscreen change (the guide retains the matched mode); those never reach this policy.
 * Only "On when a channel starts" keeps the switched mode on leaving; every other choice, and anything that is
 * not live (null), restores as before. Other terminal reasons (app backgrounded, failure, completion) restore for
 * every choice: a TV box left on a content rate outside the app is worse than one extra re-sync.
 */
object LiveExitRestorePolicy {
    fun restoreOnRelease(setting: LiveFrameRateSetting?, reason: ActiveWorkReleaseReason): Boolean =
        !(setting == LiveFrameRateSetting.ON_START && reason == ActiveWorkReleaseReason.STOP)
}

object LiveDisplaySwitchPolicy {
    enum class Decision(val wire: String) {
        SWITCH("switched"),
        SKIPPED_DEVICE_NEVER("skipped_device_never"),
        SKIPPED_DEVICE_SEAMLESS_ONLY("skipped_device_seamless_only"),

        /** Android 11 and older on "Follow device": no device setting to follow, and the switch would blank. */
        SKIPPED_PRE31_NOT_SEAMLESS("skipped_pre31_not_seamless"),
        SKIPPED_SETTING_OFF("skipped_setting_off"),
        SKIPPED_ALREADY_MULTIPLE("skipped_already_multiple"),
        SKIPPED_UNSUPPORTED("skipped_unsupported"),

        /** The guide preview keeps whatever mode is set; not reported. */
        GUIDE_NEVER_SWITCHES("guide");

        val switches: Boolean get() = this == SWITCH
    }

    data class Input(
        val appSetting: LiveFrameRateSetting,
        val devicePref: DeviceMatchPreference,
        /** The output's current refresh rate; null when the display cannot say. */
        val currentHz: Float?,
        val contentFps: Float?,
        val guide: Boolean,
        /** Whether the mode the selector picked is reachable without a re-sync; null = cannot tell. */
        val seamlessAvailable: Boolean?,
    )

    fun decide(input: Input): Decision {
        if (input.guide) return Decision.GUIDE_NEVER_SWITCHES
        if (input.appSetting == LiveFrameRateSetting.OFF) return Decision.SKIPPED_SETTING_OFF
        when (input.devicePref) {
            DeviceMatchPreference.NEVER -> return Decision.SKIPPED_DEVICE_NEVER
            DeviceMatchPreference.SEAMLESS_ONLY ->
                if (input.seamlessAvailable != true) return Decision.SKIPPED_DEVICE_SEAMLESS_ONLY
            // Android 11 and older offer no setting to follow, so "Follow device" reads as seamless-only:
            // a switch that blanks the screen needs the user to pick On in Tuvora (B316, Shield on Android 11).
            DeviceMatchPreference.PRE_31 ->
                if (input.appSetting == LiveFrameRateSetting.FOLLOW_DEVICE && input.seamlessAvailable != true) {
                    return Decision.SKIPPED_PRE31_NOT_SEAMLESS
                }
            // ALWAYS / UNKNOWN: the app setting decides (all three app choices switch).
            DeviceMatchPreference.ALWAYS, DeviceMatchPreference.UNKNOWN -> Unit
        }
        val hz = input.currentHz
        val fps = input.contentFps
        if (hz == null || fps == null || !hz.isFinite() || !fps.isFinite() || hz <= 0f || fps <= 0f) {
            return Decision.SKIPPED_UNSUPPORTED
        }
        if (isIntegerMultiple(hz, fps)) return Decision.SKIPPED_ALREADY_MULTIPLE
        return Decision.SWITCH
    }

    /** 25 fps on 50 Hz, 30 on 60, 23.976 on 47.952: every frame lasts a whole number of refreshes. */
    fun isIntegerMultiple(currentHz: Float, contentFps: Float): Boolean {
        if (contentFps <= 0f || currentHz < contentFps - TOLERANCE_HZ) return false
        val n = (currentHz / contentFps).roundToInt()
        if (n < 1) return false
        return abs(currentHz - n * contentFps) <= max(TOLERANCE_HZ, currentHz * 0.002f)
    }

    /** A selected mode is a seamless switch when the current mode lists its refresh rate as an alternative. */
    fun isSeamless(targetHz: Float, currentAlternativeRates: List<Float>): Boolean =
        currentAlternativeRates.any { abs(it - targetHz) <= 0.01f }

    private const val TOLERANCE_HZ = 0.1f
}
