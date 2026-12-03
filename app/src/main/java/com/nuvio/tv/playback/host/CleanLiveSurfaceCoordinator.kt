package com.nuvio.tv.playback.host

import com.nuvio.tv.core.picture.AspectMode
import com.nuvio.tv.core.picture.VideoZoom
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.nuvio.tv.playback.core.FailureCode
import com.nuvio.tv.playback.core.FailureDomain
import com.nuvio.tv.playback.core.FailurePhase
import com.nuvio.tv.playback.core.LiveFreezeFramePolicy
import com.nuvio.tv.playback.core.LiveVideoFitPolicy
import com.nuvio.tv.playback.core.PlaybackFailure
import com.nuvio.tv.playback.core.PlaybackResult
import com.nuvio.tv.playback.core.Retryability
import com.nuvio.tv.playback.core.SurfaceAttachmentBudget
import com.nuvio.tv.playback.core.SurfaceCapabilities
import com.nuvio.tv.playback.core.SurfaceMode
import com.nuvio.tv.playback.media3.Media3SurfaceHost
import com.nuvio.tv.playback.media3.Media3SurfaceLease
import com.nuvio.tv.playback.media3.ViewMedia3SurfaceHost
import com.nuvio.tv.playback.media3.PlayerViewPresentation
import com.nuvio.tv.playback.mpv.MpvSurfaceHost
import com.nuvio.tv.playback.mpv.MpvSurfaceLease
import com.nuvio.tv.playback.ui.PlaybackSessionController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Owns the one raw Android surface child used by a clean live-playback host.
 *
 * Construction deliberately precedes session composition. The host passes [media3SurfaceHost],
 * [mpvSurfaceHost], and [capabilities] into composition, binds the resulting controller exactly
 * once, then awaits [startHosting] before tune/zap. Engines remain the only attach/detach authority.
 */
internal class CleanLiveSurfaceCoordinator(
    private val owner: FrameLayout,
    private val callbackScope: CoroutineScope,
    constructibleModes: Set<SurfaceMode>,
    secureMedia3SurfaceViewSupported: Boolean,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val surfaceWaitTimeoutMs: Long = SurfaceAttachmentBudget.WAIT_MS,
    /** Runs work handed out of a framework surface callback; see [SurfaceCallbackHandoff]. */
    private val postFromSurfaceCallback: (Runnable) -> Unit = SurfaceCallbackHandoff::post,
    private val awaitSurfaceValidity: suspend (View, Long) -> Boolean = { view, timeoutMs ->
        awaitAndroidSurfaceValidity(view, timeoutMs, postFromSurfaceCallback)
    },
    private val mpvSurfaceFactory: (View) -> Surface? = ::androidMpvSurface,
    private val frameCapturer: SurfaceFrameCapturer = PixelCopyFrameCapturer,
    /** Opt-in comparison path; production rollout follows native transition validation. */
    private val media3PlayerViewEnabled: Boolean = false,
) {
    init {
        require(owner.childCount == 0) { "Clean playback surface owner must start empty" }
        require(constructibleModes.isNotEmpty()) { "At least one surface mode must be constructible" }
        require(!secureMedia3SurfaceViewSupported || SurfaceMode.SURFACE_VIEW in constructibleModes) {
            "Secure Media3 output requires a constructible SurfaceView"
        }
        require(surfaceWaitTimeoutMs > 0) { "Surface wait timeout must be positive" }
    }

    private val modes = constructibleModes.toSet()
    private val ownershipMutex = Mutex()
    private val notificationMutex = Mutex()
    private val bindingLock = Any()
    @Volatile private var controller: PlaybackSessionController? = null
    @Volatile private var currentToken: Long? = null
    @Volatile private var controlledRemovalToken: Long? = null
    private var current: SurfaceSlot? = null
    private var nextToken = 1L
    private var hosting = false
    private var disposed = false
    private var reportedAvailable = false
    /** Last known display aspect; survives zaps so a new surface keeps the previous shape. */
    private var videoAspect: Float? = null
    private var freezeView: ImageView? = null
    private var frozenFrame: Bitmap? = null
    private var spareFrame: Bitmap? = null
    private var shownFrame: Bitmap? = null
    private var frozenScaleX = 1f
    private var frozenScaleY = 1f
    private var frozenTranslationX = 0f
    private var frozenTranslationY = 0f
    /** F28: the viewer's picture (aspect + manual zoom); survives zaps like the display aspect. */
    private var pictureMode: AspectMode = AspectMode.ORIGINAL
    private var pictureZoom: VideoZoom = VideoZoom.IDENTITY
    private var capturing = false

    init {
        owner.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                current?.let(::applyGeometry)
            }
        }
    }

    val capabilities: SurfaceCapabilities = SurfaceCapabilities(
        surfaceViewSupported = SurfaceMode.SURFACE_VIEW in modes,
        textureViewSupported = SurfaceMode.TEXTURE_VIEW in modes,
        nativeEmbedSupported = SurfaceMode.NATIVE_EMBED in modes,
        secureSurfaceSupported = secureMedia3SurfaceViewSupported && SurfaceMode.SURFACE_VIEW in modes,
        secureNativeEmbedSupported = false,
        gpuRenderingSupported = SurfaceMode.GPU_RENDER in modes,
        secureGpuRenderingSupported = false,
    )

    val media3SurfaceHost: Media3SurfaceHost = Media3SurfaceHost { mode, secure ->
        acquireMedia3(mode, secure)
    }

    val mpvSurfaceHost: MpvSurfaceHost = object : MpvSurfaceHost {
        override suspend fun acquire(mode: SurfaceMode, secure: Boolean): PlaybackResult<MpvSurfaceLease> =
            acquireMpv(mode, secure)
    }

    fun bindController(value: PlaybackSessionController): Boolean = synchronized(bindingLock) {
        if (controller != null || hosting || disposed) return@synchronized false
        controller = value
        true
    }

    suspend fun startHosting(): Boolean {
        if (controller == null) return false
        val started = withContext(mainDispatcher) {
            ownershipMutex.withLock {
                if (disposed) false else {
                    hosting = true
                    true
                }
            }
        }
        if (started) notifyAvailability(available = true, token = null)
        return started
    }

    suspend fun stopHosting(): Boolean {
        val stopped = withContext(mainDispatcher) {
            ownershipMutex.withLock {
                if (!hosting) false else {
                    hosting = false
                    true
                }
            }
        }
        if (stopped) notifyAvailability(available = false, token = null)
        return stopped
    }

    /** Must be called only after the session's affirmative release barrier has completed. */
    suspend fun disposeAfterSessionRelease(): Boolean = withContext(mainDispatcher) {
        ownershipMutex.withLock {
            val slot = current
            if (slot != null && !slot.released) return@withLock false
            slot?.let(::removeControlled)
            freezeView?.let(owner::removeView)
            freezeView = null
            frozenFrame = null
            spareFrame = null
            shownFrame = null
            hosting = false
            disposed = true
            true
        }
    }

    private suspend fun acquireMedia3(
        mode: SurfaceMode,
        secure: Boolean,
    ) = withContext(mainDispatcher) {
        ownershipMutex.withLock {
            if (!canAcquire(mode) || mode !in MEDIA3_MODES) return@withLock failure()
            if (secure && (mode != SurfaceMode.SURFACE_VIEW || !capabilities.secureSurfaceSupported)) {
                return@withLock failure()
            }
            cleanupReleasedSlot()
            if (current != null) return@withLock failure()
            val slot = installValidSlot {
                when (mode) {
                    SurfaceMode.SURFACE_VIEW -> if (media3PlayerViewEnabled) createPlayerViewSlot(secure) else createSurfaceViewSlot(mode, secure)
                    SurfaceMode.TEXTURE_VIEW -> createTextureViewSlot(mode)
                    else -> error("validated Media3 mode")
                }
            } ?: return@withLock surfaceHostFailure()
            // A release barrier can cancel an in-flight acquisition at any suspension point
            // (the surface-validity wait especially). An installed slot that never reached a
            // lease has no owner able to release it later, so any non-success exit — failure,
            // cancellation, or unexpected throw — must remove it here or the coordinator stays
            // occupied for the rest of the process and every later tune fails SURFACE_LOST.
            var leased = false
            try {
                val host = slot.presentation?.host(mainDispatcher) { markMedia3Released(slot) } ?: ViewMedia3SurfaceHost(
                    surfaceView = { slot.view as? SurfaceView },
                    textureView = { slot.view as? TextureView },
                    viewDispatcher = mainDispatcher,
                    onReleasedView = { releasedView ->
                        if (releasedView === slot.view) markMedia3Released(slot)
                    },
                )
                val result = host.acquire(mode, secure)
                leased = result is PlaybackResult.Success
                when (result) {
                    is PlaybackResult.Failure -> result
                    is PlaybackResult.Success -> PlaybackResult.Success(
                        object : Media3SurfaceLease by result.value {
                            override suspend fun freezeForTransition(interruption: LiveFreezeFramePolicy.Interruption) =
                                captureForTransition(slot, interruption, secure)
                        },
                    )
                }
            } finally {
                if (!leased) {
                    slot.released = true
                    removeControlled(slot)
                }
            }
        }
    }

    private suspend fun acquireMpv(
        mode: SurfaceMode,
        secure: Boolean,
    ): PlaybackResult<MpvSurfaceLease> = withContext(mainDispatcher) {
        ownershipMutex.withLock {
            if (secure || !canAcquire(mode) || mode !in MPV_MODES) return@withLock failure()
            cleanupReleasedSlot()
            if (current != null) return@withLock failure()
            val slot = installValidSlot {
                when (mode) {
                    // Direct mediacodec embedding targets a SurfaceView native window.
                    SurfaceMode.NATIVE_EMBED -> createSurfaceViewSlot(mode, secure = false)
                    // libmpv GPU output owns a Surface wrapping a TextureView SurfaceTexture.
                    SurfaceMode.GPU_RENDER -> createTextureViewSlot(mode)
                    else -> error("validated libmpv mode")
                }
            } ?: return@withLock surfaceHostFailure()
            // Same cancellation-safety contract as the Media3 path: an installed slot that never
            // became a lease must never survive this call.
            var leased = false
            try {
                val surface = mpvSurfaceFactory(slot.view)
                if (slot.view is TextureView) slot.ownedSurface = surface
                if (surface == null || !surface.isValid) return@withLock failure()
                leased = true
                PlaybackResult.Success(CoordinatorMpvLease(slot, surface))
            } finally {
                if (!leased) {
                    slot.released = true
                    removeControlled(slot)
                }
            }
        }
    }

    /**
     * Shapes the decoder-scaled surface to [displayAspect] (null = unknown, keep the last shape).
     * View scaling only: no relayout, no surfaceChanged, no mpv call on the main thread.
     */
    suspend fun applyVideoAspect(displayAspect: Float?) = withContext(mainDispatcher) {
        if (displayAspect == null) return@withContext
        videoAspect = displayAspect
        current?.let(::applyGeometry)
    }

    /** F28: the viewer's aspect mode and manual zoom, on top of the fit. View transform only. */
    suspend fun applyPicture(mode: AspectMode, zoom: VideoZoom) = withContext(mainDispatcher) {
        pictureMode = mode
        pictureZoom = zoom
        current?.let(::applyGeometry)
        Unit
    }

    /**
     * Copies the outgoing picture into the freeze frame (downscaled) at an interruption boundary.
     * A failed copy keeps the previous frame; moving playback must never call this on a timer.
     */
    suspend fun captureFrame() = withContext(mainDispatcher) {
        val slot = current ?: return@withContext
        val view = slot.view
        // A surface added this frame may not be laid out yet; it is MATCH_PARENT of the owner.
        val viewWidth = view.width.takeIf { it > 0 } ?: owner.width
        val viewHeight = view.height.takeIf { it > 0 } ?: owner.height
        if (slot.released || capturing || viewWidth <= 0 || viewHeight <= 0) return@withContext
        val width = minOf(viewWidth, MAX_FREEZE_FRAME_WIDTH)
        val height = (viewHeight.toLong() * width / viewWidth).toInt().coerceAtLeast(1)
        val target = spareFrame?.takeIf { it.width == width && it.height == height }
            ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val scaleX = view.scaleX
        val scaleY = view.scaleY
        val translationX = view.translationX
        val translationY = view.translationY
        capturing = true
        val copied: Boolean = try {
            suspendCancellableCoroutine<Boolean> { continuation ->
                frameCapturer.capture(view, target) { success ->
                    capturing = false
                    if (continuation.isActive) continuation.resume(success)
                }
            }
        } catch (failure: Exception) {
            // Cancellation does not cancel PixelCopy: its callback still owns this bitmap.
            if (failure !is kotlinx.coroutines.CancellationException) capturing = false
            throw failure
        }
        if (copied) {
            spareFrame = frozenFrame
            frozenFrame = target
            frozenScaleX = scaleX
            frozenScaleY = scaleY
            frozenTranslationX = translationX
            frozenTranslationY = translationY
        } else {
            spareFrame = target
        }
    }

    private suspend fun captureForTransition(
        slot: SurfaceSlot,
        interruption: LiveFreezeFramePolicy.Interruption,
        secure: Boolean = false,
    ) = withContext(mainDispatcher) {
        if (!LiveFreezeFramePolicy.holdsFrameAcross(interruption)) {
            dropHeldFrame()
            return@withContext
        }
        if (current !== slot || slot.released || secure) return@withContext
        // Reading a 4K decoder surface can block its buffer queue for over a second on Amlogic.
        // Do this only at an interruption boundary, never on a timer during moving playback.
        try {
            withTimeoutOrNull(1_500L) { captureFrame() }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A best-effort picture must never prevent decoder teardown.
        }
        presentFreezeFrame(LiveFreezeFramePolicy.Overlay.FROZEN)
    }

    /** Shows, dims, hides or drops the freeze frame above the surface (never below a new surface). */
    suspend fun presentFreezeFrame(overlay: LiveFreezeFramePolicy.Overlay) = withContext(mainDispatcher) {
        when (overlay) {
            LiveFreezeFramePolicy.Overlay.HIDDEN -> freezeView?.visibility = View.GONE
            LiveFreezeFramePolicy.Overlay.CLEARED -> {
                freezeView?.visibility = View.GONE
                freezeView?.setImageDrawable(null)
                frozenFrame = null
            }
            LiveFreezeFramePolicy.Overlay.FROZEN,
            LiveFreezeFramePolicy.Overlay.DIMMED,
            -> {
                val frame = frozenFrame ?: return@withContext
                val view = freezeView ?: createFreezeView()
                if (shownFrame !== frame) {
                    view.setImageBitmap(frame)
                    shownFrame = frame
                }
                view.scaleX = frozenScaleX
                view.scaleY = frozenScaleY
                view.translationX = frozenTranslationX
                view.translationY = frozenTranslationY
                view.alpha = if (overlay == LiveFreezeFramePolicy.Overlay.DIMMED) DIMMED_ALPHA else 1f
                view.visibility = View.VISIBLE
            }
        }
    }

    /** A channel change: the old channel's picture can never be shown again; its bitmap is reused. */
    private fun dropHeldFrame() {
        freezeView?.visibility = View.GONE
        freezeView?.setImageDrawable(null)
        shownFrame = null
        frozenFrame?.let { spareFrame = it }
        frozenFrame = null
    }

    private fun createFreezeView(): ImageView = ImageView(owner.context).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        owner.addView(
            this,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        freezeView = this
    }

    private fun applyGeometry(slot: SurfaceSlot) {
        // mpv's GPU renderer letterboxes inside its own surface, so its base is 1:1; decoder
        // surfaces get the fit. The viewer's aspect mode and zoom then apply on top (F28).
        val transform = LivePictureGeometry.transform(
            gpuRendered = slot.mode == SurfaceMode.GPU_RENDER,
            videoAspect = videoAspect,
            boxWidth = owner.width,
            boxHeight = owner.height,
            mode = pictureMode,
            zoom = pictureZoom,
        ) ?: return
        if (slot.view.scaleX != transform.scaleX) slot.view.scaleX = transform.scaleX
        if (slot.view.scaleY != transform.scaleY) slot.view.scaleY = transform.scaleY
        if (slot.view.translationX != transform.translationX) slot.view.translationX = transform.translationX
        if (slot.view.translationY != transform.translationY) slot.view.translationY = transform.translationY
    }

    private fun canAcquire(mode: SurfaceMode): Boolean =
        controller != null && hosting && !disposed && mode in modes

    private fun createSurfaceViewSlot(mode: SurfaceMode, secure: Boolean): SurfaceSlot {
        val token = newToken()
        val view = SurfaceView(owner.context).apply {
            setSecure(secure)
            holder.addCallback(surfaceCallback(token))
            requestFrameWhenFirstSized(this)
        }
        return install(SurfaceSlot(token, mode, view))
    }

    private fun createPlayerViewSlot(secure: Boolean): SurfaceSlot {
        val token = newToken()
        val presentation = PlayerViewPresentation.create(owner.context)
        val surface = presentation.videoSurface
        surface.setSecure(secure)
        surface.holder.addCallback(surfaceCallback(token))
        requestFrameWhenFirstSized(surface)
        return install(SurfaceSlot(token, SurfaceMode.SURFACE_VIEW, surface, presentation = presentation))
    }

    /**
     * B50: a SurfaceView creates its surface only from a ViewTreeObserver pre-draw pass, and only
     * if it already has a non-empty frame (AOSP SurfaceView.mDrawListener -> updateSurface, which
     * returns early while !mHaveFrame). The owner lives in a Compose AndroidView, and Compose lays
     * interop children out from AndroidComposeView.dispatchDraw — AFTER that frame's pre-draw. So
     * the one pre-draw a new surface view gets sees it at 0x0, it is sized moments later, and on
     * an idle screen (the guide preview) no further frame ever comes: measured on device, one
     * pre-draw in 3 s per view and no surface. Ask for exactly one more frame the first time the
     * view is sized without a surface; its pre-draw then creates the surface. One-shot, not a loop.
     */
    private fun requestFrameWhenFirstSized(surface: SurfaceView) {
        surface.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                view: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int,
            ) {
                if (right - left <= 0 || bottom - top <= 0) return
                view.removeOnLayoutChangeListener(this)
                if (surface.holder.surface?.isValid == true) return
                // Never invalidate from inside the draw pass that is laying us out; Compose may
                // fold it into the current frame. The next frame callback is outside it.
                owner.postOnAnimation { owner.invalidate() }
            }
        })
    }

    private fun createTextureViewSlot(mode: SurfaceMode): SurfaceSlot {
        val token = newToken()
        val view = TextureView(owner.context).apply {
            surfaceTextureListener = textureListener(token)
        }
        return install(SurfaceSlot(token, mode, view))
    }

    private fun install(slot: SurfaceSlot): SurfaceSlot {
        val surfaces = owner.childCount - if (freezeView != null) 1 else 0
        check(current == null && surfaces == 0) { "Only one clean playback surface may exist" }
        current = slot
        currentToken = slot.token
        // Index 0: the freeze frame must stay above any surface, including a replacement one.
        owner.addView(
            slot.presentation?.view ?: slot.view,
            0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        applyGeometry(slot)
        return slot
    }

    /**
     * Installs a view from [create] and waits for Android to give it a surface. B50: a view whose
     * surface never arrives is removed and ONE fresh view is tried ([SurfaceAttachmentBudget]);
     * the first guide preview's SurfaceView was observed never to receive one while later views did.
     * Null means the host never delivered and no slot remains installed. A cancellation or throw
     * during a wait also removes the view being waited on before it propagates.
     */
    private suspend fun installValidSlot(create: () -> SurfaceSlot): SurfaceSlot? {
        repeat(SurfaceAttachmentBudget.ATTEMPTS) {
            val slot = create()
            var valid = false
            try {
                valid = awaitSurfaceValidity(slot.view, surfaceWaitTimeoutMs)
            } finally {
                if (!valid) {
                    slot.released = true
                    removeControlled(slot)
                }
            }
            if (valid) return slot
        }
        return null
    }

    private fun cleanupReleasedSlot() {
        current?.takeIf { it.released }?.let(::removeControlled)
    }

    private fun removeControlled(slot: SurfaceSlot) {
        if (current !== slot) return
        controlledRemovalToken = slot.token
        owner.removeView(slot.presentation?.view ?: slot.view)
        slot.ownedSurface?.release()
        slot.ownedSurface = null
        slot.retainedTextures.forEach(SurfaceTexture::release)
        slot.retainedTextures.clear()
        current = null
        currentToken = null
        controlledRemovalToken = null
    }

    private fun markMedia3Released(slot: SurfaceSlot) = markReleased(slot)

    private fun markMpvReleased(slot: SurfaceSlot) = markReleased(slot)

    private fun markReleased(slot: SurfaceSlot) {
        slot.released = true
        callbackScope.launch(mainDispatcher) {
            ownershipMutex.withLock {
                if (current !== slot || !slot.released) return@withLock
                val replacementMayBeCreated = slot.unexpectedlyLost && hosting && !disposed
                removeControlled(slot)
                // SurfaceAvailable means the UI-owned host is ready to construct a replacement;
                // the engine attachment path still acquires the concrete Surface/View. Without
                // this edge an actually removed child leaves the reducer in ATTACHING_SURFACE
                // forever because no object remains that can publish another framework callback.
                if (replacementMayBeCreated) notifyAvailability(available = true, token = null)
            }
        }
    }

    private fun surfaceCallback(token: Long) = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = enqueueAvailability(token, true)
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = enqueueAvailability(token, false)
    }

    private fun textureListener(token: Long) = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) =
            enqueueAvailability(token, true)

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            val slot = current?.takeIf {
                it.token == token && !it.released && token != controlledRemovalToken &&
                    it.mode == SurfaceMode.GPU_RENDER
            }
            if (slot != null) {
                // libmpv can still render until its asynchronous detach/release is acknowledged.
                // Returning true lets Android destroy its buffer queue before that proof exists.
                // Keep ownership even after stopHosting suppresses availability notifications;
                // removeControlled releases these textures only after the lease is safe to remove.
                slot.retainedTextures += surface
                enqueueAvailability(token, false)
                return false
            }
            enqueueAvailability(token, false)
            return true
        }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
    }

    private fun enqueueAvailability(token: Long, available: Boolean) {
        if (token != currentToken || token == controlledRemovalToken || !hosting) return
        if (!available) current?.takeIf { it.token == token }?.unexpectedlyLost = true
        // Never notify from inside the framework callback: on Main.immediate the controller would
        // react in place, inside SurfaceView.updateWindow (see SurfaceCallbackHandoff).
        // notifyAvailability re-checks the token, so a slot replaced meanwhile is ignored.
        postFromSurfaceCallback { callbackScope.launch { notifyAvailability(available, token) } }
    }

    private suspend fun notifyAvailability(available: Boolean, token: Long?) {
        notificationMutex.withLock {
            val bound = controller ?: return@withLock
            if (token != null && (token != currentToken || token == controlledRemovalToken || !hosting)) {
                return@withLock
            }
            if (reportedAvailable == available) return@withLock
            if (available) bound.surfaceAvailable() else bound.surfaceUnavailable()
            reportedAvailable = available
        }
    }

    private fun newToken(): Long {
        check(nextToken < Long.MAX_VALUE) { "Surface token exhausted" }
        return nextToken++
    }

    private inner class CoordinatorMpvLease(
        private val slot: SurfaceSlot,
        override val surface: Surface,
    ) : MpvSurfaceLease {
        override suspend fun freezeForTransition(interruption: LiveFreezeFramePolicy.Interruption) =
            captureForTransition(slot, interruption)
        override val mode: SurfaceMode = slot.mode
        override val secure: Boolean = false
        private var state = MpvLeaseState.ACQUIRED

        @Synchronized override fun markAttached() {
            check(state == MpvLeaseState.ACQUIRED)
            state = MpvLeaseState.ATTACHED
            slot.attached = true
        }

        @Synchronized override fun confirmDetached() {
            if (state == MpvLeaseState.ATTACHED) state = MpvLeaseState.DETACHED
            slot.attached = false
        }

        @Synchronized override fun confirmCoreDestroyed() {
            if (state != MpvLeaseState.RELEASED) state = MpvLeaseState.CORE_DESTROYED
            slot.attached = false
        }

        @Synchronized override fun abandon() {
            // The stuck core may still hold the native window, but it will never be called again:
            // the coordinator must stop counting this slot as attached or it stays occupied (and
            // disposeAfterSessionRelease refuses) for the rest of the process.
            if (state == MpvLeaseState.RELEASED) return
            state = MpvLeaseState.RELEASED
            slot.attached = false
            markMpvReleased(slot)
        }

        @Synchronized override fun release(): Boolean = when (state) {
            MpvLeaseState.ATTACHED -> false
            MpvLeaseState.RELEASED -> true
            MpvLeaseState.ACQUIRED, MpvLeaseState.DETACHED, MpvLeaseState.CORE_DESTROYED -> {
                state = MpvLeaseState.RELEASED
                markMpvReleased(slot)
                true
            }
        }
    }

    private data class SurfaceSlot(
        val token: Long,
        val mode: SurfaceMode,
        val view: View,
        @Volatile var attached: Boolean = false,
        @Volatile var released: Boolean = false,
        @Volatile var unexpectedlyLost: Boolean = false,
        var ownedSurface: Surface? = null,
        val retainedTextures: MutableSet<SurfaceTexture> = linkedSetOf(),
        val presentation: PlayerViewPresentation? = null,
    )

    private fun failure(): PlaybackResult.Failure = PlaybackResult.Failure(
        PlaybackFailure(
            code = FailureCode.SURFACE_LOST,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.SURFACE_ATTACHMENT,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        ),
    )

    /** B50: the view tree never produced a surface; the engine is not at fault. */
    private fun surfaceHostFailure(): PlaybackResult.Failure = PlaybackResult.Failure(
        PlaybackFailure(
            code = FailureCode.SURFACE_HOST_UNAVAILABLE,
            domain = FailureDomain.VIDEO_RENDERER_SURFACE,
            phase = FailurePhase.SURFACE_ATTACHMENT,
            retryability = Retryability.HANDOFF_ELIGIBLE,
        ),
    )

    private companion object {
        /** Freeze-frame copies are downscaled: shown for seconds, ~2 MB each at 960x540. */
        const val MAX_FREEZE_FRAME_WIDTH = 960
        const val DIMMED_ALPHA = 0.45f
        const val SURFACE_POLL_INTERVAL_MS = 16L
        val MEDIA3_MODES = setOf(SurfaceMode.SURFACE_VIEW, SurfaceMode.TEXTURE_VIEW)
        val MPV_MODES = setOf(SurfaceMode.NATIVE_EMBED, SurfaceMode.GPU_RENDER)
    }

    private enum class MpvLeaseState { ACQUIRED, ATTACHED, DETACHED, CORE_DESTROYED, RELEASED }
}

/**
 * Fire TV Stick 4K crash (Android 7.1.2, TV 1.22–1.26.1): on Android 6 and 7, SurfaceView calls its
 * SurfaceHolder callbacks from inside `updateWindow`, then calls `mSession.finishDrawing(...)`;
 * removing the view from the window (`onDetachedFromWindow`) sets `mSession` to null, so a view
 * removed during one of its own callbacks crashes the app with a NullPointerException
 * (AOSP android-7.1.2_r36 SurfaceView.java:652; android-8.0 rewrote SurfaceView without mSession).
 *
 * Our callbacks used to resume coroutines in place: `Dispatchers.Main.immediate` does not dispatch
 * on the main looper, so the surface wait, the engine attach and a release barrier's cleanup
 * (which removes the view) all ran inside `updateWindow`. Seen on a libmpv -> Media3 handoff.
 *
 * Rule: a surface callback only records what happened and posts the follow-up to the next
 * main-looper turn. The main [Handler] is used, not `View.post`, because a detached view's posts
 * wait for a re-attach that may never come.
 */
internal object SurfaceCallbackHandoff {
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun post(work: Runnable) {
        main.post(work)
    }
}

internal suspend fun awaitAndroidSurfaceValidity(
    view: View,
    timeoutMs: Long,
    postFromSurfaceCallback: (Runnable) -> Unit = SurfaceCallbackHandoff::post,
): Boolean {
    if (view.hasValidSurface()) return true
    return when (view) {
        // SurfaceHolder supports multiple callbacks, so we can suspend on the platform's own
        // surfaceCreated push instead of spinning a 16ms poll through the zap-contended window.
        is SurfaceView -> withTimeoutOrNull(timeoutMs) {
            kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
                val callback = object : android.view.SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: android.view.SurfaceHolder) {
                        view.holder.removeCallback(this)
                        // Resume on the next main-looper turn, never inside updateWindow.
                        postFromSurfaceCallback {
                            if (continuation.isActive) continuation.resume(Unit) {}
                        }
                    }

                    override fun surfaceChanged(
                        holder: android.view.SurfaceHolder,
                        format: Int,
                        width: Int,
                        height: Int,
                    ) = Unit

                    override fun surfaceDestroyed(holder: android.view.SurfaceHolder) = Unit
                }
                view.holder.addCallback(callback)
                continuation.invokeOnCancellation { view.holder.removeCallback(callback) }
                // The surface may have become valid between the fast-path check and callback
                // registration; never wait on a push that already happened.
                if (view.hasValidSurface()) {
                    view.holder.removeCallback(callback)
                    if (continuation.isActive) continuation.resume(Unit) {}
                }
            }
            true
        } ?: false
        // TextureView exposes a SINGLE surfaceTextureListener slot and the coordinator already
        // owns it for availability reporting — installing a second listener here would clobber
        // it. Polling stays for this type only.
        else -> withTimeoutOrNull(timeoutMs) {
            while (!view.hasValidSurface()) delay(16L)
            true
        } ?: false
    }
}

private fun View.hasValidSurface(): Boolean = when (this) {
    is SurfaceView -> holder.surface?.isValid == true
    is TextureView -> isAvailable && surfaceTexture != null
    else -> false
}

private fun androidMpvSurface(view: View): Surface? = when (view) {
    is SurfaceView -> view.holder.surface.takeIf(Surface::isValid)
    is TextureView -> view.surfaceTexture?.let { texture ->
        Surface(texture).let { surface ->
            if (surface.isValid) {
                surface
            } else {
                surface.release()
                null
            }
        }
    }
    else -> null
}
