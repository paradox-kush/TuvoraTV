package com.nuvio.tv.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DR-63: the launch splash is the play tile settling into the wordmark, then the glow loop, and it
 * never delays content. Twin of the KMP `LaunchIntroPolicyTest` (JUnit argument order here).
 */
class LaunchIntroPolicyTest {

    @Test
    fun `the intro plays by default and not when the splash is off or animations are off`() {
        assertTrue("splash on, normal animation scale", LaunchIntroPolicy.shouldPlayIntro(splashEnabled = true, animationScale = 1f))
        assertTrue("an unknown scale is not 'off'", LaunchIntroPolicy.shouldPlayIntro(splashEnabled = true, animationScale = null))
        assertFalse("animations off", LaunchIntroPolicy.shouldPlayIntro(splashEnabled = true, animationScale = 0f))
        assertFalse("startup splash off", LaunchIntroPolicy.shouldPlayIntro(splashEnabled = false, animationScale = 1f))
    }

    @Test
    fun `content ready dismisses the splash on any frame, mid-intro included`() {
        // Regression for the old hold (MainActivity `showSplash || intro?.playing == true`): Home waited for the intro.
        assertEquals("ready at 0 ms", LaunchPhase.Dismiss, LaunchIntroPolicy.phase(0, contentReady = true, reduceMotion = false))
        assertEquals("ready at 300 ms", LaunchPhase.Dismiss, LaunchIntroPolicy.phase(300, contentReady = true, reduceMotion = false))
        assertEquals("ready at 5000 ms", LaunchPhase.Dismiss, LaunchIntroPolicy.phase(5_000, contentReady = true, reduceMotion = false))
        assertEquals("ready with reduce motion", LaunchPhase.Dismiss, LaunchIntroPolicy.phase(300, contentReady = true, reduceMotion = true))
    }

    @Test
    fun `while loading the intro plays once then loops, or a static cue with reduce motion`() {
        assertEquals("999 ms", LaunchPhase.Intro, LaunchIntroPolicy.phase(999, contentReady = false, reduceMotion = false))
        assertEquals("1000 ms", LaunchPhase.Loop, LaunchIntroPolicy.phase(1_000, contentReady = false, reduceMotion = false))
        assertEquals("a minute", LaunchPhase.Loop, LaunchIntroPolicy.phase(60_000, contentReady = false, reduceMotion = false))
        assertEquals("reduce motion", LaunchPhase.StaticCue, LaunchIntroPolicy.phase(0, contentReady = false, reduceMotion = true))
    }

    @Test
    fun `progress runs the intro once then wraps inside the loop`() {
        val eps = 1e-6f
        assertEquals("first frame", 0f, LaunchIntroPolicy.progressAt(0), eps)
        assertEquals("end of the intro", LaunchIntroPolicy.INTRO_END_PROGRESS, LaunchIntroPolicy.progressAt(1_000), eps)
        assertEquals("the seam: one loop later is the same frame", LaunchIntroPolicy.progressAt(1_000), LaunchIntroPolicy.progressAt(2_600), eps)
        assertEquals("one loop apart", LaunchIntroPolicy.progressAt(1_800), LaunchIntroPolicy.progressAt(3_400), eps)
        for (ms in 0L..20_000L step 7L) {
            val p = LaunchIntroPolicy.progressAt(ms)
            assertTrue("never past the last frame at $ms ms: $p", p < 1f)
            if (ms >= 1_000) assertTrue("never back in the intro at $ms ms: $p", p >= LaunchIntroPolicy.INTRO_END_PROGRESS - eps)
        }
    }

    @Test
    fun `the timing constants match the file shape`() {
        assertEquals("intro", 1_000, LaunchIntroPolicy.INTRO_MILLIS)
        assertEquals("loop", 1_600, LaunchIntroPolicy.LOOP_MILLIS)
        assertEquals("the wordmark reveal is the same 25 frames, as a share of the whole file", 25f / 156f, LaunchIntroPolicy.WORDMARK_REVEAL_PROGRESS, 1e-6f)
    }

    @Test
    fun `the app wires the policy and the intro no longer holds content`() {
        val root = generateSequence(java.io.File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .first { java.io.File(it, "app/src/main").isDirectory }
        fun src(path: String) = java.io.File(root, "app/src/main/java/com/nuvio/tv/$path").readText()
        val activity = src("MainActivity.kt")
        assertFalse("TV's version of the hold is gone", activity.contains("showSplash || intro?.playing == true"))
        assertTrue("the intro gate is the policy's", activity.contains("LaunchIntroPolicy.shouldPlayIntro("))
        val player = src("ui/components/LaunchAnimationPlayer.kt")
        assertTrue("the player loops through the policy", player.contains("LaunchIntroPolicy.progressAt("))
        assertFalse("the loop replaces the spinner", player.contains("drawSpinner"))
        assertTrue("the reveal is a share of the whole file",
            src("ui/components/LaunchAnimation.kt").contains("WORDMARK_REVEAL = LaunchIntroPolicy.WORDMARK_REVEAL_PROGRESS"))
    }
}
