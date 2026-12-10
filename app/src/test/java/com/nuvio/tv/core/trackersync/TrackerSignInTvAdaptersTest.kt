package com.nuvio.tv.core.trackersync

import com.nuvio.tv.data.local.TraktAuthState
import com.nuvio.tv.ui.screens.settings.TrackerKeepRowPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TV-only glue: Trakt's stored auth -> the neutral sign-in, and the keep row's table (twin of TvTrackerSignIns.row). */
class TrackerSignInTvAdaptersTest {

    @Test
    fun `a signed-in trakt store maps to a sign-in with its refresh token and lifetime`() {
        val signIn = TraktAuthState(
            accessToken = "acc",
            refreshToken = "ref",
            createdAt = 100L,
            expiresIn = 604_800,
            username = "viewer",
            userSlug = "viewer-slug"
        ).toTrackerSignIn()

        assertEquals("access", "acc", signIn?.accessToken)
        assertEquals("refresh", "ref", signIn?.refreshToken)
        assertEquals("issued", 100L, signIn?.issuedAtEpochSec)
        assertEquals("lifetime", 604_800L, signIn?.expiresInSec)
        assertEquals("user id is the slug", "viewer-slug", signIn?.userId)
    }

    @Test
    fun `a half-written trakt store is not a sign-in`() {
        assertNull("no refresh token", TraktAuthState(accessToken = "acc").toTrackerSignIn())
        assertNull("empty", TraktAuthState().toTrackerSignIn())
    }

    @Test
    fun `the sign-in never prints its tokens`() {
        val text = TrackerSignIn("secret-access", "secret-refresh", 1L, 2L).toString()
        assertFalse("access token redacted", text.contains("secret-access"))
        assertFalse("refresh token redacted", text.contains("secret-refresh"))
    }

    @Test
    fun `the switch takes a press only when the setting is known and nothing is saving`() {
        val ready = TrackerKeepView(accountSignedIn = true, status = TrackerKeepStatus.Ready(enabled = true))
        assertTrue("ready", TrackerKeepRowPolicy.switchEnabled(ready))
        assertTrue("shows on", TrackerKeepRowPolicy.checked(ready))
        assertFalse("saving", TrackerKeepRowPolicy.switchEnabled(ready.copy(saving = true)))
        assertFalse("loading", TrackerKeepRowPolicy.switchEnabled(ready.copy(status = TrackerKeepStatus.Loading)))
        assertFalse("no account", TrackerKeepRowPolicy.switchEnabled(ready.copy(accountSignedIn = false)))
    }

    @Test
    fun `a failure is never shown as off and offers retry`() {
        val failed = TrackerKeepView(accountSignedIn = true, status = TrackerKeepStatus.Failed(whileSaving = false))
        assertFalse("not shown as on", TrackerKeepRowPolicy.checked(failed))
        assertFalse("switch locked", TrackerKeepRowPolicy.switchEnabled(failed))
        assertTrue("retry offered", TrackerKeepRowPolicy.showRetry(failed))
        assertEquals(
            "says what happened",
            "Couldn't check this setting. Check your connection and retry.",
            TrackerSignInCopy.description(failed)
        )
        assertFalse("no account: no retry", TrackerKeepRowPolicy.showRetry(failed.copy(accountSignedIn = false)))
        assertEquals(
            "no account: says why",
            "Sign in to your Tuvora account to use this.",
            TrackerSignInCopy.description(failed.copy(accountSignedIn = false))
        )
    }
}
