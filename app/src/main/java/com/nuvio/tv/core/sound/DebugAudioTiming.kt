package com.nuvio.tv.core.sound

import com.nuvio.tv.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * B268 prototype trigger. The sanitizer that will detect a broken audio clock does not exist yet, so a
 * debug system property stands in for it:
 *
 *  - `debug.tuvora.fake_audio_timing` (int, ms): every live channel reports itself as repaired AND plays
 *    with that much hidden extra audio delay, so the owner hears a real offset and has to correct it.
 *  - `debug.tuvora.fake_audio_timing_clear=1`: wipes every saved sound-timing record on the next app start.
 *
 * Read only when [BuildConfig.IS_DEBUG_BUILD] is true (NOT BuildConfig.DEBUG, see the TV BuildConfig
 * trap), once per tune, always off the main thread (a property read is a binder/process hop).
 */
internal object DebugAudioTiming {
    const val PROP_FAKE = "debug.tuvora.fake_audio_timing"
    const val PROP_CLEAR = "debug.tuvora.fake_audio_timing_clear"

    suspend fun fakeMs(): Int {
        if (!BuildConfig.IS_DEBUG_BUILD) return 0
        return withContext(Dispatchers.IO) { LiveSoundTimingPolicy.parseFakeMs(read(PROP_FAKE)) }
    }

    suspend fun clearRequested(): Boolean {
        if (!BuildConfig.IS_DEBUG_BUILD) return false
        return withContext(Dispatchers.IO) { read(PROP_CLEAR)?.trim() == "1" }
    }

    /** Hidden-API reflection first (cheap), then `getprop`. Any failure reads as "unset". */
    private fun read(name: String): String? {
        val viaReflection = runCatching {
            val cls = Class.forName("android.os.SystemProperties")
            cls.getMethod("get", String::class.java).invoke(null, name) as? String
        }.getOrNull()
        if (!viaReflection.isNullOrEmpty()) return viaReflection
        return runCatching {
            val process = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().use { it.readText() }.trim().also { process.waitFor() }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }
}
