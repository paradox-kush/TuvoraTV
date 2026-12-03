package com.nuvio.tv.ui.screens.reminders

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.reminders.ProgrammeReminder
import com.nuvio.tv.core.reminders.ProgrammeReminderStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** F5 programme reminders for the guide's Remind buttons and the app-wide reminder card, over the singleton store. */
@HiltViewModel
class ProgrammeReminderViewModel @Inject constructor(
    private val store: ProgrammeReminderStore,
) : ViewModel() {
    val reminders: StateFlow<List<ProgrammeReminder>> = store.reminders
    val dismissed: StateFlow<Set<String>> = store.dismissed
    val watchRequests: SharedFlow<String> = store.watchRequests

    fun toggle(reminder: ProgrammeReminder) {
        viewModelScope.launch { runCatching { store.toggle(reminder) } }
    }

    fun dismiss(id: String) = store.dismiss(id)

    fun watch(reminder: ProgrammeReminder) = store.watch(reminder)
}
