package com.nuvio.tv.core.downloads.internal

import com.nuvio.tv.core.downloads.api.DownloadItem
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class StoredDownloads(val items: List<DownloadItem> = emptyList())

/**
 * The download list, persisted as one JSON file. A write goes to a temporary file, is fsynced and
 * renamed over the old one, so a crash leaves the old list or the new one. A file that does not decode
 * is kept aside, never silently overwritten.
 */
internal class DownloadsStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()
    private val state = MutableStateFlow(load())
    val items: StateFlow<List<DownloadItem>> = state.asStateFlow()

    fun get(id: String): DownloadItem? = state.value.firstOrNull { it.id == id }

    /** Applies [transform] to the whole list atomically; returns the new list. */
    fun mutate(transform: (List<DownloadItem>) -> List<DownloadItem>): List<DownloadItem> = synchronized(lock) {
        val next = transform(state.value)
        if (next != state.value) {
            save(next)
            state.value = next
        }
        next
    }

    /** Updates one item when [condition] holds for it; returns the updated item or null. */
    fun update(id: String, condition: (DownloadItem) -> Boolean = { true }, transform: (DownloadItem) -> DownloadItem): DownloadItem? {
        var out: DownloadItem? = null
        mutate { list -> list.map { if (it.id == id && condition(it)) transform(it).also { n -> out = n } else it } }
        return out
    }

    private fun save(list: List<DownloadItem>) {
        val dir = file.parentFile
        check(dir == null || dir.isDirectory || dir.mkdirs()) { "Cannot create downloads state directory" }
        val tmp = File(file.path + ".tmp")
        FileOutputStream(tmp).use { out ->
            out.write(json.encodeToString(StoredDownloads(list)).toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        check(tmp.renameTo(file)) { "Cannot replace downloads state" }
    }

    private fun load(): List<DownloadItem> {
        if (!file.isFile) return emptyList()
        return try {
            json.decodeFromString<StoredDownloads>(file.readText()).items
        } catch (e: Exception) {
            file.renameTo(File(file.path + ".corrupt-" + System.currentTimeMillis()))
            emptyList()
        }
    }
}
