package com.nuvio.tv.core.downloads.internal

import android.content.Context
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import com.nuvio.tv.R
import com.nuvio.tv.core.downloads.api.DownloadStoragePolicy
import com.nuvio.tv.core.downloads.api.DownloadVolume
import java.io.File

/**
 * The TV's own storage plus every mounted removable drive (a USB stick or disk formatted as portable
 * storage). Each drive is used through its app-specific directory, which needs no storage permission.
 * A drive adopted as internal storage is already part of internal and is not listed twice.
 */
internal class AndroidDownloadVolumes(private val context: Context) {
    data class Mounted(val volume: DownloadVolume, val dir: File)

    fun list(): List<Mounted> {
        val internalDir = File(context.filesDir, "downloads")
        val out = mutableListOf(mounted(DownloadStoragePolicy.INTERNAL_ID, context.getString(R.string.downloads_storage_internal), false, internalDir))
        val storage = context.getSystemService(StorageManager::class.java)
        context.getExternalFilesDirs(null).filterNotNull().forEach { root ->
            val removable = runCatching { Environment.isExternalStorageRemovable(root) }.getOrDefault(false)
            val state = runCatching { Environment.getExternalStorageState(root) }.getOrNull()
            if (!removable || state != Environment.MEDIA_MOUNTED) return@forEach
            val sv = runCatching { storage?.getStorageVolume(root) }.getOrNull()
            val id = "vol:" + (sv?.uuid ?: root.absolutePath.hashCode().toString())
            val label = sv?.getDescription(context)?.takeIf { it.isNotBlank() } ?: context.getString(R.string.downloads_storage_usb)
            out += mounted(id, label, true, File(root, "downloads"))
        }
        return out
    }

    fun directoryFor(volumeId: String): File? = list().firstOrNull { it.volume.id == volumeId }?.dir

    fun freeBytes(dir: File): Long = runCatching {
        dir.mkdirs()
        StatFs(dir.path).availableBytes
    }.getOrDefault(0L)

    private fun mounted(id: String, label: String, removable: Boolean, dir: File): Mounted {
        val stat = runCatching { dir.mkdirs(); StatFs(dir.path) }.getOrNull()
        return Mounted(DownloadVolume(id, label, removable, stat?.availableBytes ?: 0L, stat?.totalBytes ?: 0L), dir)
    }
}
