package com.nuvio.tv.playback.media3

import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.TextureView
import androidx.media3.exoplayer.ExoPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Who answers the view's surface callbacks for one player (B289).
 *
 * `setVideoSurfaceView` / `setVideoTextureView` make ExoPlayer register its own listener on the view, and Android
 * calls that listener on the MAIN thread. For a player whose application looper is main that is correct. A
 * multiview tile's player lives on a thread of its own (B271), so Compose removing the tile's view called
 * `ExoPlayerImpl.ComponentListener.surfaceDestroyed` on main, which reached `ListenerSet.verifyCurrentThread`
 * and threw (PostHog: AFTMM 1.24.0). Such a player is never handed the view; the host keeps the callbacks and
 * forwards each surface change to the player's own thread.
 */
internal enum class SurfaceBinding { MEDIA3_OWNS_CALLBACKS, MARSHAL_TO_PLAYER_THREAD }

internal object SurfaceBindingPolicy {
    fun forPlayer(playerLooperIsMain: Boolean): SurfaceBinding =
        if (playerLooperIsMain) SurfaceBinding.MEDIA3_OWNS_CALLBACKS else SurfaceBinding.MARSHAL_TO_PLAYER_THREAD

    fun forPlayer(player: ExoPlayer): SurfaceBinding =
        forPlayer(player.applicationLooper === Looper.getMainLooper())
}

/**
 * Hands surfaces to a player that lives on another thread. Every player call runs on [playerThread].
 *
 * Android's contract for `surfaceDestroyed` / `onSurfaceTextureDestroyed` is that the surface is no longer used
 * once the callback returns, so [surfaceGone] waits for the player's thread to acknowledge the clear, as Media3
 * itself blocks its application thread on a main-looper player. The wait is bounded by [detachTimeoutMs]: a
 * player thread stuck in a slow codec release must not freeze the UI (the release clears the output anyway).
 * After [close] nothing is forwarded, so an abandoned player is never called again.
 */
internal class PlayerThreadSurfaceBridge(
    private val player: ExoPlayer,
    private val playerThread: Executor,
    private val isPlayerThread: () -> Boolean,
    private val detachTimeoutMs: Long = DETACH_TIMEOUT_MS,
) {
    @Volatile private var closed = false

    fun surfaceAvailable(surface: Surface) {
        if (closed) return
        onPlayerThread { if (!closed) player.setVideoSurface(surface) }
    }

    /** Returns true when the player acknowledged (or was already detached) within the bound. */
    fun surfaceGone(surface: Surface): Boolean {
        if (closed) return true
        if (isPlayerThread()) {
            runCatching { player.clearVideoSurface(surface) }
            return true
        }
        val done = CountDownLatch(1)
        val posted = runCatching {
            playerThread.execute {
                try {
                    if (!closed) player.clearVideoSurface(surface)
                } finally {
                    done.countDown()
                }
            }
        }.isSuccess
        if (!posted) return true // the thread has quit: the player is released and owns no surface
        return done.await(detachTimeoutMs, TimeUnit.MILLISECONDS)
    }

    /** Stops forwarding. Idempotent. */
    fun close() {
        closed = true
    }

    private fun onPlayerThread(block: () -> Unit) {
        if (isPlayerThread()) {
            runCatching(block)
        } else {
            runCatching { playerThread.execute { runCatching(block) } }
        }
    }

    companion object {
        /** Media3's own `DEFAULT_DETACH_SURFACE_TIMEOUT_MS` is 2000; a little more for the thread hop. */
        const val DETACH_TIMEOUT_MS = 2_500L

        fun forPlayer(player: ExoPlayer): PlayerThreadSurfaceBridge {
            val looper = player.applicationLooper
            val handler = Handler(looper)
            return PlayerThreadSurfaceBridge(
                player = player,
                playerThread = { block -> check(handler.post(block)) { "player thread has quit" } },
                isPlayerThread = { Looper.myLooper() === looper },
            )
        }
    }
}

/** The host-owned SurfaceHolder callback for an off-main player. Removed again on detach. */
internal class MarshalledSurfaceHolderBinding(
    private val holder: SurfaceHolder,
    private val bridge: PlayerThreadSurfaceBridge,
) : SurfaceHolder.Callback {
    @Volatile private var bound = false

    /** Registers first, then forwards a surface that already exists, so a creation in between is not missed. */
    fun bind() {
        if (bound) return
        bound = true
        holder.addCallback(this)
        holder.surface?.takeIf { it.isValid }?.let(bridge::surfaceAvailable)
    }

    fun unbind() {
        if (!bound) return
        bound = false
        bridge.close()
        holder.removeCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        if (bound) bridge.surfaceAvailable(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        if (bound) bridge.surfaceGone(holder.surface)
    }
}

/**
 * TextureView twin: a TextureView has one listener, so this wraps the one already installed (the surface
 * coordinator's availability listener) instead of replacing it, and puts it back on [unbind].
 */
internal class MarshalledTextureViewBinding(
    private val view: TextureView,
    private val bridge: PlayerThreadSurfaceBridge,
) : TextureView.SurfaceTextureListener {
    private var previous: TextureView.SurfaceTextureListener? = null
    // Main writes it from the listener; the player thread clears it on unbind. Swapped atomically, never locked:
    // main may be waiting on the player thread inside onSurfaceTextureDestroyed.
    private val ownedSurface = AtomicReference<Surface?>(null)
    @Volatile private var bound = false

    fun bind() {
        if (bound) return
        bound = true
        previous = view.surfaceTextureListener
        view.surfaceTextureListener = this
        view.surfaceTexture?.let(::available)
    }

    fun unbind() {
        if (!bound) return
        bound = false
        bridge.close()
        if (view.surfaceTextureListener === this) view.surfaceTextureListener = previous
        ownedSurface.getAndSet(null)?.release()
    }

    private fun available(texture: SurfaceTexture) {
        val surface = Surface(texture)
        ownedSurface.getAndSet(surface)?.release()
        bridge.surfaceAvailable(surface)
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        if (bound) available(surface)
        previous?.onSurfaceTextureAvailable(surface, width, height)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        previous?.onSurfaceTextureSizeChanged(surface, width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        ownedSurface.getAndSet(null)?.let { owned ->
            bridge.surfaceGone(owned)
            owned.release()
        }
        return previous?.onSurfaceTextureDestroyed(surface) ?: true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        previous?.onSurfaceTextureUpdated(surface)
    }
}
