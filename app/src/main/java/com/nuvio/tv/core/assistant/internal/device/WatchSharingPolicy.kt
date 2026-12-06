package com.nuvio.tv.core.assistant.internal.device

/**
 * Whether the device tools may use this profile's watch data (owner decision 2026-12-06, PATTERN §4.6). Consent is
 * given once, when ChatGPT is connected after the data-use notice — not per profile and never per question. The one
 * way to stop it is the Assistant settings switch. Pure.
 */
object WatchSharingPolicy {
    /**
     * The data-use notice's version. Version 1 is the first plan notice that names watch history, progress and
     * collections; the plan notice before it (lane C2) did not mention data use, so those connections have none.
     */
    const val NOTICE_VERSION = 1

    fun sharing(noticeVersion: Int?, settingOn: Boolean): WatchSharing = when {
        !settingOn -> WatchSharing.OFF
        noticeVersion == null || noticeVersion < NOTICE_VERSION -> WatchSharing.NO_NOTICE
        else -> WatchSharing.SHARED
    }

    /** A connection made before the notice mentioned data use sees it once, as a banner when the panel opens. */
    fun needsBanner(connected: Boolean, noticeVersion: Int?): Boolean =
        connected && (noticeVersion == null || noticeVersion < NOTICE_VERSION)
}
