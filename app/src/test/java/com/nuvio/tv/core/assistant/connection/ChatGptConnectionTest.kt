package com.nuvio.tv.core.assistant.connection

import com.nuvio.tv.core.assistant.connection.api.ChatGptHandoverRecord
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ConnectionStatus
import com.nuvio.tv.core.assistant.connection.api.ConnectMethod
import com.nuvio.tv.core.assistant.connection.api.SignOutOutcome
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallRecord
import com.nuvio.tv.core.assistant.connection.internal.ConnectionPlatform
import com.nuvio.tv.core.assistant.connection.internal.DefaultChatGptConnection
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The TV's ChatGPT connection (hand-ported from the KMP ChatGptConnectionTest). A TV never signs in with a browser,
 * so the sign-in cases are not here; what a TV does is take a record a phone or Desktop signed in for it
 * (PAIRING_CONTRACT 1.5 and 3: re-validate the ID token as a sign-in does, refuse it if that fails), and sign out.
 */
class ChatGptConnectionTest {
    private val now = TestJwt.NOW

    private class Auth {
        val revokeForms = mutableListOf<Map<String, String>>()
        var revokeStatus = HttpStatusCode.OK
        var discoveryUp = true
    }

    private fun engine(auth: Auth) = MockEngine { req ->
        when (req.url.toString()) {
            "https://auth.openai.com/.well-known/openid-configuration" ->
                if (auth.discoveryUp) json(TestJwt.DISCOVERY) else json("", HttpStatusCode.ServiceUnavailable)
            "https://auth.openai.com/jwks" -> json(TestJwt.JWKS)
            "https://auth.openai.com/revoke" -> {
                auth.revokeForms += req.form()
                json("", auth.revokeStatus)
            }
            else -> error("unexpected ${req.url}")
        }
    }

    private fun connection(
        auth: Auth,
        store: MemoryCredentialStore = MemoryCredentialStore(),
        install: MemoryInstallStore = MemoryInstallStore(),
        connected: MutableList<ConnectMethod> = mutableListOf(),
    ) = DefaultChatGptConnection(
        ConnectionPlatform(HttpClient(engine(auth)), store, install, FakeCrypto(), FakeJws) { now },
        revokeBackoffMillis = listOf(1, 1),
        onConnected = { connected += it },
    )

    /** What a signer hands over: its NEW authorization's tokens, an ID token minted for its own attempt's nonce. */
    private fun record(
        idToken: String? = TestJwt.idToken(nonce = "the-signer's-nonce"),
        scopes: List<String> = listOf("openid", "offline_access", "chatgpt.tokens.use.direct"),
    ) = ChatGptHandoverRecord(
        clientId = "oaiapp_test",
        accessToken = "access-1",
        refreshToken = "refresh-1",
        idToken = idToken,
        expiresAtEpochSeconds = now + 3600,
        scopes = scopes,
        issuer = TestJwt.ISSUER,
    )

    @Test
    fun theReceiverStoresTheRecordUnderItsOwnHostId() = runTest {
        val tvStore = MemoryCredentialStore()
        val tvInstall = MemoryInstallStore(SiwcInstallRecord("urn:uuid:tv"))
        val c = connection(Auth(), tvStore, tvInstall)
        assertEquals(ConnectionResult.Ok(Unit), c.acceptHandover(record()))
        assertEquals("the TV keeps its own host id", "urn:uuid:tv", tvStore.value?.extAgentHostId)
        assertEquals("oaiapp_test", tvInstall.value?.issuedClientId)
        assertEquals("the email comes from the verified ID token", "viewer@example.test", tvStore.value?.email)
        assertEquals(ConnectionStatus.SignedIn("viewer@example.test", "oaiapp_"), c.status())
    }

    @Test
    fun aRecordWithoutARefreshTokenIsRefused() = runTest {
        val store = MemoryCredentialStore()
        val unusable = record().copy(refreshToken = null)
        assertEquals(ConnectionResult.Err(ConnectionError.NotSignedIn), connection(Auth(), store).acceptHandover(unusable))
        assertNull("nothing stored", store.value)
    }

    @Test
    fun aForgedIdTokenIsRefusedAndNothingIsStored() = runTest {
        val store = MemoryCredentialStore()
        val forged = TestJwt.make(
            """{"iss":"${TestJwt.ISSUER}","aud":"oaiapp_test","exp":${now + 3600},"sub":"user-1","email":"x@example.test"}""",
            signature = "forged",
        )
        assertEquals(
            ConnectionResult.Err(ConnectionError.SignIn.SignatureInvalid("signature")),
            connection(Auth(), store).acceptHandover(record(idToken = forged)),
        )
        assertNull("nothing stored", store.value)
    }

    @Test
    fun anIdTokenForAnotherClientIsRefused() = runTest {
        val store = MemoryCredentialStore()
        val other = TestJwt.idToken(nonce = "n", aud = "oaiapp_someone_else")
        assertEquals(
            ConnectionResult.Err(ConnectionError.SignIn.AudienceMismatch),
            connection(Auth(), store).acceptHandover(record(idToken = other)),
        )
        assertNull(store.value)
    }

    @Test
    fun aRecordWithoutTheIdTokenIsRefused() = runTest {
        assertEquals(
            ConnectionResult.Err(ConnectionError.SignIn.MissingIdToken),
            connection(Auth()).acceptHandover(record(idToken = null)),
        )
    }

    @Test
    fun aRecordWithoutThePlanScopeCannotUseThePlan() = runTest {
        val store = MemoryCredentialStore()
        assertEquals(
            ConnectionResult.Err(ConnectionError.SignIn.PlanScopeMissing),
            connection(Auth(), store).acceptHandover(record(scopes = listOf("openid"))),
        )
        assertNull(store.value)
    }

    @Test
    fun anUnreachableDiscoveryFailsClosed() = runTest {
        val store = MemoryCredentialStore()
        val auth = Auth().apply { discoveryUp = false }
        assertEquals(
            ConnectionResult.Err(ConnectionError.SignIn.SignatureInvalid("discovery")),
            connection(auth, store).acceptHandover(record()),
        )
        assertNull("never stored unverified", store.value)
    }

    @Test
    fun aStoreThatCannotHoldTheTokensSaysSo() = runTest {
        val store = MemoryCredentialStore(failSaves = true)
        assertEquals(ConnectionResult.Err(ConnectionError.SecureStorageUnavailable), connection(Auth(), store).acceptHandover(record()))
    }

    @Test
    fun signOutRevokesTheRefreshTokenAndDeletesTheSession() = runTest {
        val auth = Auth()
        val store = MemoryCredentialStore(credential())
        val install = MemoryInstallStore(SiwcInstallRecord("urn:uuid:x", "oaiapp_test"))
        assertEquals(SignOutOutcome(revoked = true), connection(auth, store, install).signOut())
        assertEquals(
            mapOf("token" to "refresh-1", "token_type_hint" to "refresh_token", "client_id" to "oaiapp_test"),
            auth.revokeForms.single(),
        )
        assertNull(store.value)
        assertEquals("the client id survives sign-out", "oaiapp_test", install.value?.issuedClientId)
    }

    @Test
    fun signOutRetriesA5xxThenDeletesAnyway() = runTest {
        val auth = Auth().apply { revokeStatus = HttpStatusCode.BadGateway }
        val store = MemoryCredentialStore(credential())
        assertEquals(SignOutOutcome(revoked = false), connection(auth, store).signOut())
        assertEquals(3, auth.revokeForms.size)
        assertNull(store.value)
    }

    @Test
    fun theRecordNeverPrintsItsTokens() {
        assertFalse(record().toString().contains("refresh-1"))
        assertFalse(record().toString().contains("access-1"))
    }

    // assistant_connected (12-10): one report per stored record, none for a refused one.
    @Test
    fun aTakenRecordReportsOneTvPairingConnection() = runTest {
        val connected = mutableListOf<ConnectMethod>()
        assertEquals(ConnectionResult.Ok(Unit), connection(Auth(), connected = connected).acceptHandover(record()))
        assertEquals("one tv_pairing connection", listOf(ConnectMethod.TvPairing), connected)
    }

    @Test
    fun aRefusedOrUnstorableRecordReportsNothing() = runTest {
        val connected = mutableListOf<ConnectMethod>()
        connection(Auth(), connected = connected).acceptHandover(record(scopes = listOf("openid")))
        connection(Auth(), connected = connected).acceptHandover(record(idToken = null))
        connection(Auth(), MemoryCredentialStore(failSaves = true), connected = connected).acceptHandover(record())
        assertEquals("nothing was stored, so nothing is reported", emptyList<ConnectMethod>(), connected)
    }

    @Test
    fun aReporterThatThrowsNeverBreaksTheConnection() = runTest {
        val c = DefaultChatGptConnection(
            ConnectionPlatform(HttpClient(engine(Auth())), MemoryCredentialStore(), MemoryInstallStore(), FakeCrypto(), FakeJws) { now },
            onConnected = { error("telemetry down") },
        )
        assertEquals(ConnectionResult.Ok(Unit), c.acceptHandover(record()))
    }
}
