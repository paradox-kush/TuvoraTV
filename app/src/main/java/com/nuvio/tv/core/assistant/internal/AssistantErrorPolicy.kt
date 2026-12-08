package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AssistantFailure
import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.RetryRule

/**
 * Maps what went wrong to what the user sees (PATTERN §6), or to one silent recovery step first.
 *
 * Codes verified 2026-12-04 against OpenAI's "Errors and recovery" page for ChatGPT plan usage
 * (developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery):
 *  - `subscription_sharing_user_not_eligible` 403 → explain, never loop through OAuth (E1)
 *  - `subscription_sharing_usage_limit_exceeded` 429 → pause, link to Usage; no reset field is documented, and the
 *    code alone does not say the whole plan is empty (an app-specific limit can apply) (E2)
 *  - `subscription_sharing_usage_unavailable` / `subscription_sharing_user_unavailable` 503 → keep credentials,
 *    bounded backoff (E3)
 *  - `subscription_sharing_invalid_user` 401 → keep credentials; ask to sign in again only after a confirmed
 *    revocation or a terminal refresh error (so: refresh once, then E4)
 *  - `subscription_sharing_unsupported_capability` 400 (inspect `error.param`), `subscription_sharing_route_not_supported`
 *    403, `chatpass_v2_scope_not_authorized` / `chatpass_v2_invalid_authorization_context` 403 → do not retry the same body
 *  - token endpoint: `invalid_grant`, `invalid_refresh_token`, `token_expired`, `refresh_token_expired`,
 *    `refresh_token_invalidated`, `refresh_token_reused` → clear tokens, sign in again; `invalid_client` → config, no loop
 *  - before the stream opens the body may be `{"detail": …}` with no code: 401 / 403 / 503 by status only.
 */
object AssistantErrorPolicy {
    /** E3's automatic retries: 2 s, 8 s, then manual (PATTERN §6). */
    val UNAVAILABLE_BACKOFF_MS: List<Long> = listOf(2_000L, 8_000L)

    private val TERMINAL_REFRESH_CODES = setOf(
        "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
        "refresh_token_invalidated", "refresh_token_reused",
    )

    /**
     * An error from `/v1/responses`. [refreshedAlready] is true when this request already followed a token refresh
     * made because of a 401, so a second 401 is not refreshed again (no loop).
     * [param] is `error.param`; [webSearchRequested] says whether the request carried the web search tool.
     */
    fun onModelError(
        httpStatus: Int,
        code: String?,
        param: String? = null,
        webSearchRequested: Boolean = false,
        refreshedAlready: Boolean = false,
    ): ErrorDecision = when (code) {
        "subscription_sharing_user_not_eligible" -> show(notEligible())
        "subscription_sharing_usage_limit_exceeded" -> show(usageLimit(resetAtMs = null))
        "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> show(unavailable(code.removePrefix("subscription_sharing_")))
        "subscription_sharing_invalid_user" ->
            if (refreshedAlready) ErrorDecision.Show(signedOut("invalid_user"), clearCredentials = false) else ErrorDecision.RefreshThenRetry
        "subscription_sharing_unsupported_capability" ->
            // §3.2: web search refused by account, workspace or model policy → retry once without it, say so once.
            if (webSearchRequested && param.orEmpty().contains("web_search")) ErrorDecision.RetryWithoutWebSearch
            else show(refused("unsupported_capability"))
        "subscription_sharing_route_not_supported" -> show(refused("route_not_supported"))
        "chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context" -> show(refused("not_authorized"))
        else -> byStatus(httpStatus, refreshedAlready)
    }

    /** A failure of the token endpoint while refreshing. */
    fun onRefreshError(code: String?): ErrorDecision = when (code) {
        in TERMINAL_REFRESH_CODES -> ErrorDecision.Show(signedOut("refresh_terminal"), clearCredentials = true)
        "invalid_client" -> show(refused("invalid_client"))
        // A network or server hiccup while refreshing: credentials are NOT erased for a temporary failure.
        else -> show(unavailable("refresh_unavailable"))
    }

    /** No network at all on the device (E5). */
    fun offline(): AssistantFailure =
        AssistantFailure(FailureCopy.E5_OFFLINE, listOf(FailureAction.RETRY), reason = "offline")

    fun stalled(): AssistantFailure =
        AssistantFailure(FailureCopy.E6_STALLED, listOf(FailureAction.RETRY), reason = "stalled")

    fun tooBig(): AssistantFailure =
        AssistantFailure(FailureCopy.E7_TOO_BIG, listOf(FailureAction.EDIT_REQUEST), reason = "too_long")

    fun scrambled(): AssistantFailure =
        AssistantFailure(FailureCopy.G1_SCRAMBLED, listOf(FailureAction.RETRY, FailureAction.EDIT_REQUEST), reason = "layout_invalid")

    /** Undo refused because the thing changed after the apply (`preview_stale` / `not_found` on the inverse). */
    fun undoChanged(): AssistantFailure =
        AssistantFailure(FailureCopy.U1_UNDO_CHANGED, listOf(FailureAction.OK), RetryRule.Never, reason = "undo_changed")

    /** The title database (TMDB) unreachable or timed out with nothing resolved (T8). */
    fun titleDatabase(): AssistantFailure =
        AssistantFailure(FailureCopy.T8_TITLE_DATABASE, listOf(FailureAction.RETRY), reason = "title_database")

    /**
     * A Tuvora server tool's error code (nuvio-web `TOOLS`), PATTERN §6 T1–T7. [retryAfterSeconds] for
     * `rate_limited`. An unknown code is "Tuvora's server didn't answer" — never an empty result.
     */
    fun onToolError(code: String, retryAfterSeconds: Int? = null): AssistantFailure = when (code) {
        "rate_limited" -> AssistantFailure(
            FailureCopy.T1_RATE_LIMITED, listOf(FailureAction.RETRY),
            retryAfterSeconds = retryAfterSeconds, reason = code,
        )
        "backend_unavailable", "timeout", "busy_try_again" ->
            AssistantFailure(FailureCopy.T2_TUVORA_DOWN, listOf(FailureAction.RETRY), reason = code)
        "provider_unreachable", "provider_timeout", "addon_unreachable" ->
            AssistantFailure(FailureCopy.T3_PROVIDER_UNREACHABLE, listOf(FailureAction.RETRY), reason = code)
        "provider_auth_failed", "provider_blocked" ->
            AssistantFailure(FailureCopy.T4_PROVIDER_REFUSED, listOf(FailureAction.OPEN_PLAYLIST_SETTINGS), RetryRule.Never, reason = code)
        "collections_not_editable" ->
            AssistantFailure(FailureCopy.T5_NOT_EDITABLE, listOf(FailureAction.OK), RetryRule.Never, reason = code)
        "limit_exceeded", "group_limit", "too_many_channels" ->
            AssistantFailure(FailureCopy.T6_TOO_MUCH, listOf(FailureAction.EDIT_REQUEST), RetryRule.Never, reason = code)
        "service_unavailable_in_region" -> AssistantFailure(
            FailureCopy.T7_NOT_IN_REGION, listOf(FailureAction.PICK_ANOTHER_COUNTRY, FailureAction.EDIT_REQUEST),
            RetryRule.Never, reason = code,
        )
        else -> AssistantFailure(FailureCopy.T2_TUVORA_DOWN, listOf(FailureAction.RETRY), reason = "tool_unknown")
    }

    private fun byStatus(httpStatus: Int, refreshedAlready: Boolean): ErrorDecision = when {
        httpStatus == 401 ->
            if (refreshedAlready) ErrorDecision.Show(signedOut("http_401"), clearCredentials = false) else ErrorDecision.RefreshThenRetry
        // Pre-stream admission refused (policy, serving region): a restriction to surface, not a retry.
        httpStatus == 403 -> show(refused("http_403"))
        httpStatus == 429 -> show(usageLimit(resetAtMs = null))
        httpStatus == 400 || httpStatus == 404 || httpStatus == 422 -> show(refused("http_${httpStatus}"))
        httpStatus >= 500 -> show(unavailable("http_5xx"))
        else -> show(unavailable("http_other"))
    }

    private fun show(failure: AssistantFailure) = ErrorDecision.Show(failure, clearCredentials = false)

    private fun notEligible() = AssistantFailure(
        FailureCopy.E1_NOT_ELIGIBLE, listOf(FailureAction.SEE_PLANS, FailureAction.DISCONNECT), RetryRule.Never,
        reason = "not_eligible",
    )

    fun usageLimit(resetAtMs: Long?) = AssistantFailure(
        FailureCopy.E2_USAGE_LIMIT, listOf(FailureAction.MANAGE_USAGE, FailureAction.RETRY),
        resetAtMs = resetAtMs, reason = "usage_limit",
    )

    private fun unavailable(reason: String) = AssistantFailure(
        FailureCopy.E3_UNAVAILABLE, listOf(FailureAction.RETRY), RetryRule.Backoff(UNAVAILABLE_BACKOFF_MS),
        reason = reason,
    )

    private fun signedOut(reason: String) = AssistantFailure(
        FailureCopy.E4_SIGNED_OUT, listOf(FailureAction.CONTINUE_WITH_CHATGPT), RetryRule.Never, reason = reason,
    )

    private fun refused(reason: String) = AssistantFailure(
        FailureCopy.X1_REQUEST_REFUSED, listOf(FailureAction.EDIT_REQUEST), RetryRule.Never, reason = reason,
    )
}

sealed interface ErrorDecision {
    /** Refresh the ChatGPT token once (serialised per session), then re-send the same request. Nothing is shown yet. */
    data object RefreshThenRetry : ErrorDecision

    /** Re-send once without the web search tool; the answer then carries "Web search isn't available…" once per app session. */
    data object RetryWithoutWebSearch : ErrorDecision

    /** End the turn with this card. [clearCredentials] only on a terminal refresh error — never for a temporary one. */
    data class Show(val failure: AssistantFailure, val clearCredentials: Boolean) : ErrorDecision
}
