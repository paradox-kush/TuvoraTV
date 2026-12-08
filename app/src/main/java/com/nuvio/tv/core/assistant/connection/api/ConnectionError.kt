package com.nuvio.tv.core.assistant.connection.api

/**
 * A raw, typed classification of everything that can go wrong on the ChatGPT connection. No user-facing copy here:
 * the thread machine (lane A) maps these to words. [recovery] is the action OpenAI's errors-and-recovery page
 * prescribes, so the caller never has to re-derive it from codes.
 */
sealed interface ConnectionError {
    val recovery: Recovery

    enum class Recovery {
        /** Retry later with bounded backoff; keep the credentials. */
        RETRY_WITH_BACKOFF,
        /** Retry once the user asks (a stalled or cut stream, a network blip). */
        RETRY,
        /** Clear tokens and sign in again (the saved client id is reused). */
        SIGN_IN_AGAIN,
        /** Stop and explain; repeating the request cannot succeed. */
        STOP,
        /** The request itself must change (drop the unsupported input). */
        CHANGE_REQUEST,
    }

    // ---- sign-in ----------------------------------------------------------------------------------------------
    sealed interface SignIn : ConnectionError {
        override val recovery: Recovery get() = Recovery.RETRY

        /** `127.0.0.1:1455` could not be bound (another app holds it). */
        data object PortInUse : SignIn
        data object BrowserUnavailable : SignIn
        /** No callback inside the bounded wait. */
        data object TimedOut : SignIn
        /** The callback's `state` is not ours: ignored, never exchanged. */
        data object StateMismatch : SignIn
        /** The user (or OpenAI) refused: `error=` on the callback. */
        data class Denied(val error: String) : SignIn
        data object MissingCode : SignIn
        /** No issued `oaiapp_…` client id in the callback and none saved. */
        data object NoIssuedClientId : SignIn
        data class TokenExchangeFailed(val status: Int?, val code: String?) : SignIn
        data object MissingIdToken : SignIn
        data object NonceMismatch : SignIn
        data object AudienceMismatch : SignIn
        data object IssuerMismatch : SignIn
        data object IdTokenExpired : SignIn
        /** Bad signature, unknown key, unsupported algorithm, or the JWKS could not be read. */
        data class SignatureInvalid(val reason: String) : SignIn
        /** The grant lacks `chatgpt.tokens.use.direct`: a valid sign-in that cannot use the plan. */
        data object PlanScopeMissing : SignIn {
            override val recovery: Recovery get() = Recovery.STOP
        }
    }

    // ---- session / plan ---------------------------------------------------------------------------------------
    data object NotSignedIn : ConnectionError {
        override val recovery get() = Recovery.SIGN_IN_AGAIN
    }

    /** Refresh token dead (`invalid_grant`, `refresh_token_reused`, …) or `subscription_sharing_invalid_user`. */
    data class SignInExpired(val code: String?) : ConnectionError {
        override val recovery get() = Recovery.SIGN_IN_AGAIN
    }

    /** `invalid_client`, `chatpass_v2_*`: our configuration, not the user's. */
    data class ClientMisconfigured(val code: String?) : ConnectionError {
        override val recovery get() = Recovery.STOP
    }

    /** `subscription_sharing_user_not_eligible` (403): no Plus/Pro, or the workspace forbids it. */
    data object NotEligible : ConnectionError {
        override val recovery get() = Recovery.STOP
    }

    /** `subscription_sharing_usage_limit_exceeded` (429). No reset time is published; do not invent one. */
    data object UsageLimitReached : ConnectionError {
        override val recovery get() = Recovery.STOP
    }

    /** `subscription_sharing_usage_unavailable` / `_user_unavailable` / a bare 503. */
    data class PlanUnavailable(val code: String?) : ConnectionError {
        override val recovery get() = Recovery.RETRY_WITH_BACKOFF
    }

    /** `subscription_sharing_unsupported_capability` (400); [param] names the input to drop. */
    data class UnsupportedCapability(val param: String?) : ConnectionError {
        override val recovery get() = Recovery.CHANGE_REQUEST
    }

    /** `subscription_sharing_route_not_supported` (403). */
    data object RouteNotSupported : ConnectionError {
        override val recovery get() = Recovery.STOP
    }

    /** A 403 with no known code (policy or region at admission). */
    data class Forbidden(val code: String?) : ConnectionError {
        override val recovery get() = Recovery.STOP
    }

    /** A 429 with no known code. */
    data class RateLimited(val code: String?) : ConnectionError {
        override val recovery get() = Recovery.RETRY_WITH_BACKOFF
    }

    data class ServerError(val status: Int) : ConnectionError {
        override val recovery get() = Recovery.RETRY_WITH_BACKOFF
    }

    /** Any other 4xx; [code]/[param] are OpenAI's, verbatim. */
    data class BadRequest(val status: Int, val code: String?, val param: String?) : ConnectionError {
        override val recovery get() = Recovery.CHANGE_REQUEST
    }

    /** DNS, TLS, connection reset, … before or during the call. Never carries a host or message. */
    data object Network : ConnectionError {
        override val recovery get() = Recovery.RETRY
    }

    /** No stream event for the stall deadline (25 s). */
    data object StreamStalled : ConnectionError {
        override val recovery get() = Recovery.RETRY
    }

    /** The stream closed before `response.completed`. */
    data object StreamEndedEarly : ConnectionError {
        override val recovery get() = Recovery.RETRY
    }

    /** `response.failed` / `error` event whose code is not one of the above. */
    data class ResponseFailed(val code: String?) : ConnectionError {
        override val recovery get() = Recovery.RETRY
    }

    /** `response.incomplete` (e.g. `max_output_tokens`, `content_filter`). */
    data class Incomplete(val reason: String?) : ConnectionError {
        override val recovery get() = Recovery.STOP
    }

    /** No OS secure store could hold the tokens; nothing was written in plaintext. */
    data object SecureStorageUnavailable : ConnectionError {
        override val recovery get() = Recovery.STOP
    }
}
