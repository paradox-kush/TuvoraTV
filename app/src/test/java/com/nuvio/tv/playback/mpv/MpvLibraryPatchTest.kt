package com.nuvio.tv.playback.mpv

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sentry TUVORA-ANDROID-TV-R: stock mpv-android-lib 0.2.2 aborts the app when hevc_mediacodec opens an
 * HEVC live stream whose VPS/SPS/PPS are only in-band (FFmpeg bytestream.h:141 assert). The app must
 * ship the rebuilt AAR (native/mpv-ffmpeg) whose libavcodec skips the empty extradata; its log line is
 * the marker. A plain bump back to the Maven artifact silently brings the crash back.
 */
class MpvLibraryPatchTest {
    private val marker = "No extradata, expecting VPS/SPS/PPS in-band"

    private fun aar(): File {
        val rel = "libs/mpv-android-lib-0.2.2-tuvora1.aar"
        val cwd = File(System.getProperty("user.dir"))
        val found = listOf(File(cwd, rel), File(cwd, "app/$rel")).firstOrNull { it.isFile }
        assertNotNull("patched mpv-android-lib AAR not found from ${cwd.absolutePath}", found)
        return found!!
    }

    @Test
    fun everyShippedAbiCarriesThePatchedLibavcodec() {
        ZipFile(aar()).use { zip ->
            for (abi in listOf("arm64-v8a", "armeabi-v7a")) {
                val entry = zip.getEntry("jni/$abi/libavcodec.so")
                assertNotNull("$abi libavcodec.so missing", entry)
                val bytes = zip.getInputStream(entry).use { it.readBytes() }
                assertTrue("$abi libavcodec.so is not the patched build", String(bytes, Charsets.ISO_8859_1).contains(marker))
            }
        }
    }
}
