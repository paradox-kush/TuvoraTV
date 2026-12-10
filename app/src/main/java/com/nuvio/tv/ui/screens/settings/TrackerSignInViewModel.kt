package com.nuvio.tv.ui.screens.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.trackersync.PhoneLoginState
import com.nuvio.tv.core.trackersync.TrackerKeepStatus
import com.nuvio.tv.core.trackersync.TrackerKeepView
import com.nuvio.tv.core.trackersync.TrackerKind
import com.nuvio.tv.core.trackersync.TrackerPhoneLogin
import com.nuvio.tv.core.trackersync.TrackerSignInService
import com.nuvio.tv.core.trackersync.TrackerSignInSettings
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject

/**
 * Settings > Tracking: "Keep tracker sign-ins in my Tuvora account" and "Sign in from your phone". Thin: the decisions
 * live in the shared coordinator / phone controller (core/trackersync). The phone wait is owned by [viewModelScope],
 * so it cannot outlive the screen, and the sheet stops it whenever it leaves the screen ([onPhoneSheetHidden]).
 */
@HiltViewModel
class TrackerSignInViewModel internal constructor(
    private val settings: TrackerSignInSettings,
    phoneLoginFactory: (kotlinx.coroutines.CoroutineScope) -> TrackerPhoneLogin,
) : ViewModel() {

    @Inject
    constructor(service: TrackerSignInService) : this(service.settings, service::phoneLogin)

    private val phone: TrackerPhoneLogin = phoneLoginFactory(viewModelScope)

    val keep: StateFlow<TrackerKeepView> = settings.view
    val phoneState: StateFlow<PhoneLoginState> = phone.state

    /** The tracking screen opened (or Retry): read the setting for the active profile. */
    fun refreshKeep() = settings.refresh()

    fun toggleKeep() {
        val ready = keep.value.status as? TrackerKeepStatus.Ready ?: return
        if (!TrackerKeepRowPolicy.switchEnabled(keep.value)) return
        settings.setEnabled(!ready.enabled)
    }

    /** The sheet is on screen (opened, or the app came back): start a wait unless one is running or has ended. */
    fun onPhoneSheetVisible(kind: TrackerKind) {
        if (phone.state.value == PhoneLoginState.Idle) phone.start(kind)
    }

    /** The app left the screen with the sheet open: stop polling (a wait no one sees is not worth its calls). */
    fun onPhoneSheetHidden() {
        when (phone.state.value) {
            is PhoneLoginState.Starting, is PhoneLoginState.Waiting -> phone.cancel()
            else -> Unit
        }
    }

    fun retryPhone(kind: TrackerKind) = phone.start(kind)

    /** The sheet closed: stop and forget, so the next open starts fresh. */
    fun closePhoneSheet() = phone.cancel()
}

/** What the keep row shows, as a pure table (same rules as the Apple TV facade, TvTrackerSignIns.row). */
internal object TrackerKeepRowPolicy {
    fun checked(view: TrackerKeepView): Boolean = (view.status as? TrackerKeepStatus.Ready)?.enabled == true

    fun switchEnabled(view: TrackerKeepView): Boolean =
        view.accountSignedIn && view.status is TrackerKeepStatus.Ready && !view.saving

    fun showRetry(view: TrackerKeepView): Boolean = view.accountSignedIn && view.status is TrackerKeepStatus.Failed
}
