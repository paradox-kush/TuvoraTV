package com.nuvio.tv.core.network

import io.ktor.client.plugins.api.createClientPlugin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * "This TV was signed out from another device" (Settings › Account › Signed-in devices, any platform).
 * TV twin of NuvioMobile core/network/SessionRevocation.kt.
 *
 * The backend (nuvio-backend 20261210180000_signed_in_devices.sql) deletes the revoked auth session, so the next
 * token refresh fails, and denylists it so the access token this TV still holds is refused on its very next Data
 * API request: HTTP 401 with header `X-Tuvora-Session: revoked` (body code `session_revoked`, message containing
 * "invalid session"). The decision is pure so it tests without Ktor.
 */
object SessionRevocationPolicy {
    const val HEADER = "X-Tuvora-Session"
    const val REVOKED = "revoked"

    /** True only for the backend's explicit revocation answer: a bare 401 (expired JWT, edge) is not one. */
    fun isRevoked(statusCode: Int, headerValue: String?): Boolean =
        statusCode == 401 && headerValue?.trim().equals(REVOKED, ignoreCase = true)
}

/** The HTTP layer tells AuthManager that the server revoked this session; AuthManager ends it as a lost session. */
object SessionRevocationSignal {
    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<Unit> = _events.asSharedFlow()

    fun raise() {
        _events.tryEmit(Unit)
    }
}

/** Watches every Supabase response (PostgREST, functions) for the revocation answer. Reads headers only. */
internal val SessionRevocationPlugin = createClientPlugin("TuvoraSessionRevocation") {
    onResponse { response ->
        if (SessionRevocationPolicy.isRevoked(response.status.value, response.headers[SessionRevocationPolicy.HEADER])) {
            SessionRevocationSignal.raise()
        }
    }
}
