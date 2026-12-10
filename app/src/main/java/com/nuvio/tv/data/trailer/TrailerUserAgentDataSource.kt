package com.nuvio.tv.data.trailer

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.contracts.PlaybackTrustHosts
import com.nuvio.tv.core.network.AppUserAgentPolicy

/**
 * Names the app ("Tuvora/<version>") on add-on direct-URL trailer requests. YouTube media and an IPTV / own-source
 * host get nothing and keep exactly what they sent before ([AppUserAgentPolicy.trailerUserAgent]). The header rides on
 * the [DataSpec], so the upstream factory must NOT set its own User-Agent: DefaultHttpDataSource's factory agent would
 * overwrite it, OkHttpDataSource's would add a second.
 */
@UnstableApi
internal class TrailerUserAgentDataSource(private val upstream: DataSource) : DataSource {

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = TrailerUserAgentDataSource(upstream.createDataSource())
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long = upstream.open(withAppUserAgent(dataSpec))

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    companion object {
        fun withAppUserAgent(dataSpec: DataSpec): DataSpec {
            val existing = dataSpec.httpRequestHeaders.entries
                .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            val agent = AppUserAgentPolicy.trailerUserAgent(
                url = dataSpec.uri.toString(),
                existingUserAgent = existing,
                versionName = BuildConfig.VERSION_NAME,
                isPanelHost = PlaybackTrustHosts::isPanelHost,
            ) ?: return dataSpec
            return dataSpec.withAdditionalHeaders(mapOf("User-Agent" to agent))
        }
    }
}
