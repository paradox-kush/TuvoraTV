package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.api.ToolsError
import com.nuvio.tv.core.assistant.connection.api.ConnectionError

/** The fixed tool → phrase map of PATTERN §4.1 ("Working"). Never model-written; no user data in it. */
object AssistantStatusLine {
    const val THINKING = "Thinking it over…"
    const val PUTTING_TOGETHER = "Putting it together…"
    const val STILL_ON_IT = " Still on it."

    /** After this long on one step the line gains " Still on it." (once). */
    const val STILL_ON_IT_AFTER_MS = 12_000L

    fun forTool(name: String): String {
        val tool = name.removePrefix("tuvora_")
        return when {
            tool.startsWith("preview_") -> "Working out the changes…"
            tool in setOf("get_account_overview", "list_devices", "list_addons", "check_health") -> "Checking what you've got…"
            tool in setOf("list_addon_catalogs", "find_filter_values") -> "Looking through your catalogs…"
            tool == "list_collections" || tool == "export_collection" -> "Reading your collections…"
            tool == "get_home_layout" -> "Looking at your Home rows…"
            tool in setOf("list_playlists", "list_live_categories", "search_live_channels") -> "Going through your channels…"
            tool == "find_duplicate_channels" -> "Hunting for duplicates…"
            tool == "guide_coverage" -> "Checking the TV guide…"
            tool == "list_favourites" -> "Reading your favourites…"
            tool == "titles_discover" || tool == "titles_lookup" -> "Finding real titles…"
            tool == "titles_availability" -> "Checking where they play…"
            tool == "watch_context" || tool == "watch_history" -> "Looking at what you watched…"
            tool == "watch_progress" -> "Checking how far you are…"
            tool == "guide_lookup" -> "Reading the TV guide…"
            else -> THINKING
        }
    }

    /** A finished step, for the line of steps under "Working" ("Read your collections · Found real titles"). */
    fun doneStep(name: String): String? {
        val tool = name.removePrefix("tuvora_")
        return when {
            tool.startsWith("preview_") -> "Worked out the changes"
            tool in setOf("get_account_overview", "list_devices", "list_addons", "check_health") -> "Checked what you've got"
            tool in setOf("list_addon_catalogs", "find_filter_values") -> "Looked through your catalogs"
            tool == "list_collections" || tool == "export_collection" -> "Read your collections"
            tool == "get_home_layout" -> "Looked at your Home rows"
            tool in setOf("list_playlists", "list_live_categories", "search_live_channels") -> "Went through your channels"
            tool == "find_duplicate_channels" -> "Hunted for duplicates"
            tool == "guide_coverage" -> "Checked the TV guide"
            tool == "list_favourites" -> "Read your favourites"
            tool == "titles_discover" || tool == "titles_lookup" -> "Found real titles"
            tool == "titles_availability" -> "Checked where they play"
            tool == "watch_history" -> "Looked at what you watched"
            tool == "watch_progress" -> "Checked how far you are"
            tool == "guide_lookup" -> "Read the TV guide"
            else -> null
        }
    }

    fun withPatience(line: String, onStepForMs: Long): String =
        if (onStepForMs >= STILL_ON_IT_AFTER_MS) line + STILL_ON_IT else line
}

/** The empty chat (PATTERN §4.1): a greeting from the device, never a request. */
object AssistantGreetingPolicy {
    const val SUBLINE = "You check every change before it's saved."

    fun greeting(hourOfDay: Int): String {
        val part = when (hourOfDay) {
            in 5..11 -> "Morning"
            in 12..17 -> "Afternoon"
            else -> "Evening"
        }
        return "$part. What can I help with?"
    }

    /** From Home / Search (Desktop opens the panel over any screen; these are the general ones). Up to four. */
    val chips: List<String> = listOf("What should I watch tonight?", "Make a collection of…", "Tidy my Home rows", "What can you do?")
}

/**
 * Replies the device gives by itself, with no model request (`AssistantSmallTalkPolicy`, PATTERN §3.0/§5): greetings,
 * thanks, "What can you do?", and "apply it" said in words (writes need the button). Null: send it to the model.
 */
object AssistantSmallTalkPolicy {
    const val WHAT_I_DO =
        "I set things up and suggest things to watch: collections, Home rows, playlists, Live TV and picks. " +
            "You see every change as a preview first, and nothing is saved until you press Apply."
    const val NEEDS_BUTTON = "That one needs your button. Press Apply on the preview."
    const val NO_PREVIEW = "There's no preview waiting. Tell me what to change."

    private val GREETINGS = setOf("hi", "hello", "hey", "hiya", "yo", "evening", "morning", "afternoon", "good evening", "good morning", "good afternoon")
    private val THANKS = setOf("thanks", "thank you", "cheers", "ta", "thx", "great thanks", "perfect thanks")
    private val CAPABILITIES = setOf("what can you do", "what can you do?", "help", "what do you do")
    private val APPLY_WORDS = setOf("apply", "apply it", "yes do it", "do it", "yes apply it", "go ahead", "save it")

    fun reply(message: String, hasLivePreview: Boolean): String? {
        val m = message.trim().lowercase().trimEnd('.', '!', '?').replace(Regex("[,!]"), "").replace(Regex("\\s+"), " ")
        return when (m) {
            in GREETINGS -> "Hello. What can I help with?"
            in THANKS -> "Any time."
            in CAPABILITIES, "what can you do" -> WHAT_I_DO
            in APPLY_WORDS -> if (hasLivePreview) NEEDS_BUTTON else NO_PREVIEW
            else -> null
        }
    }
}

/**
 * The ChatGPT connection's typed errors as the thread's [ErrorDecision] (PATTERN §6). The connection already made
 * its one refresh-then-retry on a 401 (lane C1 note), so nothing here asks for another refresh.
 */
object ConnectionFailurePolicy {
    const val REASON_TUVORA_SIGNED_OUT = "tuvora_signed_out"

    fun decide(error: ConnectionError, webSearchRequested: Boolean): ErrorDecision = when (error) {
        ConnectionError.NotEligible -> AssistantErrorPolicy.onModelError(403, "subscription_sharing_user_not_eligible")
        ConnectionError.UsageLimitReached -> AssistantErrorPolicy.onModelError(429, "subscription_sharing_usage_limit_exceeded")
        is ConnectionError.PlanUnavailable -> AssistantErrorPolicy.onModelError(503, "subscription_sharing_usage_unavailable")
        is ConnectionError.UnsupportedCapability -> AssistantErrorPolicy.onModelError(
            400, "subscription_sharing_unsupported_capability", error.param, webSearchRequested, refreshedAlready = true,
        )
        ConnectionError.RouteNotSupported -> AssistantErrorPolicy.onModelError(403, "subscription_sharing_route_not_supported")
        is ConnectionError.ClientMisconfigured -> AssistantErrorPolicy.onRefreshError("invalid_client")
        // The refresh token is dead or the user was revoked: credentials go, E4 asks to sign in again.
        is ConnectionError.SignInExpired, ConnectionError.NotSignedIn -> AssistantErrorPolicy.onRefreshError("invalid_grant")
        is ConnectionError.Forbidden -> AssistantErrorPolicy.onModelError(403, error.code, refreshedAlready = true)
        is ConnectionError.RateLimited -> AssistantErrorPolicy.onModelError(429, error.code, refreshedAlready = true)
        is ConnectionError.ServerError -> AssistantErrorPolicy.onModelError(error.status, null, refreshedAlready = true)
        is ConnectionError.BadRequest -> AssistantErrorPolicy.onModelError(error.status, error.code, error.param, webSearchRequested, refreshedAlready = true)
        ConnectionError.Network -> ErrorDecision.Show(AssistantErrorPolicy.offline(), clearCredentials = false)
        ConnectionError.StreamStalled -> ErrorDecision.Show(AssistantErrorPolicy.stalled(), clearCredentials = false)
        // Closed early or failed mid-answer: OpenAI's side, retried with backoff like E3.
        ConnectionError.StreamEndedEarly, is ConnectionError.ResponseFailed ->
            AssistantErrorPolicy.onModelError(503, null, refreshedAlready = true)
        // max_output_tokens / content_filter: the request has to change.
        is ConnectionError.Incomplete -> ErrorDecision.Show(AssistantErrorPolicy.tooBig(), clearCredentials = false)
        ConnectionError.SecureStorageUnavailable -> AssistantErrorPolicy.onRefreshError("invalid_client")
        is ConnectionError.SignIn -> AssistantErrorPolicy.onRefreshError("invalid_grant")
    }

    /** The tools endpoint refused the HTTP call (not a tool error inside a 200). */
    fun tools(error: ToolsError): AssistantFailure = when (error) {
        is ToolsError.RateLimited -> AssistantErrorPolicy.onToolError("rate_limited", error.retryAfterSeconds)
        ToolsError.Network -> AssistantErrorPolicy.offline()
        // Signed out of Tuvora: ChatGPT is fine and Retry cannot help. One button, Sign in to Tuvora (F17).
        ToolsError.NotSignedInToTuvora -> AssistantFailure(
            FailureCopy.A1_NEEDS_TUVORA_ACCOUNT, listOf(FailureAction.SIGN_IN_TUVORA), RetryRule.Never,
            reason = REASON_TUVORA_SIGNED_OUT,
        )
        is ToolsError.Unavailable, is ToolsError.BadRequest, is ToolsError.ConfirmRefused ->
            AssistantErrorPolicy.onToolError("backend_unavailable")
    }
}
