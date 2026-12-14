package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.iptv.IptvClientFactory
import com.nuvio.tv.core.iptv.XtreamItemRegistry
import com.nuvio.tv.core.iptv.XtreamLivePlaylist
import com.nuvio.tv.core.iptv.overlay.ChannelSortMode
import com.nuvio.tv.core.iptv.overlay.LiveListPrefs
import com.nuvio.tv.core.iptv.overlay.OverlaySnapshot
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.XtreamLiveStore
import com.nuvio.tv.domain.repository.LibraryRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Regression for TUVORA-ANDROID-TV-S (TV 1.30.1, fatal): the guide crashed on open with
 * `NullPointerException ... LinkedHashMap.keySet()` for anyone whose saved channel sort was not the default.
 *
 * viewModelScope runs on Dispatchers.Main.immediate and the overlay snapshot is a StateFlow, so the init-block
 * overlay collector receives its first emission INLINE, during construction. A non-default sort takes the
 * "re-cap the All channels list" branch, which touched `channelsCache` — declared further down the class, so
 * still JVM-null at that moment. An unconfined Main reproduces the inline emission exactly; on the old field
 * order the collector throws before it publishes the prefs (and runTest also reports the uncaught NPE).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveGuideInitOrderTest {
    @get:Rule val main = MainDispatcherRule(UnconfinedTestDispatcher())

    private fun guide(prefs: LiveListPrefs): XtreamLiveGuideViewModel {
        val profiles = mockk<ProfileManager>(relaxed = true) { every { activeProfileId } returns MutableStateFlow(1) }
        val overlay = mockk<com.nuvio.tv.core.iptv.overlay.IptvOverlayRepository>(relaxed = true) {
            every { uiState } returns MutableStateFlow(OverlaySnapshot(listPrefs = prefs))
        }
        val mirror = mockk<com.nuvio.tv.core.epg.EpgMirrorRepository>(relaxed = true) {
            every { programmesCommitted } returns MutableSharedFlow()
        }
        return XtreamLiveGuideViewModel(
            clientFactory = mockk<IptvClientFactory>(relaxed = true),
            registry = XtreamItemRegistry(),
            liveStore = mockk<XtreamLiveStore>(relaxed = true) { every { recents } returns flowOf(emptyList()) },
            livePlaylist = XtreamLivePlaylist(),
            profileManager = profiles,
            libraryRepository = mockk<LibraryRepository>(relaxed = true) { every { libraryItems } returns flowOf(emptyList()) },
            epgMirror = mirror,
            contentDb = mockk(relaxed = true),
            catchUp = mockk(relaxed = true),
            matchIndex = mockk(relaxed = true),
            xmltv = mockk<com.nuvio.tv.core.iptv.epg.XmltvClient>(relaxed = true) {
                every { guideCommitted } returns MutableSharedFlow()
            },
            overlayRepository = overlay,
            pinSuggestions = mockk(relaxed = true),
            accountStore = mockk<com.nuvio.tv.data.local.XtreamAccountStore>(relaxed = true) {
                every { accounts } returns flowOf(emptyList())
            },
        )
    }

    @Test
    fun `a saved non-default channel sort is applied during construction without crashing`() = runTest(main.dispatcher) {
        val saved = LiveListPrefs(channelSort = ChannelSortMode.ALPHABETICAL)

        val vm = guide(saved)

        // Read straight after the constructor, with no scheduler drain: this is the inline first emission.
        assertEquals(
            "the overlay collector's first (inline) emission published the saved sort",
            saved,
            vm.uiState.value.listPrefs,
        )
    }
}
