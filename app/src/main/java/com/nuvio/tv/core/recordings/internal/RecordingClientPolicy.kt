package com.nuvio.tv.core.recordings.internal

import okhttp3.OkHttpClient

/**
 * Which HTTP client a recording uses. Pure: the playlist lookup and the DoH client builder are passed in
 * (the app wires `PlaylistDnsResolver` + `PlaylistDns.clientFor`, the same pair playback uses).
 * A recording whose playlist is gone, unknown, or on System DNS keeps [base] unchanged.
 */
internal object RecordingClientPolicy {
    /**
     * [providerFor] is the in-memory lookup playback uses; it is empty for a moment after a cold start, which is
     * exactly when a recording alarm starts the app. So an unknown playlist is read once from storage
     * ([loadProviderFor]) before falling back to the base client, or a DoH-only provider would fail to record.
     */
    suspend fun pick(
        sourceId: String?,
        base: OkHttpClient,
        providerFor: (String) -> String?,
        loadProviderFor: suspend (String) -> String? = { null },
        dohClientFor: (base: OkHttpClient, provider: String?) -> OkHttpClient,
    ): OkHttpClient {
        val id = sourceId ?: return base
        val provider = providerFor(id) ?: loadProviderFor(id) ?: return base
        return dohClientFor(base, provider)
    }
}
