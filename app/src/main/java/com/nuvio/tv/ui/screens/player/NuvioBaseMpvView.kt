package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.util.AttributeSet
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.nuvio.tv.core.diagnostics.LogRedaction
import `is`.xyz.mpv.MPV

abstract class NuvioBaseMpvView(context: Context, attrs: AttributeSet?) : SurfaceView(context, attrs),
    SurfaceHolder.Callback {

    @Volatile
    private var mpvInstance: MpvCore? = null

    /** A core being shut down. Only an off-Main read already in progress still uses it (see [mpv]). */
    @Volatile
    private var retiringInstance: MpvCore? = null

    /** The live core, created on first use. An off-Main read caught by a release finishes on the retiring one. */
    internal val mpv: MpvCore
        get() = mpvInstance
            ?: retiringInstance?.takeIf { Looper.myLooper() != Looper.getMainLooper() }
            ?: MpvCore(MPV(context)).also { mpvInstance = it }

    private var filePath: String? = null

    private var voInUse: String = "gpu"

    fun initialize(configDir: String, cacheDir: String) {
        mpv.setConfigDir(configDir)
        mpv.setCacheDir(cacheDir)
        initOptions()
        postInitOptions()
        mpv.setOptionString("force-window", "no")
        mpv.setOptionString("idle", "once")
        holder.addCallback(this)
        observeProperties()
    }

    /**
     * Main: takes the core out of the view, so the view can start a new one at once, and shuts the old one down
     * through [MpvTeardown]. The close is the last call on the core's own thread, so no read can overlap it.
     */
    protected fun destroy() {
        holder.removeCallback(this)
        val retiring = mpvInstance ?: return
        retiringInstance = retiring
        mpvInstance = null
        val finished = MpvTeardown.run(
            onFailure = { Log.w(TAG, "Failed to destroy libmpv cleanly: ${LogRedaction.text(it.message)}") },
        ) {
            try {
                retiring.closeAndWait()
            } finally {
                if (retiringInstance === retiring) retiringInstance = null
            }
        }
        if (!finished) {
            Log.w(TAG, "libmpv is still closing; it finishes in the background")
            renewSurface()
        }
    }

    /**
     * A stuck core keeps its hold on the Surface, and Android lets only one producer draw on it: the retry then played
     * sound on a black screen and counted as started. Hiding a SurfaceView drops its Surface, showing it makes a new one.
     */
    private fun renewSurface() {
        visibility = GONE
        post { visibility = VISIBLE }
    }

    protected abstract fun initOptions()
    protected abstract fun postInitOptions()
    protected abstract fun observeProperties()

    fun playFile(filePath: String) {
        this.filePath = filePath
    }

    fun setVo(vo: String) {
        voInUse = vo
        mpv.setOptionString("vo", vo)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        mpv.setPropertyString("android-surface-size", "${width}x$height")
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        Log.w(TAG, "attaching surface")
        mpv.attachSurface(holder.surface)
        mpv.setOptionString("force-window", "yes")

        val pendingFile = filePath
        if (pendingFile != null) {
            mpv.command("loadfile", pendingFile)
            filePath = null
        } else {
            mpv.setPropertyString("vo", voInUse)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.w(TAG, "detaching surface")
        mpv.setPropertyString("vo", "null")
        mpv.setPropertyString("force-window", "no")
        // Android may free the Surface once this returns, so wait for mpv to let go of it (briefly: see MpvCallLane).
        mpv.detachSurface()
    }

    companion object {
        private const val TAG = "mpv"
    }
}

/**
 * An mpv core whose every call runs on its own thread ([MpvCallLane]), so a stuck core cannot hold Main. Same names as
 * [MPV], which keeps the upstream view's code as it is.
 */
internal class MpvCore(private val core: MPV) {
    private val lane = MpvCallLane(isMainThread = { Looper.myLooper() == Looper.getMainLooper() })

    fun setConfigDir(dir: String) = lane.write { core.setConfigDir(dir) }
    fun setCacheDir(dir: String) = lane.write { core.setCacheDir(dir) }
    fun setOptionString(name: String, value: String) = lane.write { core.setOptionString(name, value) }
    fun observeProperty(name: String, format: Int) = lane.write { core.observeProperty(name, format) }
    fun command(vararg args: String) = lane.write { core.command(*args) }

    fun setPropertyString(name: String, value: String) =
        lane.write("s:$name", value) { core.setPropertyString(name, value) }
    fun setPropertyBoolean(name: String, value: Boolean) =
        lane.write("b:$name", value) { core.setPropertyBoolean(name, value) }
    fun setPropertyInt(name: String, value: Int) = lane.write("i:$name", value) { core.setPropertyInt(name, value) }
    fun setPropertyDouble(name: String, value: Double) =
        lane.write("d:$name", value) { core.setPropertyDouble(name, value) }

    fun getPropertyString(name: String): String? = lane.read("s:$name") { core.getPropertyString(name) }
    fun getPropertyBoolean(name: String): Boolean? = lane.read("b:$name") { core.getPropertyBoolean(name) }
    fun getPropertyInt(name: String): Int? = lane.read("i:$name") { core.getPropertyInt(name) }
    fun getPropertyDouble(name: String): Double? = lane.read("d:$name") { core.getPropertyDouble(name) }

    /** The call can run a moment later, when the Surface may already be gone. */
    fun attachSurface(surface: Surface) = lane.write { if (surface.isValid) core.attachSurface(surface) }
    fun detachSurface() = lane.writeAndWait { core.detachSurface() }

    // Observer lists live in the wrapper library, not in the core: no lock to wait for.
    fun addObserver(observer: MPV.EventObserver) = core.addObserver(observer)
    fun removeObserver(observer: MPV.EventObserver) = core.removeObserver(observer)
    fun addLogObserver(observer: MPV.LogObserver) = core.addLogObserver(observer)
    fun removeLogObserver(observer: MPV.LogObserver) = core.removeLogObserver(observer)

    fun closeAndWait() {
        lane.retire {
            // Let go of the Surface first: past the caller's budget it can be destroyed while the core still closes.
            runCatching { core.setPropertyString("vo", "null") }
            runCatching { core.detachSurface() }
            core.close()
        }.get()
    }
}
