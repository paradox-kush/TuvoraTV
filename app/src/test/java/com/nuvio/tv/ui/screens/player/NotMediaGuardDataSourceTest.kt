package com.nuvio.tv.ui.screens.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

/** 12-18: a VOD answer that is a page, not media, ends the open at once; media and playlists pass unchanged. */
class NotMediaGuardDataSourceTest {

    private val movieUrl = "https://cdn.example/movie.mp4"

    private fun uriOf(url: String): Uri = mockk(relaxed = true) {
        every { this@mockk.toString() } returns url
    }

    private class FakeSource(
        private val contentType: String?,
        private val body: ByteArray,
        private val chunk: Int = 7,
    ) : DataSource {
        var opens = 0
        var closes = 0
        var bytesServed = 0
        private var pos = 0

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            opens++
            pos = 0
            return body.size.toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (pos >= body.size) return C.RESULT_END_OF_INPUT
            val n = minOf(length, chunk, body.size - pos)
            System.arraycopy(body, pos, buffer, offset, n)
            pos += n
            bytesServed += n
            return n
        }

        override fun getUri(): Uri? = null

        override fun getResponseHeaders(): Map<String, List<String>> =
            contentType?.let { mapOf("Content-Type" to listOf(it)) } ?: emptyMap()

        override fun close() {
            closes++
        }
    }

    private fun spec(url: String = movieUrl) = DataSpec(uriOf(url))

    private fun readAll(source: DataSource): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(5)
        while (true) {
            val n = source.read(buf, 0, buf.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun assertNotMedia(fake: FakeSource, expectedType: String, expectedBody: String) {
        val guard = NotMediaGuardDataSource(fake, movieUrl)
        try {
            guard.open(spec())
            fail("a page answer must end the open")
        } catch (e: NotMediaResponseException) {
            assertEquals("content type class", expectedType, e.contentTypeClass)
            assertEquals("body class", expectedBody, e.bodyClass)
        }
        assertEquals("the upstream is closed, not left open", 1, fake.closes)
    }

    @Test
    fun `the reported answer - html label with an empty body - fails the open at once`() {
        assertNotMedia(FakeSource("text/html; charset=UTF-8", ByteArray(0)), "html", "empty")
    }

    @Test
    fun `an html error page fails the open`() {
        assertNotMedia(FakeSource("text/html", "<!DOCTYPE html><html>Link expired</html>".toByteArray()), "html", "html")
    }

    @Test
    fun `a json refusal fails the open`() {
        assertNotMedia(FakeSource("application/json", "{\"error\":\"not cached\"}".toByteArray()), "other", "json")
    }

    @Test
    fun `a video mislabelled as html plays and its bytes reach the reader unchanged`() {
        val video = ByteArray(300) { (it * 31 + 7).toByte() }.also {
            val box = byteArrayOf(0, 0, 0, 0x20) + "ftypisom".toByteArray(Charsets.ISO_8859_1)
            box.copyInto(it)
        }
        val fake = FakeSource("text/html", video)
        val guard = NotMediaGuardDataSource(fake, movieUrl)
        assertEquals("open length", video.size.toLong(), guard.open(spec()))
        assertArrayEquals("every byte, in order, once", video, readAll(guard))
        assertEquals("upstream read exactly once through", video.size, fake.bytesServed)
    }

    @Test
    fun `an hls playlist under a text label passes unchanged`() {
        val playlist = "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:10,\nseg1.ts\n".toByteArray()
        val guard = NotMediaGuardDataSource(FakeSource("text/plain", playlist), movieUrl)
        guard.open(spec())
        assertArrayEquals("playlist bytes", playlist, readAll(guard))
    }

    @Test
    fun `a media label is not read ahead`() {
        val fake = FakeSource("video/mp4", "<html>".toByteArray())
        val guard = NotMediaGuardDataSource(fake, movieUrl)
        guard.open(spec())
        assertEquals("nothing peeked under a video label", 0, fake.bytesServed)
        val octet = FakeSource("application/octet-stream", ByteArray(0))
        NotMediaGuardDataSource(octet, movieUrl).open(spec())
        assertEquals("nothing peeked under octet-stream", 0, octet.bytesServed)
    }

    @Test
    fun `a sidecar url through the same chain is never judged`() {
        val fake = FakeSource("text/html", "<html>".toByteArray())
        val guard = NotMediaGuardDataSource(fake, movieUrl)
        guard.open(spec("https://subs.example/en.srt"))
        assertFalse("not the movie url: no read-ahead", fake.bytesServed > 0)
        assertEquals("not closed", 0, fake.closes)
    }

    @Test
    fun `a reopen after close starts clean`() {
        val text = "1\n00:00:01,000 --> 00:00:02,000\nhi\n".toByteArray()
        val guard = NotMediaGuardDataSource(FakeSource("text/plain", text), movieUrl)
        guard.open(spec())
        guard.close()
        guard.open(spec())
        assertTrue("second open serves from the start", readAll(guard).contentEquals(text))
    }
}
