package com.nuvio.tv.ui.components

/** What the launch splash shows at a moment of a cold launch (DR-63). */
internal enum class LaunchPhase { Dismiss, Intro, Loop, StaticCue }

/**
 * DR-63: the play tile settles into the wordmark (intro, once), then the glow loop while loading, and the
 * splash never delays content. Twin of the KMP `LaunchIntroPolicy` (NuvioMobile / NuvioDesktop), same constants.
 * Pure: [LaunchAnimationPlayer] drives the Lottie from [progressAt]; MainActivity shows the splash only while
 * content is not ready.
 */
internal object LaunchIntroPolicy {
    // The shape of res/raw/splash*.json. LaunchSplashResourceTest keeps these equal to the files.
    const val FRAME_RATE = 60
    const val INTRO_FRAMES = 60
    const val LOOP_FRAMES = 96
    const val TOTAL_FRAMES = INTRO_FRAMES + LOOP_FRAMES
    const val INTRO_MILLIS = INTRO_FRAMES * 1000 / FRAME_RATE // 1000
    const val LOOP_MILLIS = LOOP_FRAMES * 1000 / FRAME_RATE // 1600
    const val INTRO_END_PROGRESS = INTRO_FRAMES.toFloat() / TOTAL_FRAMES

    /** The wordmark reveal (the opening scale-up) lasts the file's first 25 frames. */
    const val WORDMARK_REVEAL_PROGRESS = 25f / TOTAL_FRAMES

    /** No intro and no loop when the startup splash is off or system animations are off. */
    fun shouldPlayIntro(splashEnabled: Boolean, animationScale: Float?): Boolean =
        splashEnabled && animationScale != 0f

    /** Content always wins: the splash never outlasts the load, whatever frame it is on. */
    fun phase(introElapsedMillis: Long, contentReady: Boolean, reduceMotion: Boolean): LaunchPhase = when {
        contentReady -> LaunchPhase.Dismiss
        reduceMotion -> LaunchPhase.StaticCue
        introElapsedMillis < INTRO_MILLIS -> LaunchPhase.Intro
        else -> LaunchPhase.Loop
    }

    /** Lottie progress (0..1 over the whole file) [elapsedMillis] after the first frame: intro once, then the loop. */
    fun progressAt(elapsedMillis: Long): Float {
        val frame = elapsedMillis.coerceAtLeast(0L) * FRAME_RATE / 1000f
        val shown = if (frame < INTRO_FRAMES) frame else INTRO_FRAMES + (frame - INTRO_FRAMES) % LOOP_FRAMES
        return shown / TOTAL_FRAMES
    }
}
