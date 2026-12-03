package com.nuvio.tv.ui.screens.player.clean.live

import com.nuvio.tv.core.contracts.LivePauseView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * F58: the live speed follows the time-shift view ([LiveSpeedPolicy]). Shared by the guide's playback
 * owner and the clean live player. [apply] sends the host command; it is called only when the speed the
 * engine should run at changes, so a view tick (every position update) sends nothing.
 */
internal class LiveSpeedFollower(private val apply: (Float) -> Unit) {
    // Picks come from Main, view ticks from the time-shift controller and new sessions from its engine lane.
    private val requested = MutableStateFlow(LiveSpeedPolicy.NORMAL)
    val speed: StateFlow<Float> = requested.asStateFlow()
    private var view = LivePauseView.OFF
    private var applied = LiveSpeedPolicy.NORMAL

    /** The viewer picked [rate] in the speed picker. */
    @Synchronized
    fun request(rate: Float) {
        requested.value = rate
        reconcile()
    }

    /** The time-shift view changed (a position tick, Go live, a zap, a failure). */
    @Synchronized
    fun onView(next: LivePauseView) {
        view = next
        reconcile()
    }

    /** A new engine session (a zap or a retune) starts at 1x whatever was applied before. */
    @Synchronized
    fun onSessionStarted() {
        applied = LiveSpeedPolicy.NORMAL
        reconcile()
    }

    @Synchronized
    private fun reconcile() {
        val target = LiveSpeedPolicy.effectiveSpeed(requested.value, view)
        if (target != requested.value) requested.value = target
        if (target == applied) return
        applied = target
        apply(target)
    }
}
