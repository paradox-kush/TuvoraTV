package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.util.AttributeSet
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import com.nuvio.tv.core.diagnostics.LogRedaction
import `is`.xyz.mpv.MPV

abstract class NuvioBaseMpvView(context: Context, attrs: AttributeSet?) : SurfaceView(context, attrs),
    SurfaceHolder.Callback {

    @Volatile
    private var mpvInstance: MPV? = null

    /** A core being shut down. Only an off-Main read already in progress still uses it (see [mpv]). */
    @Volatile
    private var retiringInstance: MPV? = null

    /** The live core, created on first use. An off-Main read caught by a release finishes on the retiring one. */
    val mpv: MPV
        get() = mpvInstance
            ?: retiringInstance?.takeIf { Looper.myLooper() != Looper.getMainLooper() }
            ?: MPV(context).also { mpvInstance = it }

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
     * through [MpvTeardown]. [readLock] is held by off-Main reads: the core is closed only once none is running.
     */
    protected fun destroy(readLock: Any) {
        holder.removeCallback(this)
        val retiring = mpvInstance ?: return
        retiringInstance = retiring
        mpvInstance = null
        val finished = MpvTeardown.run(
            onFailure = { Log.w(TAG, "Failed to destroy libmpv cleanly: ${LogRedaction.text(it.message)}") },
        ) {
            synchronized(readLock) { if (retiringInstance === retiring) retiringInstance = null }
            // Let go of the Surface first: past the budget it can be destroyed while the core is still closing.
            runCatching { retiring.setPropertyString("vo", "null") }
            runCatching { retiring.detachSurface() }
            retiring.close()
        }
        if (!finished) Log.w(TAG, "libmpv is still closing; it finishes in the background")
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
        mpv.detachSurface()
    }

    companion object {
        private const val TAG = "mpv"
    }
}
