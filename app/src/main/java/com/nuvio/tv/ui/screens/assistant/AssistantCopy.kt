package com.nuvio.tv.ui.screens.assistant

import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.internal.chat.ConnectFailure
import com.nuvio.tv.core.assistant.internal.device.ProgressAnswer
import com.nuvio.tv.core.assistant.internal.pairing.CreateFailure

/**
 * The words of PATTERN §4.1, §4.3, §4.5, §5 and §6 on Android TV. Hand-ported from NuvioDesktop
 * `features/assistant/internal/ui/AssistantCopy.kt`; "this computer" became "this TV", the browser sign-in lines
 * became the pairing lines of the `proto/assistant-tv` prototype.
 *
 * Rules (checked by `AssistantCopyRulesTest`): on screen it is "Ask" (DR-51), "Assistant" only in settings; a failure
 * offers "Retry", never "Try again" (DR-46); errors carry no jokes (DR-49). English only for now: the assistant is
 * held for release and the strings move to resources with the copy review, as on Desktop.
 */
internal object AssistantCopy {
    const val PANEL_TITLE = "Ask"

    /** Screen-reader label for a pick in an answer: selecting it opens the title. */
    fun openTitle(name: String) = if (name.isBlank()) "Open title" else "Open $name"
    const val ENTRY_LABEL = "Ask"
    const val HEADER_PLAN = "Using ChatGPT plan"
    const val LIMIT_LINE = "Limit reached"
    const val COMPOSER_PLACEHOLDER = "Ask Tuvora…"
    const val MORE = "More"
    const val NEW_CHAT = "New chat"
    const val RECENT_CHATS = "Recent chats"
    const val SETTINGS = "Assistant settings"
    const val MANAGE_USAGE = "Manage usage"
    const val SEND = "Send"
    const val STOP = "Stop"
    const val MIC = "Speak your request"
    /** Style guide 14.1 rule 5: no on-screen Back button on TV; a screen's way out is Close, as in the kit (K3). */
    const val CLOSE = "Close"

    // The line under the composer names the focused control: icons alone do not say what they do (§4.3).
    const val CAPTION_MIC = "Press OK and say it. Nothing is sent until you press Send."
    const val CAPTION_STOP = "Stop. Nothing will be changed."
    const val CAPTION_FIELD = "Press OK to type it with the keyboard."
    const val CAPTION_SEND = "Send it. Changes still wait for Apply."
    const val CAPTION_MORE = "New chat, recent chats, settings"

    // First run, connect failures, plan notice (§4.1, §4.5)
    const val NEEDS_ACCOUNT_TITLE = "Ask needs a Tuvora account"
    const val NEEDS_ACCOUNT_BODY =
        "Ask works on what's saved to your Tuvora account: your collections, Home rows and playlists. This TV isn't signed in to one."
    const val NEEDS_ACCOUNT_NOTE = "Your chats stay on this TV."
    const val SIGN_IN_TUVORA = "Sign in to Tuvora"
    const val NOT_NOW = "Not now"
    const val CONNECT_PANEL_TITLE = "Ask about anything you watch"
    const val CONNECT_PANEL_BODY =
        "Tell Tuvora what you want — a collection, a tidier Home, a Live TV clean-up — and it sets it up. You check every change before it's saved."
    val CONNECT_POINTS = listOf(
        "Runs on your own ChatGPT plan. Tuvora doesn't charge for it.",
        "Needs a paid ChatGPT plan (Plus or Pro).",
        "Your request and the lists it reads go to OpenAI. Your ChatGPT sign-in stays on this TV.",
    )
    const val CONNECT = "Connect ChatGPT"
    const val RETRY = "Retry"
    const val PLAN_NOTICE_TITLE = "You're using your ChatGPT plan"
    const val PLAN_NOTICE_BODY =
        "Requests from Tuvora count toward your ChatGPT plan's usage, the same as ChatGPT itself. You can check it any time under Manage usage."
    const val GOT_IT = "Got it"

    /** The data-use notice (§4.6): stated once at connect; connecting is the consent. */
    const val DATA_NOTICE =
        "To answer, Ask uses the current profile's watch history, progress and collections. Only what a question " +
            "needs is sent to ChatGPT, on your plan. You can turn this off any time in Assistant settings."
    const val DATA_NOTICE_BANNER_TITLE = "Ask now uses what you watch"
    const val SETTINGS_WATCH_TITLE = "Use this profile's watch history"
    const val SETTINGS_WATCH_BODY =
        "Lets Ask use the current profile's watch history and progress to pick and answer. Off: it never reads them."
    const val SIGNED_IN_AS = "Signed in as"
    const val DISCONNECT = "Disconnect ChatGPT"
    const val EXPIRED_TITLE = "ChatGPT signed you out"
    const val EXPIRED_BODY =
        "The connection on this TV expired or was removed in ChatGPT. Reconnect and you can carry on; your chats are still here."

    fun connectFailure(reason: ConnectFailure): Pair<String, String> = when (reason) {
        ConnectFailure.CANCELLED -> "Connecting stopped" to "You left the connect screen. Nothing was connected."
        ConnectFailure.TIMED_OUT -> "That code ran out" to "We stopped waiting after 5 minutes. Nothing was connected."
        ConnectFailure.NOT_ELIGIBLE -> failureTitle(FailureCopy.E1_NOT_ELIGIBLE) to failureBody(FailureCopy.E1_NOT_ELIGIBLE, null)
        ConnectFailure.NO_SECURE_STORAGE ->
            "Couldn't store the sign-in safely" to "This TV's secure storage didn't let us keep it, and we never keep it in plain text. Nothing was connected."
        // The TV never opens a browser or a local port; these two cannot happen here but keep a plain line.
        ConnectFailure.PORT_IN_USE, ConnectFailure.BROWSER_UNAVAILABLE, ConnectFailure.FAILED ->
            "Couldn't connect ChatGPT" to "The sign-in didn't finish on our side. Nothing was connected."
    }

    // Connect your ChatGPT plan, full screen (§4.5)
    const val CONNECT_TITLE = "Connect your ChatGPT plan"
    const val CONNECT_STEP_1 = "Open the camera on a phone that has Tuvora."
    const val CONNECT_STEP_2 = "Scan this code and tap **Continue with ChatGPT**."
    const val CONNECT_STEP_3 = "Come back here. This TV connects by itself."
    const val CONNECT_COMPUTER = "Use Tuvora on a computer instead"
    const val CONNECT_NO_DEVICE = "I don't have Tuvora on a phone or computer"
    fun connectOnComputer(code: String) = "On your computer: Tuvora › Settings › Assistant › Connect a TV, then enter $code"
    fun code(code: String) = "Code: $code"
    fun goodFor(countdown: String) = "Good for $countdown"
    const val NEW_CODE = "New code"
    const val MAKING_CODE = "Making a code…"
    const val CONNECTING = "Connecting…"
    const val CONNECTING_BODY = "Checking the sign-in with ChatGPT. This takes a few seconds."
    const val CODE_EXPIRED = "That code ran out. Nothing was connected."
    const val LOST_TOUCH = "Lost touch with Tuvora's server. Nothing was connected yet; Retry keeps the same code while it lasts."
    const val REFUSED = "What arrived couldn't be used, so nothing was connected. Make a new code and scan it again."
    fun createFailed(reason: CreateFailure): String = when (reason) {
        CreateFailure.TOO_MANY -> "This account has too many codes open. Wait a few minutes, then press Retry."
        CreateFailure.NOT_SIGNED_IN -> "This TV isn't signed in to a Tuvora account. Sign in to Tuvora first, then open Ask again."
        CreateFailure.FAILED -> "Couldn't get a code from Tuvora's server. Nothing was connected."
    }
    const val DEAD_END_TITLE = "This needs a phone or computer"
    const val DEAD_END_BODY =
        "ChatGPT sign-in needs a browser, and this TV doesn't have one that works for it. " +
            "Install Tuvora on a phone or computer, sign in to the same Tuvora account, and scan the code from there. " +
            "Everything else on this TV works without it."
    const val DEAD_END_LINK = "Get Tuvora: tuvora.co"
    const val DOWNLOAD_URL = "https://tuvora.co"

    // Confirms: upstream's dialog (E2), Cancel first and focused (DR-48, style guide 12.2)
    const val DISCONNECT_TITLE = "Disconnect ChatGPT from this TV?"
    const val DISCONNECT_BODY = "Ask stops working here until you connect again. Your collections, changes and chats stay."
    const val DISCONNECT_CONFIRM = "Disconnect"
    const val DELETE_CHATS = "Delete chats"
    const val DELETE_CHATS_TITLE = "Delete all chats on this TV?"
    fun deleteChatsBody(count: Int, profile: String?): String =
        "This removes $count ${if (count == 1) "chat" else "chats"}${profile?.let { " for $it" }.orEmpty()}. Changes you already applied stay."
    const val NO_RECENT_CHATS = "No earlier chats on this TV."
    const val RECENT_FAILED = "Couldn't open your earlier chats."
    const val RECENT_NOTE = "Kept on this TV only."
    fun ageLabel(ageMs: Long): String {
        val days = (ageMs / (24L * 60 * 60 * 1000)).toInt()
        return when {
            days <= 0 -> "Today"
            days == 1 -> "Yesterday"
            else -> "$days days ago"
        }
    }

    // Thread (§2.2, §3.0, §5)
    const val STOPPED = "Stopped. Nothing was changed."
    const val STOPPED_LEFT = "Stopped when you left. Nothing was changed."
    const val ASK_AGAIN = "Ask again"
    const val NOTHING_TO_DO = "Already sorted. That's how it is right now, so there's nothing to change."
    const val NO_MATCHES_TITLE = "Nothing fits all of that"
    fun noMatchesBody(criteria: List<String>) =
        "We looked for ${criteria.joinToString(" · ").ifBlank { "that" }} and no real title matched every part. Loosen one and ask again."
    const val CUT = "That's as far as it got."
    const val TRIMMED = "Earlier messages were removed to save space."
    const val IN_ASSISTANTS_WORDS = "In the assistant's words."
    const val SAVE_AS_COLLECTION = "Save as a collection"
    const val SOURCES = "Sources"
    fun andMore(n: Int) = "and $n more"

    // Preview (§3.0.1)
    const val APPLY = "Apply"
    const val APPLYING = "Saving…"
    const val FOOTNOTE = "Nothing changes until you press Apply."
    /** DR-48: a plain confirm; Undo follows on the Done line when the server offers it. */
    const val DESTRUCTIVE_FOOTNOTE = "Nothing is deleted until you press Delete."
    const val DELETE = "Delete"
    const val CANCEL = "Cancel"
    const val REPLACED = "Replaced · A newer preview is below."
    const val KEPT = "Kept · Nothing was changed."
    const val EXPIRED = "Expired"
    const val EXPIRED_LINE = "This preview is from an earlier chat and can't be applied. Ask again for a fresh one."
    const val APPLIED = "Applied"
    const val UNDONE = "Undone"
    const val DONE = "Done. It's on all your devices."
    const val DONE_SYNC = "Give the others a moment to sync."
    const val UNDO = "Undo"
    const val UNDO_DONE = "Put back. As you were."
    const val PUTTING_BACK = "Putting it back…"
    const val NEW = "New"
    const val NOW = "Now"
    const val STALE_TITLE = "Something changed while we were looking"
    const val STALE_BODY =
        "This was edited after the first preview was made — maybe on another device. Here's the fresh version. Nothing has been saved yet."

    fun progressLine(p: ProgressAnswer): String = when {
        p.finished && p.episode == null -> "Finished"
        p.season != null && p.episode != null && p.episodesInSeason != null -> "Season ${p.season} · Episode ${p.episode} of ${p.episodesInSeason}"
        p.season != null && p.episode != null -> "Season ${p.season} · Episode ${p.episode}"
        else -> "${p.percent}% watched"
    }

    fun episodesLeft(n: Int): String = when (n) {
        0 -> "Last episode of the season"
        1 -> "1 episode left"
        else -> "$n episodes left"
    }

    fun failureTitle(copy: FailureCopy): String = when (copy) {
        FailureCopy.E1_NOT_ELIGIBLE -> "This needs a paid ChatGPT plan"
        FailureCopy.E2_USAGE_LIMIT -> "ChatGPT says you've hit your limit"
        FailureCopy.E3_UNAVAILABLE, FailureCopy.X1_REQUEST_REFUSED -> "ChatGPT isn't answering"
        FailureCopy.E4_SIGNED_OUT -> EXPIRED_TITLE
        FailureCopy.E5_OFFLINE -> "You're offline"
        FailureCopy.E6_STALLED -> "ChatGPT stopped replying"
        FailureCopy.E7_TOO_BIG -> "That request was too big"
        FailureCopy.T1_RATE_LIMITED -> "Too many requests"
        FailureCopy.T2_TUVORA_DOWN -> "Tuvora's server didn't answer"
        FailureCopy.T3_PROVIDER_UNREACHABLE -> "Couldn't reach your playlist or add-on"
        FailureCopy.T4_PROVIDER_REFUSED -> "Your playlist refused the sign-in"
        FailureCopy.T5_NOT_EDITABLE -> "These collections can't be edited here"
        FailureCopy.T6_TOO_MUCH -> "That change is too big"
        FailureCopy.T7_NOT_IN_REGION -> "That service isn't listed there"
        FailureCopy.T8_TITLE_DATABASE -> "Couldn't reach the title database"
        FailureCopy.G1_SCRAMBLED -> "Couldn't show that answer"
        FailureCopy.U1_UNDO_CHANGED -> "Couldn't put it back"
        FailureCopy.A1_NEEDS_TUVORA_ACCOUNT -> NEEDS_ACCOUNT_TITLE
    }

    fun failureBody(copy: FailureCopy, failure: AssistantFailure?): String = when (copy) {
        FailureCopy.E1_NOT_ELIGIBLE ->
            "Your ChatGPT account connected fine, but it's on the free plan, and OpenAI only lets paid plans (Plus or Pro) power other apps. Nothing is wrong with Tuvora or your account."
        FailureCopy.E2_USAGE_LIMIT ->
            "Your plan's usage for this window is used up — ChatGPT and every app on your plan share it. It usually resets within 5 hours. Your request is still here."
        FailureCopy.E3_UNAVAILABLE, FailureCopy.X1_REQUEST_REFUSED -> "OpenAI didn't answer. Nothing was changed. Press Retry in a moment."
        FailureCopy.E4_SIGNED_OUT ->
            "The connection on this TV expired or was removed in ChatGPT. Reconnect and you can carry on; your request is still here."
        FailureCopy.E5_OFFLINE -> "Ask needs the internet for both ChatGPT and Tuvora. Nothing was changed."
        FailureCopy.E6_STALLED -> "We stopped waiting after 25 seconds without a reply. Nothing was changed."
        FailureCopy.E7_TOO_BIG -> "It took more steps than one request is allowed. Nothing was changed. Ask for a smaller piece."
        FailureCopy.T1_RATE_LIMITED ->
            "Tuvora got a lot of requests in a short time. Nothing was changed. Retry works again in ${failure?.retryAfterSeconds ?: 30} seconds."
        FailureCopy.T2_TUVORA_DOWN -> "ChatGPT is fine; the problem is on our side. Nothing was changed."
        FailureCopy.T3_PROVIDER_UNREACHABLE ->
            "It didn't answer when we asked for its list, so there was nothing to work from. Nothing was changed."
        FailureCopy.T4_PROVIDER_REFUSED ->
            "It refused the sign-in details saved for it. Nothing was changed. Check the playlist in IPTV settings."
        FailureCopy.T5_NOT_EDITABLE -> "They're managed somewhere else, so nothing here can change them."
        FailureCopy.T6_TOO_MUCH -> "That's more than one change can hold. Ask for a smaller change."
        FailureCopy.T7_NOT_IN_REGION -> "So a tab for it would be empty there."
        FailureCopy.T8_TITLE_DATABASE ->
            "It didn't answer, so there were no real titles to show, and we don't show made-up ones. Nothing was changed."
        FailureCopy.G1_SCRAMBLED ->
            "ChatGPT replied, but not in a shape Tuvora can draw, and we don't show half an answer as if it were whole. Nothing was changed."
        FailureCopy.U1_UNDO_CHANGED -> "It changed after you applied it, or the time for Undo ran out. Nothing was changed."
        FailureCopy.A1_NEEDS_TUVORA_ACCOUNT ->
            "This TV is signed out of Tuvora, so Ask can't reach your collections, Home rows or playlists. Nothing was changed; your request is still here."
    }

    fun action(action: FailureAction): String = when (action) {
        FailureAction.RETRY -> RETRY
        FailureAction.EDIT_REQUEST -> "Edit request"
        FailureAction.SEE_PLANS -> "See ChatGPT plans"
        FailureAction.DISCONNECT -> DISCONNECT
        FailureAction.MANAGE_USAGE -> MANAGE_USAGE
        FailureAction.CONTINUE_WITH_CHATGPT -> CONNECT
        FailureAction.OPEN_PLAYLIST_SETTINGS -> "Edit request"
        FailureAction.PICK_ANOTHER_COUNTRY -> "Pick another country"
        FailureAction.OK -> "OK"
        FailureAction.SIGN_IN_TUVORA -> SIGN_IN_TUVORA
    }

    /** Every on-screen string, for the copy-rules test. */
    internal fun allFixed(): List<String> = listOf(
        PANEL_TITLE, ENTRY_LABEL, HEADER_PLAN, LIMIT_LINE, COMPOSER_PLACEHOLDER, MORE, NEW_CHAT, RECENT_CHATS, SETTINGS,
        MANAGE_USAGE, SEND, STOP, MIC, CLOSE, CAPTION_MIC, CAPTION_STOP, CAPTION_FIELD, CAPTION_SEND, CAPTION_MORE,
        NEEDS_ACCOUNT_TITLE, NEEDS_ACCOUNT_BODY, NEEDS_ACCOUNT_NOTE, SIGN_IN_TUVORA, NOT_NOW,
        CONNECT_PANEL_TITLE, CONNECT_PANEL_BODY, CONNECT, RETRY, PLAN_NOTICE_TITLE, PLAN_NOTICE_BODY, GOT_IT, DATA_NOTICE,
        DATA_NOTICE_BANNER_TITLE, SETTINGS_WATCH_TITLE, SETTINGS_WATCH_BODY, DISCONNECT, EXPIRED_TITLE, EXPIRED_BODY,
        CONNECT_TITLE, CONNECT_STEP_1, CONNECT_STEP_2, CONNECT_STEP_3, CONNECT_COMPUTER, CONNECT_NO_DEVICE, NEW_CODE,
        MAKING_CODE, CONNECTING, CONNECTING_BODY, CODE_EXPIRED, LOST_TOUCH, REFUSED, DEAD_END_TITLE, DEAD_END_BODY,
        DISCONNECT_TITLE, DISCONNECT_BODY, DISCONNECT_CONFIRM, DELETE_CHATS, DELETE_CHATS_TITLE,
        NO_RECENT_CHATS, RECENT_FAILED, RECENT_NOTE, STOPPED, STOPPED_LEFT, ASK_AGAIN, NOTHING_TO_DO, NO_MATCHES_TITLE, CUT,
        TRIMMED, SAVE_AS_COLLECTION, APPLY, APPLYING, FOOTNOTE, DESTRUCTIVE_FOOTNOTE, DELETE, CANCEL, REPLACED, KEPT,
        EXPIRED, EXPIRED_LINE, APPLIED, UNDONE, DONE, DONE_SYNC, UNDO, UNDO_DONE, PUTTING_BACK, STALE_TITLE, STALE_BODY,
    ) + CONNECT_POINTS +
        ConnectFailure.entries.flatMap { connectFailure(it).toList() } +
        CreateFailure.entries.map(::createFailed) +
        FailureCopy.entries.flatMap { listOf(failureTitle(it), failureBody(it, null)) } +
        FailureAction.entries.map(::action)
}
