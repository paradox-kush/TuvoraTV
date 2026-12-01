package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.sync.TraktCredentialCleanupService
import com.nuvio.tv.data.local.AuthSessionNoticeDataStore
import com.nuvio.tv.data.local.TraktAuthDataStore
import com.nuvio.tv.data.local.TraktAuthState
import com.nuvio.tv.data.remote.api.TraktApi
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertFalse
import org.junit.Test
import retrofit2.Response

class TraktAuthServiceTest {
    @Test
    fun `refresh token 400 clears credentials and prevents another refresh`() = runTest {
        val traktApi = mockk<TraktApi>()
        val traktAuthDataStore = mockk<TraktAuthDataStore>()
        val authSessionNoticeDataStore = mockk<AuthSessionNoticeDataStore>()
        val cleanup = cleanupService()
        var authState = authenticatedState()

        coEvery { traktAuthDataStore.getCurrentState() } answers { authState }
        coEvery { traktAuthDataStore.clearAuth() } answers { authState = TraktAuthState() }
        coEvery { authSessionNoticeDataStore.markTraktReconnectRequired() } returns Unit
        coEvery { traktApi.refreshToken(any()) } returns Response.error(400, "invalid_grant".toResponseBody())

        val service = newService(traktApi, traktAuthDataStore, authSessionNoticeDataStore, cleanup)

        assertFalse(service.refreshTokenIfNeeded(force = true))
        assertFalse(service.refreshTokenIfNeeded(force = true))

        coVerify(exactly = 1) { traktApi.refreshToken(any()) }
        coVerify(exactly = 1) { authSessionNoticeDataStore.markTraktReconnectRequired() }
        coVerify(exactly = 1) { traktAuthDataStore.clearAuth() }
        // Fork (cb71aec8c): a rejected token also deletes the synced remote credentials, once.
        coVerify(exactly = 1) { cleanup.deleteRemote() }
    }

    @Test
    fun `refresh token server error keeps credentials and allows a later retry`() = runTest {
        val traktApi = mockk<TraktApi>()
        val traktAuthDataStore = mockk<TraktAuthDataStore>()
        val authSessionNoticeDataStore = mockk<AuthSessionNoticeDataStore>()
        val cleanup = cleanupService()
        val authState = authenticatedState()

        coEvery { traktAuthDataStore.getCurrentState() } returns authState
        coEvery { traktApi.refreshToken(any()) } returns Response.error(503, "unavailable".toResponseBody())

        val service = newService(traktApi, traktAuthDataStore, authSessionNoticeDataStore, cleanup)

        assertFalse(service.refreshTokenIfNeeded(force = true))
        assertFalse(service.refreshTokenIfNeeded(force = true))

        coVerify(exactly = 2) { traktApi.refreshToken(any()) }
        coVerify(exactly = 0) { authSessionNoticeDataStore.markTraktReconnectRequired() }
        coVerify(exactly = 0) { traktAuthDataStore.clearAuth() }
        coVerify(exactly = 0) { cleanup.deleteRemote() }
    }

    private fun cleanupService(): TraktCredentialCleanupService =
        mockk<TraktCredentialCleanupService>().also { coEvery { it.deleteRemote() } returns Result.success(Unit) }

    /**
     * Fork adaptation of upstream's test: the constructor gained [TraktCredentialCleanupService], and
     * hasRequiredCredentials() reads BuildConfig.TRAKT_CLIENT_ID, which is blank in unit builds (the key
     * only comes from local.properties), so it is spied to true to reach the refresh path instead of
     * the missing-credentials short-circuit (same approach as TraktPublicListSourceResolverTest).
     */
    private fun newService(
        traktApi: TraktApi,
        traktAuthDataStore: TraktAuthDataStore,
        authSessionNoticeDataStore: AuthSessionNoticeDataStore,
        cleanup: TraktCredentialCleanupService
    ): TraktAuthService = spyk(
        TraktAuthService(
            context = mockk<Context>(relaxed = true),
            traktApi = traktApi,
            traktAuthDataStore = traktAuthDataStore,
            authSessionNoticeDataStore = authSessionNoticeDataStore,
            traktCredentialCleanupService = cleanup
        )
    ).also { every { it.hasRequiredCredentials() } returns true }

    private fun authenticatedState(): TraktAuthState {
        return TraktAuthState(
            accessToken = "access-token",
            refreshToken = "refresh-token",
            tokenType = "bearer",
            createdAt = 1L,
            expiresIn = 3600
        )
    }
}
