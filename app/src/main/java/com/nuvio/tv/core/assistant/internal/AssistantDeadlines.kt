package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.iptv.LoadSurface

/**
 * The assistant's deadlines (DR-53): the assistant rows of style guide 12.6, in one place so every platform uses the
 * same numbers. Each wait ends: the screen stops waiting and offers Retry (DR-46). The turn's stall runs through
 * BoundedLoad ([LoadSurface.ASSISTANT_TURN]); [AssistantTurnBudget] holds the turn's cap.
 */
object AssistantDeadlines {
    /** No streamed token or tool step for this long ends the reply (a stall, restarted by progress). */
    val REPLY_STALL_MS: Long = LoadSurface.ASSISTANT_TURN.stallMs

    /** The whole turn, tool calls included. */
    const val WHOLE_TURN_MS: Long = AssistantTurnBudget.WHOLE_TURN_CAP_MS

    /** Apply or Undo, the whole call. On timeout the card says the change was not saved, with Retry. */
    const val APPLY_CALL_MS: Long = 20_000L

    /** Any other tool call: the house whole-call limit for text requests. */
    const val READ_CALL_MS: Long = 60_000L

    /** A call that carries a confirm token is a write (Apply or Undo); everything else reads. */
    fun toolCallMs(confirm: String?): Long = if (confirm != null) APPLY_CALL_MS else READ_CALL_MS

    enum class ConnectSurface { PHONE, DESKTOP, TV_PAIRING }

    /**
     * Connecting to ChatGPT, the whole sign-in. Phone: 3 minutes, Android's `shortService` cap, the same on iPhone.
     * Desktop: 5 minutes. TV pairing: 5 minutes with a visible countdown.
     */
    fun connectWaitMs(surface: ConnectSurface): Long = when (surface) {
        ConnectSurface.PHONE -> 3 * 60_000L
        ConnectSurface.DESKTOP, ConnectSurface.TV_PAIRING -> 5 * 60_000L
    }
}
