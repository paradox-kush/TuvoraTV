package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.epg.EpgRegion
import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.IptvClientFactory
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.AuthState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Regression (lane T2, "a failure is never drawn as empty"): three IPTV settings reads turned a failure into an
 * empty list with `getOrDefault(emptyList())`, and the screen then said there was nothing:
 *  - Guide regions: "Available after the first guide sync." when the region read failed;
 *  - Assign guide, step 1: "No channel in this playlist matches …" when the lineup could not be read;
 *  - Assign guide, step 2: "No guide channel matches …" when the guide could not be read.
 * Each now ends Failed (the screen says so and offers a retry); an empty answer stays Empty.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class XtreamSettingsFailureNotEmptyTest {
    @get:Rule val main = MainDispatcherRule()

    private val account = XtreamAccount(
        id = "http://settings.invalid|u", name = "Acme", baseUrl = "http://settings.invalid", username = "u", password = "p",
    )
    private val epgMirror = mockk<com.nuvio.tv.core.epg.EpgMirrorRepository>(relaxed = true)
    private val matchIndex = mockk<com.nuvio.tv.core.iptv.match.XtreamMatchIndex>(relaxed = true) {
        every { buildProgress } returns MutableStateFlow(emptyMap())
    }
    private val xmltv = mockk<com.nuvio.tv.core.iptv.epg.XmltvClient>(relaxed = true)
    private val realSink = BoundedLoad.sink

    @Before
    fun setUp() {
        BoundedLoad.sink = { _, _ -> }
    }

    @After
    fun tearDown() {
        BoundedLoad.sink = realSink
    }

    private fun vm(): XtreamSettingsViewModel {
        val store = mockk<com.nuvio.tv.data.local.XtreamAccountStore>(relaxed = true) { every { accounts } returns MutableStateFlow(listOf(account)) }
        val factory = mockk<IptvClientFactory>(relaxed = true)
        val refresher = mockk<com.nuvio.tv.core.iptv.ManagedInfoRefresher>(relaxed = true) {
            every { infosNow(any()) } returns emptyMap()
            every { infosFlow(any()) } returns flowOf(emptyMap())
        }
        val profiles = mockk<ProfileManager>(relaxed = true) { every { activeProfileId } returns MutableStateFlow(1) }
        val auth = mockk<com.nuvio.tv.core.auth.AuthManager>(relaxed = true) {
            every { authState } returns MutableStateFlow<AuthState>(AuthState.SignedOut)
            every { isAuthenticated } returns false
        }
        val failover = mockk<com.nuvio.tv.core.iptv.PlaylistServerFailover>(relaxed = true) { every { version } returns MutableStateFlow(0L) }
        val resolver = mockk<com.nuvio.tv.core.iptv.match.XtreamTmdbResolver>(relaxed = true) { every { indexing } returns MutableStateFlow(emptySet()) }
        return XtreamSettingsViewModel(
            store, mockk(relaxed = true), mockk(relaxed = true), factory, mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), resolver, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), matchIndex,
            epgMirror, mockk(relaxed = true), auth, failover, refresher, profiles, mockk(relaxed = true),
            com.nuvio.tv.ui.screens.iptv.PlaylistDetailsRequests(),
            xmltv,
            mockk(relaxed = true),
        )
    }

    @Test
    fun `a guide region read that fails is Failed not the empty first-sync state`() = runTest(main.dispatcher) {
        coEvery { epgMirror.availableRegions() } throws IOException("db locked")
        val vm = vm()
        runCurrent()

        assertEquals("the region load ended Failed (the picker offers Retry)", LoadStatus.Failed(timedOut = false), vm.epgRegionsLoad.value)
        assertTrue("no regions invented", vm.epgRegions.value.isEmpty())
    }

    @Test
    fun `retrying the guide regions after a failure loads them`() = runTest(main.dispatcher) {
        coEvery { epgMirror.availableRegions() } throws IOException("db locked")
        val vm = vm()
        runCurrent()
        val uk = EpgRegion(name = "United Kingdom", flag = "GB", slugs = setOf("uk"), channelCount = 120)
        coEvery { epgMirror.availableRegions() } returns listOf(uk)
        coEvery { epgMirror.selectedRegions() } returns setOf("United Kingdom")

        vm.refreshEpgRegions()
        runCurrent()

        assertEquals("Retry ends Loaded", LoadStatus.Loaded, vm.epgRegionsLoad.value)
        assertEquals("the regions are shown", listOf(uk), vm.epgRegions.value)
        assertEquals("the saved selection is read", setOf("United Kingdom"), vm.selectedEpgRegions.value)
    }

    @Test
    fun `no guide regions yet is Empty not Failed`() = runTest(main.dispatcher) {
        coEvery { epgMirror.availableRegions() } returns emptyList()
        coEvery { epgMirror.selectedRegions() } returns emptySet()
        val vm = vm()
        runCurrent()

        assertEquals("an empty catalogue keeps the first-sync message", LoadStatus.Empty, vm.epgRegionsLoad.value)
    }

    @Test
    fun `a lineup that cannot be read is not reported as no channel matches`() = runTest(main.dispatcher) {
        coEvery { matchIndex.liveLineup(any()) } throws IOException("index unreadable")
        val vm = vm()
        runCurrent()

        vm.searchGuideAssignChannels(account, "bbc")
        runCurrent()

        val state = vm.uiState.value.guideAssign
        assertTrue("the dialog is told the read failed", state?.channelsFailed == true)
        assertTrue("no channels listed", state?.channels.orEmpty().isEmpty())
    }

    @Test
    fun `a lineup with no match is a plain empty result`() = runTest(main.dispatcher) {
        coEvery { matchIndex.liveLineup(any()) } returns emptyList()
        val vm = vm()
        runCurrent()

        vm.searchGuideAssignChannels(account, "bbc")
        runCurrent()

        assertEquals("an empty lineup is not a failure", false, vm.uiState.value.guideAssign?.channelsFailed)
    }

    @Test
    fun `a guide that cannot be read is not reported as no guide channel matches`() = runTest(main.dispatcher) {
        coEvery { xmltv.guideChannels(any(), any(), any()) } throws IOException("guide unreadable")
        val vm = vm()
        runCurrent()
        val channel = GuideAssignState.Channel(sid = 7, name = "BBC One", current = null, manual = false)

        vm.searchGuideOptions(account, channel, "bbc")
        runCurrent()

        val state = vm.uiState.value.guideAssign
        assertTrue("the dialog is told the guide read failed", state?.optionsFailed == true)

        vm.backFromGuideOptions()
        assertEquals("going back clears the failure", false, vm.uiState.value.guideAssign?.optionsFailed)
    }
}
