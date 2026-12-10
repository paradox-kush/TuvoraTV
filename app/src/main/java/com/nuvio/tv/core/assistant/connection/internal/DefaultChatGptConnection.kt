package com.nuvio.tv.core.assistant.connection.internal

import com.nuvio.tv.core.assistant.connection.api.AssistantStreamEvent
import com.nuvio.tv.core.assistant.connection.api.AuthCrypto
import com.nuvio.tv.core.assistant.connection.api.ChatGptConnection
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredential
import com.nuvio.tv.core.assistant.connection.api.ChatGptCredentialStore
import com.nuvio.tv.core.assistant.connection.api.ChatGptHandoverRecord
import com.nuvio.tv.core.assistant.connection.api.ChatGptModel
import com.nuvio.tv.core.assistant.connection.api.ConnectionError
import com.nuvio.tv.core.assistant.connection.api.ConnectionResult
import com.nuvio.tv.core.assistant.connection.api.ConnectionStatus
import com.nuvio.tv.core.assistant.connection.api.ConnectMethod
import com.nuvio.tv.core.assistant.connection.api.JwsSignatureVerifier
import com.nuvio.tv.core.assistant.connection.api.ResponsesRequest
import com.nuvio.tv.core.assistant.connection.api.SecureStorageUnavailableException
import com.nuvio.tv.core.assistant.connection.api.SignOutOutcome
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallRecord
import com.nuvio.tv.core.assistant.connection.api.SiwcInstallStore
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow

/** Everything the shared connection needs from the platform. */
internal class ConnectionPlatform(
    val http: HttpClient,
    val credentials: ChatGptCredentialStore,
    val install: SiwcInstallStore,
    val crypto: AuthCrypto,
    val jws: JwsSignatureVerifier,
    val nowEpochSeconds: () -> Long,
)

/**
 * The ChatGPT connection on Android TV: single-flight refresh, the Responses client, sign-out, and taking a record a
 * phone or Desktop signed in for this TV (PAIRING_CONTRACT.md). Hand-ported from the KMP `DefaultChatGptConnection`;
 * a TV never runs the browser sign-in and never hands its own session on, so those two paths are not here.
 */
internal class DefaultChatGptConnection(
    private val platform: ConnectionPlatform,
    stallMillis: Long = ResponsesClient.DEFAULT_STALL_MILLIS,
    private val revokeBackoffMillis: List<Long> = listOf(1_000, 3_000),
    /**
     * Called once each time a record is taken and stored (`assistant_connected`, `AssistantConnectedTelemetry`).
     * Never for a refused record.
     */
    private val onConnected: (ConnectMethod) -> Unit = {},
) : ChatGptConnection {
    private val endpoint = SiwcTokenEndpoint(platform.http)
    private val tokens = SessionTokens(platform.credentials, endpoint, platform.nowEpochSeconds)
    private val responses = ResponsesClient(platform.http, tokens, stallMillis)
    private val idTokens = IdTokenValidator(platform.jws)

    override suspend fun status(): ConnectionStatus = tokens.current()?.let {
        ConnectionStatus.SignedIn(it.email, it.clientId.take(7))
    } ?: ConnectionStatus.SignedOut

    override suspend fun signOut(): SignOutOutcome = tokens.exclusive { current ->
        val refresh = current?.refreshToken
        var revoked = current == null
        if (current != null && refresh != null) {
            val revokeUrl = endpoint.discovery()?.revocationEndpoint ?: Siwc.REVOKE
            for (attempt in 0..revokeBackoffMillis.size) {
                val status = endpoint.revoke(revokeUrl, current.clientId, refresh)
                if (status == 200) { revoked = true; break }
                // Only network errors and 5xx are worth another try (OpenAI's revoke guidance).
                if (status != null && status < 500) break
                revokeBackoffMillis.getOrNull(attempt)?.let { delay(it) }
            }
        }
        tokens.clearLocked()
        SignOutOutcome(revoked)
    }

    override suspend fun listModels(): ConnectionResult<List<ChatGptModel>> = responses.listModels()

    override fun respond(request: ResponsesRequest): Flow<AssistantStreamEvent> = responses.stream(request)

    override suspend fun acceptHandover(record: ChatGptHandoverRecord): ConnectionResult<Unit> {
        val install = installRecord()
        val credential = CredentialHandover.fromRecord(record, install.extAgentHostId)
            ?: return ConnectionResult.Err(ConnectionError.NotSignedIn)
        // PAIRING_CONTRACT 3: the TV re-validates the ID token exactly as a sign-in does and refuses the record if it
        // fails. Discovery or JWKS unreachable fails closed, as on Desktop.
        val oidc = endpoint.discovery() ?: return ConnectionResult.Err(ConnectionError.SignIn.SignatureInvalid("discovery"))
        val keys = endpoint.jwks(oidc.jwksUri)?.takeIf { it.isNotEmpty() }
            ?: return ConnectionResult.Err(ConnectionError.SignIn.SignatureInvalid("jwks"))
        val (facts, idError) = idTokens.validate(
            idToken = record.idToken,
            expectedNonce = null,
            clientId = record.clientId,
            expectedIssuer = oidc.issuer,
            keys = keys,
            nowEpochSeconds = platform.nowEpochSeconds(),
        )
        if (idError != null || facts == null) return ConnectionResult.Err(idError ?: ConnectionError.SignIn.MissingIdToken)
        if (!idTokens.accessTokenAudienceOk(record.accessToken, record.clientId)) {
            return ConnectionResult.Err(ConnectionError.SignIn.AudienceMismatch)
        }
        if (Siwc.PLAN_SCOPE !in record.scopes) return ConnectionResult.Err(ConnectionError.SignIn.PlanScopeMissing)
        return try {
            tokens.install(credential.copy(email = facts.email, subject = facts.subject, issuer = facts.issuer))
            if (install.issuedClientId == null) platform.install.write(install.copy(issuedClientId = record.clientId))
            runCatching { onConnected(ConnectMethod.TvPairing) } // telemetry never breaks a stored connection
            ConnectionResult.Ok(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecureStorageUnavailableException) {
            ConnectionResult.Err(ConnectionError.SecureStorageUnavailable)
        }
    }

    private suspend fun installRecord(): SiwcInstallRecord =
        platform.install.read() ?: SiwcInstallRecord(SiwcAuthorize.newHostId(platform.crypto)).also { platform.install.write(it) }
}

/** Credential record ⇄ hand-over record. The receiver always keeps its OWN host id. */
internal object CredentialHandover {
    fun toRecord(c: ChatGptCredential) = ChatGptHandoverRecord(
        clientId = c.clientId,
        accessToken = c.accessToken,
        refreshToken = c.refreshToken,
        idToken = c.idToken,
        expiresAtEpochSeconds = c.expiresAtEpochSeconds,
        scopes = c.scopes,
        email = c.email,
        subject = c.subject,
        issuer = c.issuer,
    )

    /** Null for a record this build cannot use (unknown version, no refresh token, a dynamic client id). */
    fun fromRecord(r: ChatGptHandoverRecord, receiverHostId: String): ChatGptCredential? {
        if (r.version != 1 || r.refreshToken.isNullOrBlank() || r.clientId.isBlank() || r.clientId == Siwc.DYNAMIC_CLIENT) return null
        return ChatGptCredential(
            clientId = r.clientId,
            extAgentHostId = receiverHostId,
            accessToken = r.accessToken,
            refreshToken = r.refreshToken,
            idToken = r.idToken,
            expiresAtEpochSeconds = r.expiresAtEpochSeconds,
            scopes = r.scopes,
            email = r.email,
            subject = r.subject,
            issuer = r.issuer,
        )
    }
}
