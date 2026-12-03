package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sound.DebugAudioTiming
import com.nuvio.tv.core.sound.LiveAudioOffsetSource
import com.nuvio.tv.core.sound.LiveSoundRecord
import com.nuvio.tv.core.sound.LiveSoundTimingPolicy
import com.nuvio.tv.core.sound.LiveSoundTimingPort
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * B268 prototype: the per-channel sound timing, kept in the profile store.
 *
 * Deliberately its own device-local feature store, like the picture memory (see [TrackPreferenceDataStore]):
 * the spec puts these keys in `track_preference`, but that feature is in ProfileSettingsSyncService's synced
 * list, so adding keys there changes the sync payload, which is an owner decision. The keys keep the spec's
 * names and the channel id keying; moving them is a one-line change of [FEATURE].
 *
 * Saved REGARDLESS of "Remember my player preferences": this is a repair, not a taste (owner decision 2026-11-19).
 */
@Singleton
class LiveSoundTimingPreferences @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager,
) : LiveSoundTimingPort, LiveAudioOffsetSource {

    private fun store() = factory.get(profileManager.activeProfileId.value, FEATURE)

    private val clearGate = Mutex()
    private var clearChecked = false

    /** `debug.tuvora.fake_audio_timing_clear=1`: wipe every record once per app start (debug builds only). */
    private suspend fun clearIfRequested() {
        clearGate.withLock {
            if (clearChecked) return
            clearChecked = true
            if (!DebugAudioTiming.clearRequested()) return
            store().edit { prefs ->
                prefs.asMap().keys.filter { it.name.startsWith(KEY_PREFIX) }.forEach { prefs.remove(it) }
            }
        }
    }

    override suspend fun load(channelId: String): LiveSoundRecord {
        if (channelId.isBlank()) return LiveSoundRecord()
        clearIfRequested()
        val prefs = store().data.first()
        return LiveSoundRecord(
            delayMs = prefs[intKey(DELAY, channelId)] ?: 0,
            decided = prefs[boolKey(DECIDED, channelId)] ?: false,
            noticeDismissals = (prefs[intKey(DISMISSALS, channelId)] ?: 0).coerceIn(0, LiveSoundTimingPolicy.MAX_DISMISSALS),
            setWhileRepaired = prefs[boolKey(SET_WHILE_REPAIRED, channelId)] ?: false,
            fixedNoticeShown = prefs[boolKey(FIXED_NOTICE_SHOWN, channelId)] ?: false,
        )
    }

    override suspend fun save(channelId: String, record: LiveSoundRecord) {
        if (channelId.isBlank()) return
        store().edit { prefs ->
            fun setInt(field: String, value: Int) {
                val key = intKey(field, channelId)
                if (value != 0) prefs[key] = value else prefs.remove(key)
            }
            fun setBool(field: String, value: Boolean) {
                val key = boolKey(field, channelId)
                if (value) prefs[key] = true else prefs.remove(key)
            }
            // Absent = 0 / false: a channel with nothing to remember leaves no keys behind.
            setInt(DELAY, record.delayMs)
            setBool(DECIDED, record.decided)
            setInt(DISMISSALS, record.noticeDismissals)
            setBool(SET_WHILE_REPAIRED, record.setWhileRepaired)
            setBool(FIXED_NOTICE_SHOWN, record.fixedNoticeShown)
        }
    }

    /** The engine delay a tune for this channel starts with: the hidden debug fake plus the saved channel delay. */
    override suspend fun offsetMs(channelId: String): Int {
        val fake = DebugAudioTiming.fakeMs()
        val saved = runCatching { load(channelId).delayMs }.getOrDefault(0)
        return LiveSoundTimingPolicy.engineOffsetMs(fake, saved)
    }

    private fun intKey(field: String, channelId: String): Preferences.Key<Int> =
        intPreferencesKey("$KEY_PREFIX$field|$channelId")

    private fun boolKey(field: String, channelId: String): Preferences.Key<Boolean> =
        booleanPreferencesKey("$KEY_PREFIX$field|$channelId")

    private companion object {
        const val FEATURE = "live_sound_preference"
        const val KEY_PREFIX = "live_sound_"
        const val DELAY = "delay_ms"
        const val DECIDED = "decided"
        const val DISMISSALS = "notice_dismissals"
        const val SET_WHILE_REPAIRED = "set_while_repaired"
        const val FIXED_NOTICE_SHOWN = "fixed_notice_shown"
    }
}
