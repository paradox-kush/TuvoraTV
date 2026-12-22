package com.nuvio.tv.updater

import android.app.Application
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.nuvio.tv.BuildConfig
import java.io.FileNotFoundException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** TUVORA-ANDROID-TV-2P: the launch-time update check crashed the app on a box with no free storage. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class UpdatePreferencesFullStorageTest {
    private class BrokenStore(private val error: Exception) : DataStore<Preferences> {
        override val data = flowOf(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            transform(emptyPreferences())
            throw error
        }
    }

    private val full = UpdatePreferences(BrokenStore(FileNotFoundException("open failed: ENOSPC (No space left on device)")))

    @Test
    fun `the launch check survives full storage`() = runTest {
        assertEquals(
            "the channel still resolves",
            UpdateChannel.defaultForVersion(BuildConfig.VERSION_NAME),
            full.getOrInitializeUpdateChannel(),
        )
        full.setLastCheckAtMs(1L)
        assertEquals("the old value stays", 0L, full.lastCheckAtMs.first())
    }

    @Test
    fun `every setting is skipped, not crashed on`() = runTest {
        full.setIgnoredTag("v1")
        full.setRateLimitedUntilEpochSeconds(1L)
        full.setUpdateBannerEnabled(false)
        full.setAutoInstallEnabled(true)
        full.setDownloadedUpdate("v1", "/x.apk")
        full.setAutoInstallNoticeEnabled(false)
        full.setAutoInstalledTag("v1")
        full.setUpdateChannel(UpdateChannel.defaultForVersion(BuildConfig.VERSION_NAME))
        full.setOptimizeDuringInstall(true)
        full.setOptimizedInstallNoticeShown()
    }

    @Test
    fun `cancellation is not swallowed`() {
        val cancelled = UpdatePreferences(BrokenStore(CancellationException("left the screen")))
        assertThrows(CancellationException::class.java) { kotlinx.coroutines.runBlocking { cancelled.setLastCheckAtMs(1L) } }
    }
}
