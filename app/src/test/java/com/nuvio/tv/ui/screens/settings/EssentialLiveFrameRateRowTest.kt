package com.nuvio.tv.ui.screens.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B316 follow-up (lab run 20261203T175055Z): "Live TV: Match frame rate" repairs a blank screen on
 * Android 11 boxes, but it lived only on the Advanced Playback page. The lab (and every viewer who
 * picked Essential at onboarding) could not reach it. Essential's Playback page must offer the
 * same row, opening the same picker and writing the same setting.
 */
class EssentialLiveFrameRateRowTest {
    private val essential = source("EssentialPlaybackSettingsContent.kt")
    private val flat = essential.filterNot(Char::isWhitespace)

    @Test
    fun `essential playback offers the live frame rate row`() {
        assertTrue(
            "Essential Playback has no Live TV: Match frame rate row",
            flat.contains("title=stringResource(R.string.playback_live_afr_mode)"),
        )
        assertTrue("the row shows the current choice", flat.contains("liveFrameRateLabel(it.liveFrameRateMode)"))
    }

    @Test
    fun `the row opens the shared picker and writes the shared setting`() {
        assertEquals("one picker, shared with Advanced", 1, Regex("""LiveFrameRateDialog\(""").findAll(essential).count())
        assertTrue(flat.contains("viewModel.setLiveFrameRateMode("))
    }

    private fun source(name: String): String {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory }
            ?: error("Cannot locate NuvioTV project root")
        return File(root, "app/src/main/java/com/nuvio/tv/ui/screens/settings/$name").readText()
    }
}
