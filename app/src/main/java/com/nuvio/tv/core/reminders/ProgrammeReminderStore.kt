package com.nuvio.tv.core.reminders

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The viewer's programme reminders on TV (F5 "Remind"): per profile, ON THIS DEVICE ONLY, never synced (see
 * [ProgrammeReminder]). Its own small DataStore file ([FEATURE]); nothing here is read by a sync service. Decisions
 * are [ProgrammeReminderPolicy]'s; this keeps the list, the session's dismissed cards and the card's Watch requests.
 *
 * No OS notifications on TV: Android TV launchers do not surface ordinary notifications (there is no shade a viewer
 * ever opens), so a reminder is the in-app card only, shown over any screen while the app is in front.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Singleton
class ProgrammeReminderStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val profileManager: ProfileManager,
) {
    private val gson = Gson()
    private val key = stringPreferencesKey("programme_reminders")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Test seam. */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    private fun store(profileId: Int) = factory.get(profileId, FEATURE)

    /** The active profile's reminders, pruned, soonest first. Follows profile switches. */
    val reminders: StateFlow<List<ProgrammeReminder>> = profileManager.activeProfileId
        .flatMapLatest { pid -> store(pid).data.map { ProgrammeReminderPolicy.prune(parse(it[key]), clock()) } }
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _dismissed = MutableStateFlow<Set<String>>(emptySet())
    /** Cards the viewer closed this session (Dismiss or Watch); the reminder itself stays until its grace ends. */
    val dismissed: StateFlow<Set<String>> = _dismissed.asStateFlow()

    private val _watch = MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** One-shot: the card's Watch, a live channel content id. Only the nav host collects it. */
    val watchRequests: SharedFlow<String> = _watch.asSharedFlow()

    /** Sets or clears the reminder for the active profile. Returns true when it is now set. */
    suspend fun toggle(reminder: ProgrammeReminder): Boolean {
        var set = false
        store(profileManager.activeProfileId.value).edit { prefs ->
            val next = ProgrammeReminderPolicy.toggle(parse(prefs[key]), reminder, clock())
            set = next.any { it.id == reminder.id }
            prefs[key] = gson.toJson(next)
        }
        return set
    }

    fun dismiss(id: String) = _dismissed.update { it + id }

    fun watch(reminder: ProgrammeReminder) {
        dismiss(reminder.id)
        _watch.tryEmit(reminder.channelContentId)
    }

    private fun parse(json: String?): List<ProgrammeReminder> {
        if (json.isNullOrBlank()) return emptyList()
        return try {
            gson.fromJson<List<ProgrammeReminder>>(json, object : TypeToken<List<ProgrammeReminder>>() {}.type)
                ?.filter { it.channelContentId.isNotBlank() && it.startMs > 0 }
                .orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
    }

    companion object {
        /** Its own DataStore file: not touched by any sync. */
        const val FEATURE = "programme_reminders"
    }
}
