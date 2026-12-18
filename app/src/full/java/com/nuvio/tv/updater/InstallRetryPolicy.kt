package com.nuvio.tv.updater

/**
 * What to do after an update install session failed. Pure, so it is tested without the installer.
 *
 * Both outcomes are heavy: [Retry.SessionWithoutDexMetadata] copies the whole APK into a new session and fsyncs it,
 * and [Retry.SystemInstaller] starts an activity after file checks. The result receiver runs on the main thread,
 * so the caller must never run a retry inline: it goes through [runRetry] on a background thread
 * (Sentry TUVORA-ANDROID-TV-Y: Main blocked in PackageInstaller.Session.fsync inside onReceive).
 */
internal object InstallRetryPolicy {

    enum class Retry { None, SessionWithoutDexMetadata, SystemInstaller }

    fun decide(apkExists: Boolean, background: Boolean, withDexMetadata: Boolean): Retry = when {
        !apkExists -> Retry.None
        withDexMetadata -> Retry.SessionWithoutDexMetadata
        !background -> Retry.SystemInstaller
        else -> Retry.None
    }

    /**
     * Hands [retry] to [runOffMain] unless there is nothing to do. The work itself never runs on the caller's thread,
     * and [onDone] (finishing the receiver's pending result) runs once, after it.
     */
    fun runRetry(
        retry: Retry,
        runOffMain: (() -> Unit) -> Unit,
        perform: (Retry) -> Unit,
        onDone: () -> Unit,
    ) {
        if (retry == Retry.None) {
            onDone()
            return
        }
        runOffMain {
            try {
                perform(retry)
            } finally {
                onDone()
            }
        }
    }
}
