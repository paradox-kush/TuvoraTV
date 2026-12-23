package com.nuvio.tv.playback

import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Sentry TUVORA-ANDROID-TV-24: FFmpeg's ARMv5TE TrueHD filter (`ff_mlp_filter_channel_arm`) runs off its
 * buffers when a damaged block leaves the block size at 0, killing 32-bit devices. The shipped 32-bit
 * decoder must be the build without it (NuvioTV ffmpeg-decoder-downmix/rebuild-armeabi-v7a.sh). Upstream
 * fixed its own AAR in ceb66b369, but a merge that keeps ours - or an engine rebuild from an old input -
 * silently brings the crash back.
 */
class FfmpegDecoderLibraryTest {
    private fun aar(): File {
        val root = generateSequence(File(System.getProperty("user.dir")!!).absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").exists() }
        return listOf("app/libs", "composeApp/libs").map { File(root, "$it/lib-decoder-ffmpeg-release.aar") }
            .first { it.isFile }
    }

    private fun library(abi: String): String = ZipFile(aar()).use { zip ->
        val entry = zip.getEntry("jni/$abi/libffmpegJNI.so")
        assertNotNull(entry)
        String(zip.getInputStream(entry!!).use { it.readBytes() }, Charsets.ISO_8859_1)
    }

    @Test
    fun the32BitDecoderHasNoArmv5teTrueHdCode() {
        val so = library("armeabi-v7a")
        assertFalse(so.contains("ff_mlp_filter_channel_arm"))
        assertFalse(so.contains("ff_mlp_rematrix_channel_arm"))
    }

    @Test
    fun everyAbiStillDecodesTrueHdAndEncodesAc3() {
        for (abi in listOf("armeabi-v7a", "arm64-v8a")) {
            val so = library(abi)
            assertTrue(so.contains("ff_truehd_decoder"))
            assertTrue(so.contains("ff_ac3_encoder"))
        }
    }
}
