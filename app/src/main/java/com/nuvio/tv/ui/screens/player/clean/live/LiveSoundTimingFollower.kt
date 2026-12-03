package com.nuvio.tv.ui.screens.player.clean.live

import com.nuvio.tv.core.sound.DebugAudioTiming
import com.nuvio.tv.core.sound.LiveSoundRecord
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import com.nuvio.tv.core.sound.LiveSoundTimingPort
import com.nuvio.tv.core.sound.LiveSoundTimingSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the UI sees of the channel on screen's sound timing. */
internal data class LiveSoundTimingState(
    val channelId: String? = null,
    /** The record of [channelId] has loaded; nothing is offered before. */
    val loaded: Boolean = false,
    val record: LiveSoundRecord = LiveSoundRecord(),
    /** The channel reports a repaired audio clock (prototype: the debug fake is set). */
    val repaired: Boolean = false,
    /** A change was made whose debounce has not fired yet. */
    val pending: Boolean = false,
    /** The value changed at least once since the panel opened. */
    val changedThisOpen: Boolean = false,
    /** This channel's notice already showed in this app session. */
    val noticeShownThisSession: Boolean = false,
) {
    val delayMs: Int get() = record.delayMs
}

/** What the screens call; null where the feature is not offered (previews, tests). */
internal class LiveSoundTimingActions(
    val onOpenPanel: () -> Unit,
    val onStep: (deltaMs: Int) -> Unit,
    val onReset: () -> Unit,
    val onClosePanel: (done: Boolean) -> Unit,
    val onNoticeShown: (LiveSoundTimingPolicy.NoticeKind) -> Unit,
    val onNoticeDismissed: (LiveSoundTimingPolicy.NoticeKind) -> Unit,
)

/**
 * B268 prototype: the sound timing follows the channel on screen, as [LivePictureFollower] does for the
 * picture. A channel opens with its own record; a press changes the shown value at once and tells the
 * pipeline [LiveSoundTimingPolicy.DEBOUNCE_MS] after the LAST press (a hold of six seconds reaches it once);
 * the value is saved for the channel it was made for, also if the viewer left before the debounce fired.
 *
 * [applyOffset] is the host command (engine delay for the running session = fake + channel delay; the session
 * adds the device-wide setting). It is NOT called on [follow]: the host already starts every tune with the
 * saved value.
 */
internal class LiveSoundTimingFollower(
    private val port: LiveSoundTimingPort,
    private val scope: CoroutineScope,
    private val applyOffset: suspend (offsetMs: Int) -> Unit,
    private val fakeMs: suspend () -> Int = { DebugAudioTiming.fakeMs() },
    private val shownThisSession: MutableSet<String> = LiveSoundTimingSession.shown,
    private val debounceMs: Long = LiveSoundTimingPolicy.DEBOUNCE_MS,
) {
    private val mutableState = MutableStateFlow(LiveSoundTimingState())
    val state: StateFlow<LiveSoundTimingState> = mutableState.asStateFlow()

    private var channelId: String? = null
    private var fake: Int = 0
    private var loadJob: Job? = null
    private var commitJob: Job? = null

    val actions = LiveSoundTimingActions(
        onOpenPanel = ::openPanel,
        onStep = ::step,
        onReset = ::reset,
        onClosePanel = ::closePanel,
        onNoticeShown = ::noticeShown,
        onNoticeDismissed = ::noticeDismissed,
    )

    fun follow(channelId: String) {
        if (channelId == this.channelId) return
        // 4.1: a value made for the channel being left is saved for THAT channel, never carried over.
        savePendingForLeaving()
        this.channelId = channelId
        loadJob?.cancel()
        mutableState.value = LiveSoundTimingState(channelId = channelId)
        loadJob = scope.launch {
            val loadedFake = try {
                fakeMs()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                0
            }
            val record = try {
                port.load(channelId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                LiveSoundRecord()
            }
            if (this@LiveSoundTimingFollower.channelId != channelId) return@launch
            fake = loadedFake
            val repaired = loadedFake != 0
            // The repair triggers again: the one-time "looks fixed" notice may show again later.
            val effective = if (repaired) LiveSoundTimingPolicy.afterRepairReturned(record) else record
            if (effective != record) save(channelId, effective)
            mutableState.value = LiveSoundTimingState(
                channelId = channelId,
                loaded = true,
                record = effective,
                repaired = repaired,
                noticeShownThisSession = channelId in shownThisSession,
            )
        }
    }

    fun openPanel() {
        mutableState.value = mutableState.value.copy(changedThisOpen = false)
    }

    fun step(deltaMs: Int) {
        val s = mutableState.value
        if (!s.loaded || s.channelId == null) return
        val next = LiveSoundTimingPolicy.step(s.delayMs, deltaMs)
        if (next == s.delayMs) return
        change(s, next, debounce = debounceMs)
    }

    fun reset() {
        val s = mutableState.value
        if (!s.loaded || s.channelId == null || s.delayMs == 0) return
        // Reset is one deliberate press, not a stream of them: no debounce.
        change(s, 0, debounce = 0L)
    }

    private fun change(s: LiveSoundTimingState, next: Int, debounce: Long) {
        val id = s.channelId ?: return
        mutableState.value = s.copy(
            record = LiveSoundTimingPolicy.afterChange(s.record, next, s.repaired),
            pending = true,
            changedThisOpen = true,
        )
        commitJob?.cancel()
        commitJob = scope.launch {
            if (debounce > 0L) delay(debounce)
            commit(id)
        }
    }

    private suspend fun commit(id: String) {
        val s = mutableState.value
        if (s.channelId != id) return
        save(id, s.record)
        // Cleared before the call: a press during the apply starts the next debounce.
        mutableState.value = mutableState.value.let { if (it.channelId == id) it.copy(pending = false) else it }
        try {
            applyOffset(LiveSoundTimingPolicy.engineOffsetMs(fake, s.delayMs))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The value is saved; the next tune carries it even if this live apply was refused.
        }
    }

    /** Back / Done: flush any pending change, then mark the channel decided as [LiveSoundTimingPolicy.afterClose] says. */
    fun closePanel(done: Boolean) {
        val s = mutableState.value
        val id = s.channelId ?: return
        if (!s.loaded) return
        commitJob?.cancel()
        val wasPending = s.pending
        val record = LiveSoundTimingPolicy.afterClose(s.record, s.changedThisOpen, done)
        mutableState.value = s.copy(record = record, pending = false, changedThisOpen = false)
        val offset = LiveSoundTimingPolicy.engineOffsetMs(fake, record.delayMs)
        scope.launch {
            save(id, record)
            if (wasPending) {
                try {
                    applyOffset(offset)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
    }

    fun noticeShown(kind: LiveSoundTimingPolicy.NoticeKind) {
        val s = mutableState.value
        val id = s.channelId ?: return
        shownThisSession += id
        var record = s.record
        if (kind == LiveSoundTimingPolicy.NoticeKind.FIXED) {
            record = record.copy(fixedNoticeShown = true)
            scope.launch { save(id, record) }
        }
        mutableState.value = s.copy(record = record, noticeShownThisSession = true)
    }

    /** "Not now": counts toward the two-times limit (only the "broken" notice has one). */
    fun noticeDismissed(kind: LiveSoundTimingPolicy.NoticeKind) {
        if (kind != LiveSoundTimingPolicy.NoticeKind.BROKEN) return
        val s = mutableState.value
        val id = s.channelId ?: return
        val record = LiveSoundTimingPolicy.afterNoticeDismissed(s.record)
        mutableState.value = s.copy(record = record)
        scope.launch { save(id, record) }
    }

    private fun savePendingForLeaving() {
        val s = mutableState.value
        val id = s.channelId ?: return
        if (!s.loaded) return
        commitJob?.cancel()
        if (s.pending) {
            val record = LiveSoundTimingPolicy.afterClose(s.record, s.changedThisOpen, done = false)
            scope.launch { save(id, record) }
        }
    }

    private suspend fun save(id: String, record: LiveSoundRecord) {
        try {
            port.save(id, record)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Best effort: the sound on screen already changed.
        }
    }
}
