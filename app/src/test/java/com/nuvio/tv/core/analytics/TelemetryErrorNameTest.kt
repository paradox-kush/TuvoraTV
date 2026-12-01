package com.nuvio.tv.core.analytics

import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import com.nuvio.tv.core.iptv.EpgTableMissingListingsException
import com.nuvio.tv.core.iptv.EpgTableTruncatedException
import com.nuvio.tv.core.iptv.HttpStatusException
import com.nuvio.tv.core.iptv.IptvLoadTimeoutException
import com.nuvio.tv.core.iptv.LoadSurface
import com.nuvio.tv.core.iptv.XtreamParseException
import io.mockk.mockk
import java.net.SocketTimeoutException
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TelemetryErrorNameTest {
    // Stand-ins for R8-renamed app classes: TV shipped error_type=h3 / o3 / y0 for guide_history.
    private class h3(message: String) : IllegalStateException(message)
    private class o3(message: String) : java.io.IOException(message)

    @Test
    fun `a renamed class reports its platform ancestor, never the minified name`() {
        assertEquals("IllegalStateException", TelemetryErrorName.of(h3("panel said no")))
        assertEquals("IOException", TelemetryErrorName.of(o3("reset")))
    }

    @Test
    fun `an HTTP status failure reports http_status`() {
        assertEquals("http_403", TelemetryErrorName.of(HttpStatusException(403, "HTTP 403: Forbidden")))
        assertEquals("http_456", TelemetryErrorName.of(HttpStatusException(456, "HTTP 456")))
    }

    @Test
    fun `an HTTP status wrapped as a cause still reports http_status`() {
        assertEquals("http_503", TelemetryErrorName.of(RuntimeException("wrapped", HttpStatusException(503, "m"))))
    }

    @Test
    fun `a status outside the HTTP range stays in the closed vocabulary`() {
        assertEquals("http_other", TelemetryErrorName.of(HttpStatusException(0, "m")))
    }

    @Test
    fun `the EPG table failures report their own fixed names`() {
        assertEquals("EpgTableMissingListingsException", TelemetryErrorName.of(EpgTableMissingListingsException()))
        assertEquals(
            "EpgTableTruncatedException",
            TelemetryErrorName.of(EpgTableTruncatedException(java.io.EOFException("End of input"))),
        )
    }

    @Test
    fun `app types are named by a fixed string, not their runtime class name`() {
        assertEquals("IptvLoadTimeoutException", TelemetryErrorName.of(IptvLoadTimeoutException(LoadSurface.GUIDE_HISTORY, 20_000)))
        assertEquals("XtreamParseException", TelemetryErrorName.of(XtreamParseException()))
    }

    @Test
    fun `platform types keep their own names and null is none`() {
        assertEquals("SocketTimeoutException", TelemetryErrorName.of(SocketTimeoutException("timeout")))
        assertEquals("none", TelemetryErrorName.of(null))
    }

    @Test
    fun `a renamed bundled-library class reports its platform ancestor`() {
        // R8 keeps okhttp3./kotlinx. packages but shortens the class: `okhttp3.y3` must not read `y3`.
        assertEquals("IOException", TelemetryErrorName.of(okhttp3.y3("reset")))
        assertEquals("IllegalStateException", TelemetryErrorName.of(kotlinx.coroutines.u7("x")))
    }

    @Test
    fun `a media3 HTTP rejection reports http_status even as a cause`() {
        val dataSpec = DataSpec(mockk<Uri>(relaxed = true))
        val rejected = HttpDataSource.InvalidResponseCodeException(404, "Not Found", null, emptyMap(), dataSpec, ByteArray(0))
        assertEquals("http_404", TelemetryErrorName.of(rejected))
        assertEquals(
            "http_404",
            TelemetryErrorName.of(PlaybackException("load", rejected, PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)),
        )
    }

    @Test
    fun `serialization and playback failures keep a fixed name`() {
        assertEquals("SerializationException", TelemetryErrorName.of(SerializationException("bad json")))
        assertEquals(
            "PlaybackException",
            TelemetryErrorName.of(PlaybackException("x", null, PlaybackException.ERROR_CODE_DECODING_FAILED)),
        )
    }

    @Test
    fun `never contains message text`() {
        val out = TelemetryErrorName.of(h3("http://user:pass@panel.example"))
        assertFalse("no credential or host", out.contains("pass") || out.contains("panel"))
    }
}
