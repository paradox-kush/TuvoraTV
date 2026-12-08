package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.internal.ErrorBody
import com.nuvio.tv.core.assistant.connection.internal.ErrorClassifier
import com.nuvio.tv.core.assistant.connection.internal.RefreshFailure
import org.junit.Test
import org.junit.Assert.assertEquals

class ErrorClassifierTest {
    private fun http(status: Int, body: String) = ErrorClassifier.classifyHttp(status, ErrorClassifier.parseBody(body))
    private fun api(code: String, param: String? = null) =
        """{"error":{"message":"m","type":"t","code":"$code","param":${param?.let { "\"$it\"" } ?: "null"}}}"""

    @Test
    fun everyDocumentedSubscriptionSharingCodeHasItsOwnClass() {
        assertEquals(ConnectionError.NotEligible, http(403, api("subscription_sharing_user_not_eligible")))
        assertEquals(ConnectionError.UsageLimitReached, http(429, api("subscription_sharing_usage_limit_exceeded")))
        assertEquals(ConnectionError.PlanUnavailable("subscription_sharing_usage_unavailable"), http(503, api("subscription_sharing_usage_unavailable")))
        assertEquals(ConnectionError.PlanUnavailable("subscription_sharing_user_unavailable"), http(503, api("subscription_sharing_user_unavailable")))
        assertEquals(ConnectionError.UnsupportedCapability("tools[1]"), http(400, api("subscription_sharing_unsupported_capability", "tools[1]")))
        assertEquals(ConnectionError.RouteNotSupported, http(403, api("subscription_sharing_route_not_supported")))
        assertEquals(ConnectionError.SignInExpired("subscription_sharing_invalid_user"), http(401, api("subscription_sharing_invalid_user")))
        assertEquals(ConnectionError.ClientMisconfigured("chatpass_v2_scope_not_authorized"), http(403, api("chatpass_v2_scope_not_authorized")))
        assertEquals(ConnectionError.ClientMisconfigured("chatpass_v2_invalid_authorization_context"), http(403, api("chatpass_v2_invalid_authorization_context")))
    }

    @Test
    fun recoveriesFollowTheErrorsAndRecoveryPage() {
        assertEquals("not eligible: explain, never loop through OAuth", ConnectionError.Recovery.STOP, ConnectionError.NotEligible.recovery)
        assertEquals("usage limit: pause, link to usage settings", ConnectionError.Recovery.STOP, ConnectionError.UsageLimitReached.recovery)
        assertEquals(ConnectionError.Recovery.RETRY_WITH_BACKOFF, ConnectionError.PlanUnavailable(null).recovery)
        assertEquals(ConnectionError.Recovery.CHANGE_REQUEST, ConnectionError.UnsupportedCapability("x").recovery)
        assertEquals(ConnectionError.Recovery.SIGN_IN_AGAIN, ConnectionError.SignInExpired(null).recovery)
    }

    @Test
    fun statusesWithoutAKnownCodeFallBackByStatus() {
        assertEquals(ConnectionError.SignInExpired(null), http(401, """{"detail":"Unauthorized"}"""))
        assertEquals("detail is diagnostic text, never a code", ConnectionError.Forbidden(null), http(403, """{"detail":"region"}"""))
        assertEquals(ConnectionError.RateLimited("rate_limit_exceeded"), http(429, api("rate_limit_exceeded")))
        assertEquals(ConnectionError.PlanUnavailable(null), http(503, ""))
        assertEquals(ConnectionError.ServerError(502), http(502, "<html>bad gateway</html>"))
        assertEquals(ConnectionError.BadRequest(400, "invalid_value", "model"), http(400, api("invalid_value", "model")))
    }

    @Test
    fun streamedErrorsUseTheSameCodes() {
        assertEquals(ConnectionError.UsageLimitReached, ErrorClassifier.classifyStreamError("subscription_sharing_usage_limit_exceeded", null))
        assertEquals(ConnectionError.ResponseFailed("server_error"), ErrorClassifier.classifyStreamError("server_error", null))
        assertEquals(ConnectionError.ResponseFailed(null), ErrorClassifier.classifyStreamError(null, null))
    }

    @Test
    fun refreshTerminalCodesEndTheSessionAndTransientOnesKeepIt() {
        for (code in listOf("invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused")) {
            assertEquals(code, RefreshFailure.Terminal(ConnectionError.SignInExpired(code)), ErrorClassifier.classifyRefresh(400, ErrorBody(code, null)))
        }
        assertEquals(RefreshFailure.Terminal(ConnectionError.ClientMisconfigured("invalid_client")), ErrorClassifier.classifyRefresh(401, ErrorBody("invalid_client", null)))
        assertEquals(RefreshFailure.Transient(ConnectionError.ServerError(503)), ErrorClassifier.classifyRefresh(503, ErrorBody(null, null)))
        assertEquals(RefreshFailure.Transient(ConnectionError.Network), ErrorClassifier.classifyRefresh(null, ErrorBody(null, null)))
    }

    @Test
    fun oauthStyleBodiesAreRead() {
        assertEquals(ErrorBody("invalid_grant", null), ErrorClassifier.parseBody("""{"error":"invalid_grant","error_description":"x"}"""))
        assertEquals(ErrorBody(null, null), ErrorClassifier.parseBody("not json"))
    }
}
