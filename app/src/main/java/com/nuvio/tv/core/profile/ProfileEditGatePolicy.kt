package com.nuvio.tv.core.profile

import com.nuvio.tv.domain.model.UserProfile

/**
 * "Require a PIN to edit profiles" (owner decision 2026-12-06). Same names as the KMP twins.
 *
 * TV keeps PIN state apart from the profile (ProfileLockStateDataStore, fed by
 * `sync_pull_profile_locks`), so every function takes that map alongside the profiles.
 */
object ProfileEditGatePolicy {

    /** Adult (non-kids) profiles with a PIN set. A kids profile's PIN never unlocks management. */
    fun pinGuardians(profiles: List<UserProfile>, pinEnabled: Map<Int, Boolean>): List<UserProfile> =
        profiles.filter { !it.isKids && pinEnabled[it.id] == true }

    /**
     * Management needs a guardian's PIN when a guardian exists and the session the editor is opened
     * from is not itself a guardian. Picker -> [sessionProfile] null -> asked whenever a guardian
     * exists; Settings > Manage profiles inside a guardian's session -> not asked (that PIN was
     * already entered to get in).
     */
    fun requiresPin(
        profiles: List<UserProfile>,
        pinEnabled: Map<Int, Boolean>,
        sessionProfile: UserProfile?
    ): Boolean {
        val guardians = pinGuardians(profiles, pinEnabled)
        return guardians.isNotEmpty() && guardians.none { it.id == sessionProfile?.id }
    }

    /** A kids profile exists but no guardian does: hint only, never blocks. */
    fun noPinHint(profiles: List<UserProfile>, pinEnabled: Map<Int, Boolean>): Boolean =
        profiles.any { it.isKids } && pinGuardians(profiles, pinEnabled).isEmpty()
}

/** Result of one `verify_profile_pin` call, as the gate sees it. */
sealed interface ProfileEditPinCheck {
    data object Unlocked : ProfileEditPinCheck
    data class Rejected(val retryAfterSeconds: Int) : ProfileEditPinCheck
    /** Error, timeout, signed out — anything that is not an answer. Fails closed. */
    data object Failed : ProfileEditPinCheck
}

sealed interface ProfileEditGateError {
    data object WrongPin : ProfileEditGateError
    data class LockedOut(val retryAfterSeconds: Int) : ProfileEditGateError
}

/** Where the profile-management gate is. Only [Unlocked] lets management open. */
sealed interface ProfileEditGateState {
    /** Not asked yet, or cancelled. Management stays shut. */
    data object Closed : ProfileEditGateState
    data class ChooseGuardian(val guardians: List<UserProfile>) : ProfileEditGateState
    data class EnterPin(
        val guardian: UserProfile,
        val error: ProfileEditGateError? = null,
        val checking: Boolean = false
    ) : ProfileEditGateState
    /** "Couldn't check the PIN." + Retry. Still shut. */
    data class CheckFailed(val guardian: UserProfile) : ProfileEditGateState
    data object Unlocked : ProfileEditGateState
}

/** Pure transitions for the gate; the screen only renders the state and runs the RPC. */
object ProfileEditGate {
    /** Whole-call deadline for one PIN check (the loading rule: every wait ends). */
    const val PIN_CHECK_DEADLINE_MS = 15_000L

    fun start(
        profiles: List<UserProfile>,
        pinEnabled: Map<Int, Boolean>,
        sessionProfile: UserProfile?
    ): ProfileEditGateState {
        if (!ProfileEditGatePolicy.requiresPin(profiles, pinEnabled, sessionProfile)) {
            return ProfileEditGateState.Unlocked
        }
        val guardians = ProfileEditGatePolicy.pinGuardians(profiles, pinEnabled)
        return guardians.singleOrNull()?.let { ProfileEditGateState.EnterPin(it) }
            ?: ProfileEditGateState.ChooseGuardian(guardians)
    }

    fun choose(state: ProfileEditGateState, guardian: UserProfile): ProfileEditGateState =
        if (state is ProfileEditGateState.ChooseGuardian && state.guardians.any { it.id == guardian.id }) {
            ProfileEditGateState.EnterPin(guardian)
        } else {
            state
        }

    /** A PIN was submitted: mark the check in flight. Ignored unless waiting for a PIN. */
    fun submit(state: ProfileEditGateState): ProfileEditGateState =
        if (state is ProfileEditGateState.EnterPin && !state.checking) {
            state.copy(error = null, checking = true)
        } else {
            state
        }

    /** The check answered. A late answer (after a deadline or cancel) changes nothing. */
    fun onPinChecked(state: ProfileEditGateState, check: ProfileEditPinCheck): ProfileEditGateState {
        if (state !is ProfileEditGateState.EnterPin || !state.checking) return state
        return when (check) {
            ProfileEditPinCheck.Unlocked -> ProfileEditGateState.Unlocked
            is ProfileEditPinCheck.Rejected -> state.copy(
                checking = false,
                error = if (check.retryAfterSeconds > 0) {
                    ProfileEditGateError.LockedOut(check.retryAfterSeconds)
                } else {
                    ProfileEditGateError.WrongPin
                }
            )
            ProfileEditPinCheck.Failed -> ProfileEditGateState.CheckFailed(state.guardian)
        }
    }

    /** UI backstop: the check is still in flight past its deadline. Fail closed. */
    fun onDeadline(state: ProfileEditGateState): ProfileEditGateState =
        if (state is ProfileEditGateState.EnterPin && state.checking) {
            ProfileEditGateState.CheckFailed(state.guardian)
        } else {
            state
        }

    /** Retry after "Couldn't check the PIN.": ask for the PIN again (it is never kept). */
    fun retry(state: ProfileEditGateState): ProfileEditGateState =
        if (state is ProfileEditGateState.CheckFailed) ProfileEditGateState.EnterPin(state.guardian) else state

    /** Back / Cancel anywhere in the gate. Unlocked stays unlocked. */
    fun cancel(state: ProfileEditGateState): ProfileEditGateState =
        if (state is ProfileEditGateState.Unlocked) state else ProfileEditGateState.Closed
}
