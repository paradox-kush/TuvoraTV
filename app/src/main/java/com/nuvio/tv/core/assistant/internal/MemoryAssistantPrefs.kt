package com.nuvio.tv.core.assistant.internal

import com.nuvio.tv.core.assistant.api.AssistantPrefsPort

/** Prefs that last for the process only: the default for tests and for platforms that do not store them yet. */
class MemoryAssistantPrefs(
    private var notice: Int? = null,
    private var sharingOn: Boolean = true,
) : AssistantPrefsPort {
    override suspend fun dataNoticeVersion(): Int? = notice
    override suspend fun recordDataNotice(version: Int) { notice = version }
    override suspend fun clearDataNotice() { notice = null }
    override suspend fun watchSharingOn(): Boolean = sharingOn
    override suspend fun setWatchSharingOn(on: Boolean) { sharingOn = on }
}
