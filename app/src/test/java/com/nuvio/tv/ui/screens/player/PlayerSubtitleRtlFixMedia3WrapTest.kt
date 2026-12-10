package com.nuvio.tv.ui.screens.player

import java.text.Bidi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Fork: we ship Media3 1.11, whose SubtitlePainter runs every RTL cue through BidiUtils.wrapText
 * (added in 1.9). Our RLE+RLM...PDF lines go through it on screen, so check the composition: the
 * text the painter draws must display in the same visual order as our line on its own.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlayerSubtitleRtlFixMedia3WrapTest {

    private val lines = listOf(
        "- נחן מדברים עברית",
        "- نحن نتحدث بالعربية",
        "הוא אמר: \"שלום\" ב-2024.",
        "قال 42 مرة!",
        "Hello שלום world",
    )

    private fun media3Wrap(text: CharSequence): CharSequence {
        val bidiUtils = Class.forName("androidx.media3.ui.BidiUtils")
        val wrap = bidiUtils.getDeclaredMethod("wrapText", CharSequence::class.java)
        wrap.isAccessible = true
        return wrap.invoke(null, text) as CharSequence
    }

    /** Visible characters in display order, bidi controls dropped (they draw nothing). */
    private fun visualOrder(text: String): String {
        val bidi = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        val runs = (0 until bidi.runCount).map { bidi.getRunStart(it) to bidi.getRunLevel(it) }
        val levels = ByteArray(runs.size) { runs[it].second.toByte() }
        val order = arrayOfNulls<Any>(runs.size).also { arr -> runs.indices.forEach { arr[it] = it } }
        Bidi.reorderVisually(levels, 0, order, 0, runs.size)
        val out = StringBuilder()
        for (o in order) {
            val i = o as Int
            val run = text.substring(bidi.getRunStart(i), bidi.getRunLimit(i))
            out.append(if (bidi.getRunLevel(i) % 2 == 1) run.reversed() else run)
        }
        return out.filterNot { Character.getType(it) == Character.FORMAT.toInt() }.toString()
    }

    @Test
    fun media3WrapOnlyAddsMarksOutsideOurEmbedding() {
        for (line in lines) {
            val fixed = PlayerSubtitleRtlFix.fixLine(line).toString()
            val painted = media3Wrap(fixed).toString()
            assertTrue("1.11 wrap must keep our line intact: $line", painted.contains(fixed))
            assertTrue(
                "1.11 wrap may only add marks around our line: $line",
                painted.replace(fixed, "").all { it == '‎' || it == '‏' },
            )
        }
    }

    @Test
    fun media3WrapKeepsTheDisplayOrderOfOurLine() {
        for (line in lines) {
            val fixed = PlayerSubtitleRtlFix.fixLine(line).toString()
            val painted = media3Wrap(fixed).toString()
            assertEquals("display order changed for: $line", visualOrder(fixed), visualOrder(painted))
        }
    }
}
