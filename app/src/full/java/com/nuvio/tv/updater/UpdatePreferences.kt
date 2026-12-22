package com.nuvio.tv.updater

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import com.nuvio.tv.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.updateDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "update_settings",
    corruptionHandler = ReplaceFileCorruptionHandler { ex ->
        android.util.Log.e("UpdatePreferences", "DataStore corrupted: ${ex.message} — resetting to empty")
        emptyPreferences()
    }
)

@Singleton
class UpdatePreferences internal constructor(
    private val dataStore: DataStore<Preferences>
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.updateDataStore)

    /**
     * TUVORA-ANDROID-TV-2P: a box with no free storage throws on every write, and the update check writes at each
     * launch, so the app crashed right after opening. Nothing here is worth a crash: the write is skipped, the old
     * value stays, and the next check asks again.
     */
    private suspend fun save(transform: suspend (MutablePreferences) -> Unit) {
        try {
            dataStore.edit(transform)
        } catch (error: IOException) {
            android.util.Log.w("UpdatePreferences", "Update setting not saved: ${error.javaClass.simpleName}")
        }
    }

    private val ignoredTagKey = stringPreferencesKey("ignored_release_tag")
    private val lastCheckAtKey = longPreferencesKey("last_check_at_ms")
    private val rateLimitedUntilKey = longPreferencesKey("rate_limited_until_epoch_s")
    private val updateBannerEnabledKey = booleanPreferencesKey("update_banner_enabled")
    private val updateChannelKey = stringPreferencesKey("update_channel")
    private val autoInstallEnabledKey = booleanPreferencesKey("auto_install_enabled")
    private val downloadedTagKey = stringPreferencesKey("downloaded_release_tag")
    private val downloadedApkPathKey = stringPreferencesKey("downloaded_apk_path")
    private val autoInstalledTagKey = stringPreferencesKey("auto_installed_release_tag")
    private val autoInstallNoticeEnabledKey = booleanPreferencesKey("auto_install_notice_enabled")
    private val optimizeDuringInstallKey = booleanPreferencesKey("optimize_during_install")
    private val optimizedInstallNoticeShownKey = booleanPreferencesKey("optimized_install_notice_shown")

    val ignoredTag: Flow<String?> = dataStore.data.map { prefs ->
        prefs[ignoredTagKey]
    }

    val lastCheckAtMs: Flow<Long> = dataStore.data.map { prefs ->
        prefs[lastCheckAtKey] ?: 0L
    }

    /** B175: epoch seconds before which GitHub told us not to ask again (null = not limited). */
    val rateLimitedUntilEpochSeconds: Flow<Long?> = dataStore.data.map { prefs ->
        prefs[rateLimitedUntilKey]
    }

    val updateBannerEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[updateBannerEnabledKey] ?: true
    }

    val updateChannel: Flow<UpdateChannel> = dataStore.data.map { prefs ->
        UpdateChannel.fromStoredValue(prefs[updateChannelKey])
            ?: UpdateChannel.defaultForVersion(BuildConfig.VERSION_NAME)
    }

    val autoInstallEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[autoInstallEnabledKey] ?: false
    }

    /** Release tag and APK path of the update already downloaded, if any, so it survives the app being closed. */
    val downloadedUpdate: Flow<Pair<String, String>?> = dataStore.data.map { prefs ->
        val tag = prefs[downloadedTagKey]
        val path = prefs[downloadedApkPathKey]
        if (tag != null && path != null) tag to path else null
    }

    /** Release the idle job last installed without asking, so the next launch can say the app was updated. */
    val autoInstalledTag: Flow<String?> = dataStore.data.map { prefs ->
        prefs[autoInstalledTagKey]
    }

    val autoInstallNoticeEnabled: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[autoInstallNoticeEnabledKey] ?: true
    }

    /**
     * Whether updates the user installs carry dex metadata, or go through the system installer screen instead. Off by
     * default: an optimized install closes the app with nothing on screen for up to a minute, which reads as a crash.
     */
    val optimizeDuringInstall: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[optimizeDuringInstallKey] ?: false
    }

    /** Whether the user confirmed the notice before an optimized install since the setting was last turned on. */
    val optimizedInstallNoticeShown: Flow<Boolean> = dataStore.data.map { prefs ->
        prefs[optimizedInstallNoticeShownKey] ?: false
    }

    suspend fun setOptimizeDuringInstall(enabled: Boolean) {
        save { prefs ->
            prefs[optimizeDuringInstallKey] = enabled
            // Turning it on again brings the notice back for the next optimized install.
            if (enabled) prefs.remove(optimizedInstallNoticeShownKey)
        }
    }

    suspend fun setOptimizedInstallNoticeShown() {
        save { prefs ->
            prefs[optimizedInstallNoticeShownKey] = true
        }
    }

    suspend fun getOrInitializeUpdateChannel(): UpdateChannel {
        val defaultChannel = UpdateChannel.defaultForVersion(BuildConfig.VERSION_NAME)
        var resolvedChannel = defaultChannel
        save { prefs ->
            resolvedChannel = UpdateChannel.fromStoredValue(prefs[updateChannelKey])
                ?: defaultChannel
            prefs[updateChannelKey] = resolvedChannel.storedValue
        }
        return resolvedChannel
    }

    suspend fun setIgnoredTag(tag: String?) {
        save { prefs ->
            if (tag == null) prefs.remove(ignoredTagKey) else prefs[ignoredTagKey] = tag
        }
    }

    suspend fun setLastCheckAtMs(value: Long) {
        save { prefs ->
            prefs[lastCheckAtKey] = value
        }
    }

    suspend fun setRateLimitedUntilEpochSeconds(value: Long?) {
        save { prefs ->
            if (value == null) prefs.remove(rateLimitedUntilKey) else prefs[rateLimitedUntilKey] = value
        }
    }

    suspend fun setUpdateBannerEnabled(enabled: Boolean) {
        save { prefs ->
            prefs[updateBannerEnabledKey] = enabled
        }
    }

    suspend fun setAutoInstallEnabled(enabled: Boolean) {
        save { prefs ->
            prefs[autoInstallEnabledKey] = enabled
        }
    }

    suspend fun setDownloadedUpdate(tag: String?, apkPath: String?) {
        save { prefs ->
            if (tag == null || apkPath == null) {
                prefs.remove(downloadedTagKey)
                prefs.remove(downloadedApkPathKey)
            } else {
                prefs[downloadedTagKey] = tag
                prefs[downloadedApkPathKey] = apkPath
            }
        }
    }

    suspend fun setAutoInstallNoticeEnabled(enabled: Boolean) {
        save { prefs ->
            prefs[autoInstallNoticeEnabledKey] = enabled
        }
    }

    suspend fun setAutoInstalledTag(tag: String?) {
        save { prefs ->
            if (tag == null) prefs.remove(autoInstalledTagKey) else prefs[autoInstalledTagKey] = tag
        }
    }

    suspend fun setUpdateChannel(channel: UpdateChannel) {
        save { prefs ->
            prefs[updateChannelKey] = channel.storedValue
            prefs.remove(ignoredTagKey)
        }
    }
}
