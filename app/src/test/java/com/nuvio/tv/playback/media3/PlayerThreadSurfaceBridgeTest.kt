package com.nuvio.tv.playback.media3

import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import android.view.SurfaceView
import android.view.TextureView
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.core.SurfaceMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * B289 (PostHog, AFTMM 1.24.0): `IllegalStateException` from `ListenerSet.verifyCurrentThread` in
 * `ExoPlayerImpl.ComponentListener.surfaceDestroyed`, reached from `AndroidComposeView.removeAndroidView`. A
 * multiview tile's ExoPlayer has its own application looper (B271) but was given the SurfaceView itself, so
 * Android delivered the surface callbacks to Media3 on main. Such a player must never be handed the view.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlayerThreadSurfaceBridgeTest {
    private val tileThread = HandlerThread("tile-player-test").apply { start() }
    private val playerExecutor = Executors.newSingleThreadExecutor { Thread(it, "fake-player-thread") }

    @After
    fun tearDown() {
        tileThread.quitSafely()
        playerExecutor.shutdownNow()
    }

    private fun tilePlayer() = mockk<ExoPlayer>(relaxed = true).also {
        every { it.applicationLooper } returns tileThread.looper
        every { it.clearVideoSurfaceWithResult() } returns true
    }

    @Test
    fun `a tile player on its own looper is never handed the SurfaceView`() = runTest {
        val view = SurfaceView(RuntimeEnvironment.getApplication())
        val lease = lease(surfaceView = view, mode = SurfaceMode.SURFACE_VIEW)
        val player = tilePlayer()

        lease.attach(player)

        verify(exactly = 0) { player.setVideoSurfaceView(any()) }
        verify(exactly = 0) { player.setVideoSurfaceHolder(any()) }
    }

    @Test
    fun `a tile player on its own looper is never handed the TextureView and the host listener survives`() = runTest {
        val view = TextureView(RuntimeEnvironment.getApplication())
        val hostListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureSizeChanged(s: android.graphics.SurfaceTexture, w: Int, h: Int) = Unit
            override fun onSurfaceTextureDestroyed(s: android.graphics.SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(s: android.graphics.SurfaceTexture) = Unit
        }
        view.surfaceTextureListener = hostListener
        val lease = lease(textureView = view, mode = SurfaceMode.TEXTURE_VIEW)
        val player = tilePlayer()

        lease.attach(player)
        verify(exactly = 0) { player.setVideoTextureView(any()) }

        assertTrue(lease.detach(player))
        assertSame("detach must restore the coordinator's own listener", hostListener, view.surfaceTextureListener)
    }

    @Test
    fun `the fullscreen player on main keeps Media3's own SurfaceView binding`() = runTest {
        val view = SurfaceView(RuntimeEnvironment.getApplication())
        val lease = lease(surfaceView = view, mode = SurfaceMode.SURFACE_VIEW)
        val player = mockk<ExoPlayer>(relaxed = true).also {
            every { it.applicationLooper } returns Looper.getMainLooper()
        }

        lease.attach(player)

        verify(exactly = 1) { player.setVideoSurfaceView(view) }
    }

    @Test
    fun `binding policy hands callbacks to Media3 only for a main-looper player`() {
        assertEquals(SurfaceBinding.MEDIA3_OWNS_CALLBACKS, SurfaceBindingPolicy.forPlayer(playerLooperIsMain = true))
        assertEquals(SurfaceBinding.MARSHAL_TO_PLAYER_THREAD, SurfaceBindingPolicy.forPlayer(playerLooperIsMain = false))
    }

    @Test
    fun `surface destroyed on main clears the surface on the player thread and waits for it`() {
        val calledOn = AtomicReference<String?>(null)
        val player = mockk<ExoPlayer>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        every { player.clearVideoSurface(surface) } answers {
            Thread.sleep(50) // the renderer acknowledging the detach
            calledOn.set(Thread.currentThread().name)
        }
        val bridge = bridge(player)

        val acknowledged = bridge.surfaceGone(surface)

        assertTrue(acknowledged)
        assertEquals("the clear must have finished before surfaceDestroyed returns", "fake-player-thread", calledOn.get())
    }

    @Test
    fun `surface available is forwarded to the player thread, never called on the caller`() {
        val calledOn = CountDownLatch(1)
        val threadName = AtomicReference<String?>(null)
        val player = mockk<ExoPlayer>(relaxed = true)
        val surface = mockk<Surface>(relaxed = true)
        every { player.setVideoSurface(surface) } answers {
            threadName.set(Thread.currentThread().name)
            calledOn.countDown()
        }

        bridge(player).surfaceAvailable(surface)

        assertTrue(calledOn.await(2, TimeUnit.SECONDS))
        assertEquals("fake-player-thread", threadName.get())
    }

    @Test
    fun `a stuck player thread cannot freeze main past the detach bound`() {
        val stuck = CountDownLatch(1)
        playerExecutor.execute { stuck.await(5, TimeUnit.SECONDS) } // e.g. a slow Amlogic codec release
        val player = mockk<ExoPlayer>(relaxed = true)
        val bridge = bridge(player, detachTimeoutMs = 100)

        val startedAt = System.nanoTime()
        val acknowledged = bridge.surfaceGone(mockk(relaxed = true))
        val waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        stuck.countDown()

        assertFalse(acknowledged)
        assertTrue("main waited ${waitedMs}ms", waitedMs < 1_000)
    }

    @Test
    fun `a closed bridge never calls the abandoned player again`() {
        val player = mockk<ExoPlayer>(relaxed = true)
        val bridge = bridge(player)
        bridge.close()

        bridge.surfaceAvailable(mockk(relaxed = true))
        assertTrue(bridge.surfaceGone(mockk(relaxed = true)))
        playerExecutor.submit {}.get(2, TimeUnit.SECONDS)

        verify(exactly = 0) { player.setVideoSurface(any()) }
        verify(exactly = 0) { player.clearVideoSurface(any()) }
    }

    private fun bridge(player: ExoPlayer, detachTimeoutMs: Long = 2_000) = PlayerThreadSurfaceBridge(
        player = player,
        playerThread = playerExecutor,
        isPlayerThread = { Thread.currentThread().name == "fake-player-thread" },
        detachTimeoutMs = detachTimeoutMs,
    )

    private suspend fun lease(
        surfaceView: SurfaceView? = null,
        textureView: TextureView? = null,
        mode: SurfaceMode,
    ): Media3SurfaceLease {
        val host = ViewMedia3SurfaceHost(
            surfaceView = { surfaceView },
            textureView = { textureView },
            viewDispatcher = Dispatchers.Unconfined,
        )
        return when (val result = host.acquire(mode, secure = false)) {
            is PlaybackResult.Success -> result.value
            is PlaybackResult.Failure -> throw AssertionError(result.failure.code)
        }
    }
}
