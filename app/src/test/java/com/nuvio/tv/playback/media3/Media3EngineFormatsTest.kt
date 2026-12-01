package com.nuvio.tv.playback.media3

import android.app.Application
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import java.io.ByteArrayOutputStream
import java.io.EOFException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/**
 * Opens two tiny fixtures through the media3 AARs in app/libs (DefaultExtractorsFactory, as the
 * player's progressive path does). Both need the Tuvora engine's ports of halibiram/media
 * nuvio-mobile-exo-engine: stock media3 1.11.0 throws "ContentCompAlgo 0 not supported" on the MKV
 * and has no extractor that sniffs the 192-byte BDAV M2TS. Fixtures come from
 * paradox-kush/media tuvora/fixtures/gen_app_format_fixtures.py (see resources/media3-engine).
 * TV plays MKV through its own app-source extractor (core/player/dvmkv); this test pins the AAR.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class Media3EngineFormatsTest {

    @Test
    fun zlibCompressedMatroskaSubtitlesAreDecompressed() {
        val output = extract("zlib_subtitle.mkv")
        assertTrue("tracks ended", output.ended)
        val subtitle = output.tracks.values.firstOrNull { it.format?.sampleMimeType == MimeTypes.APPLICATION_SUBRIP }
        assertNotNull("a SubRip track", subtitle)
        assertEquals("subtitle samples", 1, subtitle!!.samples)
        val text = subtitle.data.toByteArray().decodeToString()
        assertTrue("decompressed cue text in the sample, got: $text", text.contains("Tuvora zlib cue"))
    }

    @Test
    fun bdav192ByteM2tsExposesTrueHdAndPgs() {
        val output = extract("bdav_192.m2ts")
        assertTrue("tracks ended", output.ended)
        val mimes = output.tracks.values.mapNotNull { it.format?.sampleMimeType }
        val trueHd = output.tracks.values.firstOrNull { it.format?.sampleMimeType == MimeTypes.AUDIO_TRUEHD }
        assertNotNull("a TrueHD track, got $mimes", trueHd)
        assertEquals("TrueHD access units", 1, trueHd!!.samples)
        assertTrue("a PGS track, got $mimes", mimes.contains(MimeTypes.APPLICATION_PGS))
    }

    private fun extract(name: String): CapturedOutput {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/media3-engine/$name")) { "missing fixture $name" }
            .use { it.readBytes() }
        @Suppress("DEPRECATION")
        val factory = DefaultExtractorsFactory().experimentalSetTextTrackTranscodingEnabled(false)
        val extractor = factory.createExtractors()
            .firstOrNull { runCatching { it.sniff(input(bytes, 0L)) }.getOrDefault(false) }
            ?: run { fail("no media3 extractor recognises $name"); error("unreachable") }
        val output = CapturedOutput()
        extractor.init(output)
        var input = input(bytes, 0L)
        val position = PositionHolder()
        try {
            while (true) {
                when (extractor.read(input, position)) {
                    Extractor.RESULT_END_OF_INPUT -> break
                    Extractor.RESULT_SEEK -> input = input(bytes, position.position)
                }
            }
        } finally {
            extractor.release()
        }
        return output
    }

    private fun input(bytes: ByteArray, position: Long): ExtractorInput {
        val source = ByteArrayDataSource(bytes)
        source.open(DataSpec.Builder().setUri(Uri.parse("tuvora://fixture")).setPosition(position).build())
        return DefaultExtractorInput(source, position, bytes.size.toLong())
    }

    private class CapturedTrack : TrackOutput {
        var format: Format? = null
        var samples = 0
        val data = ByteArrayOutputStream()

        override fun format(format: Format) {
            this.format = format
        }

        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
            val buffer = ByteArray(length)
            val read = input.read(buffer, 0, length)
            if (read == C.RESULT_END_OF_INPUT) {
                if (allowEndOfInput) return C.RESULT_END_OF_INPUT
                throw EOFException()
            }
            data.write(buffer, 0, read)
            return read
        }

        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
            val buffer = ByteArray(length)
            data.readBytes(buffer, 0, length)
            this.data.write(buffer)
        }

        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
            samples++
        }
    }

    private class CapturedOutput : ExtractorOutput {
        val tracks = linkedMapOf<Int, CapturedTrack>()
        var ended = false
        var seekMap: SeekMap? = null

        override fun track(id: Int, type: Int): TrackOutput = tracks.getOrPut(id) { CapturedTrack() }

        override fun endTracks() {
            ended = true
        }

        override fun seekMap(seekMap: SeekMap) {
            this.seekMap = seekMap
        }
    }
}
