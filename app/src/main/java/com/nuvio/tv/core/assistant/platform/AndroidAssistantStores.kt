package com.nuvio.tv.core.assistant.platform

import android.content.Context
import com.nuvio.tv.core.assistant.api.AssistantPrefsPort
import com.nuvio.tv.core.assistant.api.ChatHistoryStore
import com.nuvio.tv.core.assistant.api.StoredChat
import com.nuvio.tv.core.assistant.internal.history.StoredChatCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Chats kept on this TV, per profile (D41), in the app's private storage: one JSON document per profile through the
 * shared [StoredChatCodec] (already trimmed by `ChatHistoryPolicy`). They never leave the device. A document that no
 * longer decodes is a failure the panel shows with Retry, never "No chats yet" (§5).
 */
class PrefsChatHistoryStore(context: Context) : ChatHistoryStore {
    private val prefs = context.applicationContext.getSharedPreferences("assistant_chats", Context.MODE_PRIVATE)

    override suspend fun load(profileId: String): Result<List<StoredChat>> = io {
        val text = prefs.getString(key(profileId), null) ?: return@io emptyList()
        StoredChatCodec.decode(text) ?: error("stored chats do not decode")
    }

    override suspend fun replaceAll(profileId: String, chats: List<StoredChat>): Result<Unit> = io {
        check(prefs.edit().putString(key(profileId), StoredChatCodec.encode(chats)).commit()) { "could not write" }
    }

    override suspend fun delete(profileId: String, chatId: String): Result<Unit> = io {
        val text = prefs.getString(key(profileId), null) ?: return@io
        val kept = (StoredChatCodec.decode(text) ?: error("stored chats do not decode")).filterNot { it.id == chatId }
        check(prefs.edit().putString(key(profileId), StoredChatCodec.encode(kept)).commit()) { "could not write" }
    }

    override suspend fun deleteAll(profileId: String): Result<Unit> = io {
        check(prefs.edit().remove(key(profileId)).commit()) { "could not write" }
    }

    private fun key(profileId: String) = "chats_$profileId"

    private suspend fun <T> io(block: () -> T): Result<T> = withContext(Dispatchers.IO) { runCatching(block) }
}

/** The data-use notice version and the watch-history switch (§4.6): device-wide, like the ChatGPT connection. */
class PrefsAssistantPrefs(context: Context) : AssistantPrefsPort {
    private val prefs = context.applicationContext.getSharedPreferences("assistant_prefs", Context.MODE_PRIVATE)

    override suspend fun dataNoticeVersion(): Int? = withContext(Dispatchers.IO) {
        if (prefs.contains(NOTICE)) prefs.getInt(NOTICE, 0) else null
    }

    override suspend fun recordDataNotice(version: Int) = withContext(Dispatchers.IO) {
        prefs.edit().putInt(NOTICE, version).commit()
        Unit
    }

    override suspend fun clearDataNotice() = withContext(Dispatchers.IO) {
        prefs.edit().remove(NOTICE).commit()
        Unit
    }

    override suspend fun watchSharingOn(): Boolean = withContext(Dispatchers.IO) { prefs.getBoolean(SHARING, true) }

    override suspend fun setWatchSharingOn(on: Boolean) = withContext(Dispatchers.IO) {
        prefs.edit().putBoolean(SHARING, on).commit()
        Unit
    }

    private companion object {
        const val NOTICE = "data_notice_version"
        const val SHARING = "watch_sharing_on"
    }
}
