package com.nuvio.tv.core.trackersync

/**
 * On-screen words, one place (fork UI: English, like the other fork settings sections). Plain and factual (DR-49):
 * a failure says what happened and offers Retry (DR-46). Never says "encrypted" — the server keeps tokens as-is.
 */
internal object TrackerSignInCopy {
    const val SECTION = "Tuvora account"
    const val TITLE = "Keep tracker sign-ins in my Tuvora account"
    const val RETRY = "Retry"

    private const val ON_OFF = "Saves your Trakt and Simkl sign-ins to this profile on Tuvora's servers, so your other " +
        "devices on this profile are signed in too. Off: each device keeps its own."

    fun description(view: TrackerKeepView): String = when {
        !view.accountSignedIn -> "Sign in to your Tuvora account to use this."
        view.status is TrackerKeepStatus.Failed && (view.status as TrackerKeepStatus.Failed).whileSaving ->
            "Couldn't save this setting. Check your connection and retry."
        view.status is TrackerKeepStatus.Failed -> "Couldn't check this setting. Check your connection and retry."
        view.status is TrackerKeepStatus.Loading -> "Checking…"
        else -> ON_OFF
    }

    // "Sign in from your phone" (same words as the Apple TV dialog, tvosApp SettingsIntegrations.swift).
    const val PHONE_OPTION = "Sign in from your phone"
    const val PHONE_STARTING = "Getting a code…"
    const val PHONE_WAITING = "Waiting for your phone…"
    const val PHONE_CANCEL = "Cancel"
    const val PHONE_DONE = "Done"

    fun phoneTitle(kind: TrackerKind): String = "Sign in to ${kind.displayName} from your phone"

    fun phoneInstruction(kind: TrackerKind): String =
        "On your phone, scan the code or open the address below, sign in to Tuvora, then sign in to ${kind.displayName}."

    fun phoneSignedIn(kind: TrackerKind): String = "Signed in to ${kind.displayName}"

    private val TrackerKind.displayName: String
        get() = when (this) {
            TrackerKind.TRAKT -> "Trakt"
            TrackerKind.SIMKL -> "Simkl"
        }

    fun phoneFailure(reason: PhoneLoginFailure): String = when (reason) {
        PhoneLoginFailure.EXPIRED -> "The code expired before the sign-in finished."
        PhoneLoginFailure.NOT_SIGNED_IN -> "Sign in to your Tuvora account on this device first."
        PhoneLoginFailure.TOO_MANY -> "Too many sign-ins are waiting on this account. Wait a few minutes, then retry."
        PhoneLoginFailure.NETWORK -> "Couldn't reach Tuvora. Check your connection and retry."
    }
}
