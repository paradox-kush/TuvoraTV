package com.nuvio.tv.core.assistant.api

/**
 * A turn that failed, as the user sees it: one row of PATTERN §6. The copy (title, body) is the UI's, looked up by
 * [copy]; this carries only what the copy and its buttons need. A failure is a card with an action — it is never
 * drawn as an empty answer.
 */
data class AssistantFailure(
    val copy: FailureCopy,
    val actions: List<FailureAction>,
    val retry: RetryRule = RetryRule.Manual,
    /** E2: when the usage window resets, if anyone told us. OpenAI documents no reset field (read 2026-12-04), so usually null. */
    val resetAtMs: Long? = null,
    /** T1: seconds until Retry is enabled. */
    val retryAfterSeconds: Int? = null,
    /** A stable key for telemetry (`assistant_limit.reason`, error enums). Never a host, message or user text. */
    val reason: String,
)

/** The §6 row ids. */
enum class FailureCopy {
    E1_NOT_ELIGIBLE,
    E2_USAGE_LIMIT,
    E3_UNAVAILABLE,
    E4_SIGNED_OUT,
    E5_OFFLINE,
    E6_STALLED,
    E7_TOO_BIG,
    T1_RATE_LIMITED,
    T2_TUVORA_DOWN,
    T3_PROVIDER_UNREACHABLE,
    T4_PROVIDER_REFUSED,
    T5_NOT_EDITABLE,
    T6_TOO_MUCH,
    T7_NOT_IN_REGION,
    T8_TITLE_DATABASE,
    G1_SCRAMBLED,
    /** Undo found the thing changed since the apply (or already gone): putting it back would undo more than this. */
    U1_UNDO_CHANGED,

    /** The Tuvora session is gone (a 401 from Tuvora's own server, not ChatGPT): Sign in, never Retry (F17). */
    A1_NEEDS_TUVORA_ACCOUNT,

    /**
     * Not in PATTERN §6: OpenAI refused something about *our* request or our client (unsupported capability, wrong
     * route, `chatpass_v2_*`, `invalid_client`), or a region/policy block before the stream opened. It is a Tuvora
     * bug or an account policy, not the user's doing. Needs copy from the owner (reported as an open question);
     * until then the UI draws E3's words without the backoff.
     */
    X1_REQUEST_REFUSED,
}

enum class FailureAction {
    RETRY,
    EDIT_REQUEST,
    SEE_PLANS,
    DISCONNECT,
    MANAGE_USAGE,
    CONTINUE_WITH_CHATGPT,
    OPEN_PLAYLIST_SETTINGS,
    PICK_ANOTHER_COUNTRY,
    OK,

    /** Opens the TV's Tuvora sign-in (QR / code) screen. */
    SIGN_IN_TUVORA,
}

sealed interface RetryRule {
    /** The user presses Retry; nothing re-runs by itself. */
    data object Manual : RetryRule
    /** No Retry at all (E1: retrying cannot help). */
    data object Never : RetryRule
    /** E3: automatic retries after these waits, then manual (2 s, 8 s). */
    data class Backoff(val delaysMs: List<Long>) : RetryRule
}
