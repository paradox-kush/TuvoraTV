package com.nuvio.tv.core.recordings.internal

import okhttp3.OkHttpClient

/**
 * Which HTTP client a recording uses. Pure: the playlist lookup and the DoH client builder are passed in
 * (the app wires `PlaylistDnsResolver` + `PlaylistDns.clientFor`, the same pair playback uses).
 * A recording whose playlist is gone, unknown, or on System DNS keeps [base] unchanged.
 */
internal object RecordingClientPolicy {
    fun pick(
        sourceId: String?,
        base: OkHttpClient,
        providerFor: (String) -> String?,
        dohClientFor: (base: OkHttpClient, provider: String?) -> OkHttpClient,
    ): OkHttpClient {
        val provider = sourceId?.let(providerFor) ?: return base
        return dohClientFor(base, provider)
    }
}
