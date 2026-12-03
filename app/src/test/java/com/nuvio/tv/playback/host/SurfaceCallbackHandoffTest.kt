package com.nuvio.tv.playback.host

import android.os.Looper
import android.view.SurfaceView
import android.widget.FrameLayout
import com.nuvio.tv.playback.core.PlaybackCommand
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.core.PlaybackSnapshot
import com.nuvio.tv.playback.core.SurfaceMode
import com.nuvio.tv.playback.ui.PlaybackSessionController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/**
 * Regression (Fire TV Stick 4K, Android 7.1.2, TV 1.22–1.26.1): Android 6/7 SurfaceView runs its
 * SurfaceHolder callbacks inside updateWindow and then calls mSession.finishDrawing; a view removed
 * during the callback has a null mSession and the app dies with a NullPointerException. Our work
 * must therefore never run inside the callback — it is handed to the next main-looper turn.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class SurfaceCallbackHandoffTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `a surface wait resumes after the surfaceCreated callback returns, not inside it`() {
        val view = SurfaceView(RuntimeEnvironment.getApplication())
        var resumed = false
        scope.launch {
            awaitAndroidSurfaceValidity(view, 5_000L)
            resumed = true
        }
        idleMain()
        assertFalse(resumed)

        val holder = shadowOf(view).fakeSurfaceHolder
        holder.callbacks.toList().forEach { it.surfaceCreated(holder) }
        assertFalse("the surface wait resumed inside SurfaceView's own callback", resumed)

        idleMain()
        assertTrue("the surface wait never resumed", resumed)
    }

    @Test
    fun `a lost surface is reported after the surfaceDestroyed callback returns, not inside it`() {
        val commands = mutableListOf<PlaybackCommand>()
        val owner = FrameLayout(RuntimeEnvironment.getApplication())
        val coordinator = CleanLiveSurfaceCoordinator(
            owner = owner,
            callbackScope = scope,
            constructibleModes = setOf(SurfaceMode.SURFACE_VIEW),
            secureMedia3SurfaceViewSupported = false,
            awaitSurfaceValidity = { _, _ -> true },
        )
        var acquired: PlaybackResult<*>? = null
        scope.launch {
            coordinator.bindController(
                PlaybackSessionController(
                    snapshot = MutableStateFlow(PlaybackSnapshot()),
                    dispatchCommand = commands::add,
                    releaseSession = {},
                ),
            )
            coordinator.startHosting()
            acquired = coordinator.media3SurfaceHost.acquire(SurfaceMode.SURFACE_VIEW, secure = false)
        }
        idleMain()
        assertTrue(acquired is PlaybackResult.Success)
        assertEquals(listOf(PlaybackCommand.SurfaceAvailable), commands)

        val view = owner.getChildAt(0) as SurfaceView
        val holder = shadowOf(view).fakeSurfaceHolder
        holder.callbacks.toList().forEach { it.surfaceDestroyed(holder) }
        assertEquals(
            "the controller reacted inside SurfaceView's own callback",
            listOf(PlaybackCommand.SurfaceAvailable),
            commands,
        )

        idleMain()
        assertEquals(listOf(PlaybackCommand.SurfaceAvailable, PlaybackCommand.SurfaceUnavailable), commands)
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()
}
