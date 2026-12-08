package com.nuvio.tv.core.assistant

import com.nuvio.tv.core.assistant.api.FailureAction
import com.nuvio.tv.core.assistant.api.FailureCopy
import com.nuvio.tv.core.assistant.api.RetryRule
import com.nuvio.tv.core.assistant.internal.AssistantErrorPolicy
import com.nuvio.tv.core.assistant.internal.ErrorDecision
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import kotlin.test.assertIs
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

class AssistantErrorPolicyTest {
    private fun shown(status: Int, code: String?): ErrorDecision.Show =
        assertIs<ErrorDecision.Show>(AssistantErrorPolicy.onModelError(status, code))

    @Test
    fun `not eligible is E1 with plans and disconnect and no retry`() {
        val d = shown(403, "subscription_sharing_user_not_eligible")
        assertEquals("E1", FailureCopy.E1_NOT_ELIGIBLE, d.failure.copy)
        assertEquals("actions", listOf(FailureAction.SEE_PLANS, FailureAction.DISCONNECT), d.failure.actions)
        assertEquals("no retry loop", RetryRule.Never, d.failure.retry)
        assertFalse("keeps the session", d.clearCredentials)
    }

    @Test
    fun `usage limit is E2 with manage usage and no invented reset time`() {
        val d = shown(429, "subscription_sharing_usage_limit_exceeded")
        assertEquals("E2", FailureCopy.E2_USAGE_LIMIT, d.failure.copy)
        assertTrue("manage usage", FailureAction.MANAGE_USAGE in d.failure.actions)
        assertNull("OpenAI documents no reset field", d.failure.resetAtMs)
    }

    @Test
    fun `usage or user unavailable is E3 with 2 s and 8 s backoff`() {
        for (code in listOf("subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable")) {
            val d = shown(503, code)
            assertEquals(code, FailureCopy.E3_UNAVAILABLE, d.failure.copy)
            assertEquals(code, RetryRule.Backoff(listOf(2_000L, 8_000L)), d.failure.retry)
            assertFalse("credentials preserved", d.clearCredentials)
        }
    }

    @Test
    fun `invalid user refreshes once before asking to sign in again`() {
        assertEquals("refresh first", ErrorDecision.RefreshThenRetry, AssistantErrorPolicy.onModelError(401, "subscription_sharing_invalid_user"))
        val again = assertIs<ErrorDecision.Show>(AssistantErrorPolicy.onModelError(401, "subscription_sharing_invalid_user", refreshedAlready = true))
        assertEquals("E4 after a refresh did not help", FailureCopy.E4_SIGNED_OUT, again.failure.copy)
        assertFalse("not a confirmed revocation", again.clearCredentials)
        assertEquals("pre-stream 401 too", ErrorDecision.RefreshThenRetry, AssistantErrorPolicy.onModelError(401, null))
    }

    @Test
    fun `a terminal refresh error clears tokens and a temporary one does not`() {
        for (code in listOf("invalid_grant", "refresh_token_reused", "refresh_token_expired", "token_expired")) {
            val d = assertIs<ErrorDecision.Show>(AssistantErrorPolicy.onRefreshError(code))
            assertEquals(code, FailureCopy.E4_SIGNED_OUT, d.failure.copy)
            assertTrue(code, d.clearCredentials)
        }
        val temporary = assertIs<ErrorDecision.Show>(AssistantErrorPolicy.onRefreshError(null))
        assertFalse("network hiccup keeps credentials", temporary.clearCredentials)
        assertEquals("temporary", FailureCopy.E3_UNAVAILABLE, temporary.failure.copy)
    }

    @Test
    fun `web search refused retries once without it and other capability errors are not retried`() {
        assertEquals(
            "§3.2", ErrorDecision.RetryWithoutWebSearch, AssistantErrorPolicy.onModelError(400, "subscription_sharing_unsupported_capability", param = "tools[1].web_search", webSearchRequested = true))
        val other = assertIs<ErrorDecision.Show>(AssistantErrorPolicy.onModelError(400, "subscription_sharing_unsupported_capability", param = "model"))
        assertEquals("same body never re-sent", RetryRule.Never, other.failure.retry)
        assertEquals("route", FailureCopy.X1_REQUEST_REFUSED, shown(403, "subscription_sharing_route_not_supported").failure.copy)
        assertEquals("chatpass", FailureCopy.X1_REQUEST_REFUSED, shown(403, "chatpass_v2_scope_not_authorized").failure.copy)
    }

    @Test
    fun `statuses without a code still end in a card`() {
        assertEquals("5xx", FailureCopy.E3_UNAVAILABLE, shown(502, null).failure.copy)
        assertEquals("429", FailureCopy.E2_USAGE_LIMIT, shown(429, null).failure.copy)
        assertEquals("pre-stream policy block", FailureCopy.X1_REQUEST_REFUSED, shown(403, null).failure.copy)
    }

    @Test
    fun `tuvora tool codes map to T1 to T7 and an unknown code is never empty`() {
        val t1 = AssistantErrorPolicy.onToolError("rate_limited", retryAfterSeconds = 30)
        assertEquals("T1", FailureCopy.T1_RATE_LIMITED, t1.copy)
        assertEquals("countdown", 30, t1.retryAfterSeconds)
        assertEquals("T2", FailureCopy.T2_TUVORA_DOWN, AssistantErrorPolicy.onToolError("busy_try_again").copy)
        assertEquals("T3", FailureCopy.T3_PROVIDER_UNREACHABLE, AssistantErrorPolicy.onToolError("addon_unreachable").copy)
        assertEquals("T4", FailureCopy.T4_PROVIDER_REFUSED, AssistantErrorPolicy.onToolError("provider_blocked").copy)
        assertEquals("T5", FailureCopy.T5_NOT_EDITABLE, AssistantErrorPolicy.onToolError("collections_not_editable").copy)
        assertEquals("T6", FailureCopy.T6_TOO_MUCH, AssistantErrorPolicy.onToolError("group_limit").copy)
        assertEquals("T7", FailureCopy.T7_NOT_IN_REGION, AssistantErrorPolicy.onToolError("service_unavailable_in_region").copy)
        val unknown = AssistantErrorPolicy.onToolError("something_new")
        assertEquals("unknown is a failure card", FailureCopy.T2_TUVORA_DOWN, unknown.copy)
        assertEquals("with Retry", listOf(FailureAction.RETRY), unknown.actions)
    }
}
