package com.nuvio.tv.core.sources

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*


@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DeviceSourceEngineTest {
    private inline fun assertFails(block: () -> Unit) { var failed = false; try { block() } catch (_: Throwable) { failed = true }; assertTrue(failed) }
    private inline fun <reified T: Throwable> assertFailsWith(block: () -> Unit) {
        var thrown: Throwable? = null
        try { block() } catch (e: Throwable) { thrown = e }
        assertTrue(thrown is T)
    }

    private val source = DeviceSourceDescriptor("source", "iptv", "frozen-playlist-key", "My IPTV", true, 1)
    private val json = Json { encodeDefaults = true }
    private class Memory(var value: String? = null) : DevicePreferenceStorage {
        var fail = false
        override fun read() = value
        override fun write(value: String) { if (fail) error("disk full"); this.value = value }
    }
    private fun cached(values: List<DevicePreferenceValue> = emptyList()) = Memory(json.encodeToString(DevicePreferenceDisk(
        binding = SavedDeviceBinding("setup", "Phone", "secret"), cursor = 0,
        sources = mapOf(1 to listOf(source)), values = values)))
    private fun engine(memory: Memory, local: Boolean = false, rpc: suspend (String, JsonObject) -> JsonElement = { _, _ -> error("offline") }): DeviceSourceEngine {
        var ids = 0
        return DeviceSourceEngine(memory, rpc, { "id-${++ids}" }, { "new-secret" }, { 1_000L }, "android", local)
    }
    private fun page() = json.encodeToJsonElement(DevicePreferencePage(false,1,0,0,false,emptyList()))

    @Test fun upgradeRegistersAutomaticallyEvenWhenOtherDevicesHaveSavedSettings() = runTest {
        val disk = Memory()
        var creates = 0
        val device = DeviceSourceEngine(disk, { name, _ -> when (name) {
            "device_sources_list" -> json.encodeToJsonElement(listOf(source))
            "device_setups_list" -> json.encodeToJsonElement(listOf(DeviceSetupSummary("other", "Other TV", "tv", 1, 0, "")))
            "device_setup_create" -> { creates++; json.encodeToJsonElement(DeviceSetupResult("created", 1)) }
            "device_preferences_read" -> page()
            else -> error(name)
        } }, { "automatic-id" }, { "automatic-secret" }, { 1000L }, "android",
            automaticSetupName = "OS device name", existingInstallation = true)
        device.refresh(1)
        assertEquals("ready", device.state.value.mode)
        assertEquals("OS device name", device.state.value.disk.binding?.label)
        assertEquals(1, creates)
        device.refresh(1)
        assertEquals(1, creates)
        assertTrue(device.allows(1, "iptv", source.sourceRef))
    }

    // Owner decision 2026-11-02: a new device never asks. It uses the account's sources; restoring another
    // device's setup stays available under "Sources on this device".
    @Test fun freshInstallWithSavedSetupsStillSetsItselfUpWithoutAsking() = runTest {
        var creates = 0
        val device = DeviceSourceEngine(Memory(), { name, _ -> when (name) {
            "device_sources_list" -> json.encodeToJsonElement(listOf(source))
            "device_setups_list" -> json.encodeToJsonElement(listOf(DeviceSetupSummary("other", "Other TV", "tv", 1, 0, "")))
            "device_setup_create" -> { creates++; json.encodeToJsonElement(DeviceSetupResult("created", 1)) }
            "device_preferences_read" -> page()
            else -> error(name)
        } }, { "id" }, { "secret" }, { 1000L }, "android",
            automaticSetupName = "OS device name", existingInstallation = false)
        device.refresh(1)
        assertEquals("ready", device.state.value.mode)
        assertEquals(1, creates)
        assertEquals("OS device name", device.state.value.disk.binding?.label)
        assertTrue(device.allows(1, "iptv", source.sourceRef))
    }

    @Test fun freshAccountWithoutSavedSetupsRegistersWithoutASetupScreen() = runTest {
        val device = DeviceSourceEngine(Memory(), { name, _ -> when (name) {
            "device_sources_list" -> json.encodeToJsonElement(listOf(source))
            "device_setups_list" -> JsonArray(emptyList())
            "device_setup_create" -> json.encodeToJsonElement(DeviceSetupResult("created", 1))
            "device_preferences_read" -> page()
            else -> error(name)
        } }, { "id" }, { "secret" }, { 1000L }, "android",
            automaticSetupName = "OS device name")
        device.refresh(1)
        assertEquals("ready", device.state.value.mode)
    }

    @Test fun failedAutomaticRegistrationRetriesThePersistedIdentity() = runTest {
        val ids = mutableListOf<String>()
        var sequence = 0
        val device = DeviceSourceEngine(Memory(), { name, args -> when (name) {
            "device_sources_list" -> json.encodeToJsonElement(listOf(source))
            "device_setups_list" -> JsonArray(emptyList())
            "device_setup_create" -> {
                ids += args["p_setup"]!!.jsonPrimitive.content
                if (ids.size == 1) error("connection lost")
                json.encodeToJsonElement(DeviceSetupResult("created", 1))
            }
            "device_preferences_read" -> page()
            else -> error(name)
        } }, { "id-${++sequence}" }, { "secret" }, { 1000L }, "android",
            automaticSetupName = "OS device name")
        device.refresh(1)
        assertEquals("select", device.state.value.mode)
        device.refresh(1)
        assertEquals("ready", device.state.value.mode)
        assertEquals(listOf("id-1", "id-1"), ids)
    }

    @Test fun automaticBootstrapNeverResetsAnExistingOffChoice() = runTest {
        val disk = cached(listOf(DevicePreferenceValue(1, source.sourceId, false, 0)))
        val device = DeviceSourceEngine(disk, { name, _ -> when (name) {
            "device_sources_list" -> json.encodeToJsonElement(listOf(source))
            "device_setups_list" -> JsonArray(emptyList())
            "device_preferences_read" -> page()
            else -> error("Must not create another setup: $name")
        } }, { "new-id" }, { "secret" }, { 1000L }, "android",
            automaticSetupName = "OS device name", existingInstallation = true)
        device.refresh(1)
        assertEquals("setup", device.state.value.disk.binding?.id)
        assertFalse(device.allows(1, "iptv", source.sourceRef))
    }

    @Test fun unreadableStorageNeverAutomaticallyCreatesDefaultChoices() = runTest {
        val device = DeviceSourceEngine(Memory("not-json"), { name, _ -> when (name) {
            "device_sources_list" -> json.encodeToJsonElement(listOf(source))
            "device_setups_list" -> JsonArray(emptyList())
            else -> error("Must require recovery: $name")
        } }, { "id" }, { "secret" }, { 1000L }, "android",
            automaticSetupName = "OS device name", existingInstallation = true)
        device.refresh(1)
        assertEquals(null, device.state.value.disk.binding)
        assertFalse(device.allows(1, "iptv", source.sourceRef))
    }

    @Test fun firstSetupMakesExistingProfileSourcesAvailableWithoutAnotherProfileLoad() = runTest {
        val disk = Memory()
        val profilesRead = mutableListOf<Int>()
        val device = engine(disk) { name, args -> when (name) {
            "device_sources_list" -> {
                profilesRead += args["p_profile"]!!.jsonPrimitive.int
                json.encodeToJsonElement(listOf(source.copy(storageProfile = 2)))
            }
            "device_setups_list" -> JsonArray(emptyList())
            "device_setup_create" -> json.encodeToJsonElement(DeviceSetupResult("created", 1))
            "device_preferences_read" -> page()
            else -> error("Unexpected RPC: $name")
        } }
        device.refresh(2)
        assertEquals("select", device.state.value.mode)
        assertFalse(device.allows(2, "iptv", source.sourceRef))
        device.select("This phone", profile = 2)
        assertEquals("ready", device.state.value.mode)
        assertTrue(device.allows(2, "iptv", source.sourceRef))
        assertEquals(listOf(2, 2), profilesRead)
        assertTrue(engine(disk).allows(2, "iptv", source.sourceRef))
    }

    @Test fun iptvOffIsDurableAndIsolatedFromAnotherDeviceAndProfile() {
        val first = cached(); val phone = engine(first); val tv = engine(cached())
        phone.setChoice(1, source.sourceId, false)
        assertFalse(phone.allows(1,"iptv",source.sourceRef))
        assertTrue(tv.allows(1,"iptv",source.sourceRef))
        assertFalse(engine(first).allows(1,"iptv",source.sourceRef))
        assertFalse("Unloaded profile cannot start discovery", phone.allows(2,"iptv",source.sourceRef))
        assertTrue(phone.state.value.disk.sources[1]!!.single().accountEnabled)
    }

    @Test fun failedDiskWriteCannotAcknowledgeASourceChoice() {
        val disk = cached(); val device = engine(disk); disk.fail = true
        assertFails { device.setChoice(1,source.sourceId,false) }
        assertTrue(device.allows(1,"iptv",source.sourceRef))
        assertTrue(device.state.value.disk.pending.isEmpty())
    }

    @Test fun lostAcknowledgementRetriesTheSameImmutableMutation() = runTest {
        val disk = cached(); val writes = mutableListOf<JsonObject>(); var failed = false
        val device = engine(disk) { name, args ->
            when(name) {
                "device_preferences_read" -> page()
                "device_preference_write" -> {
                    writes += args
                    if (!failed) { failed = true; error("connection closed after commit") }
                    json.encodeToJsonElement(DevicePreferenceWriteResult(true,false,1))
                }
                else -> error("unexpected RPC")
            }
        }
        device.setChoice(1,source.sourceId,false)
        device.refresh(1,false,false)
        assertEquals(1,device.state.value.disk.pending.size)
        device.refresh(1,false,false)
        assertEquals(2,writes.size)
        assertEquals(writes[0],writes[1])
        assertTrue(device.state.value.disk.pending.isEmpty())
        assertFalse(device.allows(1,"iptv",source.sourceRef))
    }

    @Test fun sourceDisabledDuringDiscoveryCancelsInFlightWork() = runTest {
        val device = engine(cached())
        val request = async { device.guarded(1,"iptv",source.sourceRef) { awaitCancellation() } }
        runCurrent()
        device.setChoice(1,source.sourceId,false)
        runCurrent()
        assertTrue(request.isCancelled)
        assertFailsWith<CancellationException> { request.await() }
    }

    @Test fun staleEnableConflictCannotUndoSavedOff() = runTest {
        val device = engine(cached()) { name, _ -> when(name) {
            "device_preferences_read" -> page()
            "device_preference_write" -> json.encodeToJsonElement(DevicePreferenceWriteResult(false,false,8,"revision_conflict"))
            else -> error("unexpected RPC")
        } }
        device.setChoice(1,source.sourceId,true)
        device.refresh(1,false,false)
        assertFalse(device.allows(1,"iptv",source.sourceRef))
        assertTrue(device.state.value.disk.pending.single().conflict)
    }

    @Test fun addonBaseUrlAndManifestShareTheSameDeviceChoice() {
        val disk = cached()
        disk.value = json.encodeToString(DevicePreferenceDisk(binding = SavedDeviceBinding("setup","TV","secret"), cursor = 0,
            sources = mapOf(1 to listOf(source.copy(kind = "addon", sourceRef = "https://addon.example/config/manifest.json")))))
        val device = engine(disk)
        device.setChoice(1,source.sourceId,false)
        assertFalse(device.allowsAddonRequest(1,"https://addon.example/config"))
        assertFalse(device.allowsAddonRequest(1,"https://addon.example/config/catalog/movie/top.json"))
        assertTrue(device.allowsAddonRequest(1,"https://addon.example/config-other/manifest.json"))
        assertEquals("https://addon.example/config?token=A",DeviceSourcePolicy.addonReference("https://addon.example/config/manifest.json?token=A"))
    }

    @Test fun reconnectWithNoLocalWorkMakesNoRequest() = runTest {
        var requests = 0
        val device = engine(cached()) { _, _ -> requests++; error("Must not request") }
        device.refresh(1,false,false)
        assertEquals(0,requests)
        assertFalse(DevicePreferenceRefreshPolicy.hasLocalWork(false,false,false))
        assertTrue(DevicePreferenceRefreshPolicy.hasLocalWork(false,true,false))
        assertTrue(DevicePreferenceRefreshPolicy.hasLocalWork(false,false,true))
    }

    @Test fun profileSwapSnapshotRefreshesSourceIdentityMappings() = runTest {
        val moved = source.copy(sourceId = "moved-source",sourceRef = "moved-playlist")
        val device = engine(cached()) { name, _ -> when(name) {
            "device_preferences_read" -> json.encodeToJsonElement(DevicePreferencePage(true,1,2,2,false,
                listOf(DevicePreferenceValue(1,moved.sourceId,false,2))))
            "device_sources_list" -> json.encodeToJsonElement(listOf(moved))
            else -> error("unexpected RPC")
        } }
        device.refresh(1,false,true)
        assertEquals(moved,device.state.value.disk.sources[1]!!.single())
        assertFalse(device.allows(1,"iptv",moved.sourceRef))
    }

    @Test fun corruptStorageFailsClosedRatherThanEnablingSources() {
        val device = engine(Memory("broken"))
        assertEquals("storage_error",device.state.value.mode)
        assertFalse(device.allows(1,"iptv",source.sourceRef))
    }

    // Sentry DESKTOP-5/6/7 (B337): the guest source list is committed from a screen effect, and a failed protected-storage
    // write threw out of it (TV caught it at the call site; Desktop crashed). Old code: localSources rethrew.
    @Test fun aGuestSourceListThatCannotBeSavedIsReportedNotThrown() {
        val disk = Memory()
        val guest = engine(disk,local = true)
        guest.startLocal()
        disk.fail = true
        guest.localSources(1,listOf(source))
        assertEquals("the failed save is shown",DeviceSourceEngine.LOCAL_SAVE_FAILED,guest.state.value.message)
        assertEquals("sources stay usable for this session","local",guest.state.value.mode)
        assertTrue(guest.allows(1,"iptv",source.sourceRef))
        assertEquals("kept in memory",listOf(source.sourceId),guest.state.value.disk.sources[1]!!.map { it.sourceId })
        disk.fail = false
        guest.localSources(1,listOf(source)) // The next emission retries the same list.
        assertNull("cleared once saved",guest.state.value.message)
        assertTrue("the retried list reached storage",disk.value!!.contains(source.sourceRef))
    }

    @Test fun guestChoicesSurviveEmptyStartupListsAndFreshUiIds() {
        val addon = source.copy(sourceId = "addon-id",kind = "addon",sourceRef = "https://guest.example/manifest.json")
        val disk = Memory(json.encodeToString(DevicePreferenceDisk(sources = mapOf(1 to listOf(source,addon)))))
        val before = engine(disk,local = true)
        before.setChoice(1,source.sourceId,false)
        before.setChoice(1,addon.sourceId,false)
        before.localSources(1,emptyList()) // DataStore's initial value before the real source list arrives.
        assertFalse(before.allows(1,"iptv",source.sourceRef))
        assertFalse(before.allowsAddonRequest(1,"https://guest.example/catalog/movie/top.json"))
        val restarted = engine(disk,local = true)
        restarted.localSources(1,listOf(source.copy(sourceId = "new-ui-id"),addon.copy(sourceId = "new-addon-ui-id")))
        assertEquals(listOf(source.sourceId,addon.sourceId),restarted.state.value.disk.sources[1]!!.map { it.sourceId })
        assertFalse(restarted.allows(1,"iptv",source.sourceRef))
        assertFalse(restarted.allowsAddonRequest(1,addon.sourceRef))
        restarted.setChoice(1,source.sourceId,true)
        assertTrue(restarted.allows(1,"iptv",source.sourceRef))
        assertFalse(restarted.allowsAddonRequest(1,addon.sourceRef))
    }

    @Test fun configuredAddonsOnTheSameHostKeepIndependentChoices() {
        val root = source.copy(sourceId = "root",kind = "addon",sourceRef = "https://addon.example")
        val path = root.copy(sourceId = "path",sourceRef = "https://addon.example/config")
        val query = root.copy(sourceId = "query",sourceRef = "https://addon.example?token=B")
        val disk = Memory(json.encodeToString(DevicePreferenceDisk(binding = SavedDeviceBinding("setup","Phone","secret"),
            cursor = 0,sources = mapOf(1 to listOf(root,path,query)))))
        val device = engine(disk)
        device.setChoice(1,root.sourceId,false)
        assertFalse(device.allowsAddonRequest(1,root.sourceRef + "/manifest.json"))
        assertTrue(device.allowsAddonRequest(1,path.sourceRef + "/manifest.json"))
        assertTrue(device.allowsAddonRequest(1,path.sourceRef + "/catalog/movie/top.json"))
        assertTrue(device.allowsAddonRequest(1,"https://addon.example/catalog/movie/top.json?token=B"))
        device.setChoice(1,query.sourceId,false)
        assertFalse(device.allowsAddonRequest(1,"https://addon.example/stream/movie/id.json?token=B"))
        assertTrue(device.allowsAddonRequest(1,path.sourceRef + "/catalog/movie/top.json"))
    }

    // --- B224 / B171: typed refusal, verify + inspect access, storage re-read ---------------------------

    private suspend fun refusalOf(device: DeviceSourceEngine, ref: String, access: DeviceSourceAccess = DeviceSourceAccess.DISCOVERY): SourceDisabledOnDeviceException? =
        try { device.guarded(1, "iptv", ref, access) { "ran" }; null } catch (e: SourceDisabledOnDeviceException) { e }

    @Test fun refusalIsATypedCancellationCarryingKindAndModeOnly() = runTest {
        val refusals = mutableListOf<Pair<String, String>>()
        val device = DeviceSourceEngine(Memory("broken"), { _, _ -> error("offline") }, { "id" }, { "s" }, { 1_000L }, "tv",
            onRefused = { kind, mode, _ -> refusals += kind to mode })
        val failure = refusalOf(device, source.sourceRef)
        assertNotNull("typed refusal", failure)
        assertEquals("kind", "iptv", failure!!.kind)
        assertEquals("mode", "storage_error", failure.mode)
        assertEquals("exactly one line per refusal, no host or id", listOf("iptv" to "storage_error"), refusals)
        // Only now a second, separate refusal: it must be a cancellation to structured concurrency, not a failure.
        // Existing cancellation handling keeps working: structured concurrency treats it as cancellation.
        val scoped = async { device.guarded(1, "iptv", source.sourceRef) { "ran" } }
        runCurrent()
        assertTrue("cancelled, not failed", scoped.isCancelled)
    }

    @Test fun addTimeVerifyRunsForAnUnsavedPlaylistWhileTheEngineIsNotReady() = runTest {
        for (memory in listOf(Memory("broken"), Memory())) { // storage_error, and loading (no binding yet)
            val device = engine(memory)
            assertFalse(device.state.value.ready)
            assertNotNull("discovery stays closed", refusalOf(device, "brand-new-playlist"))
            assertNull("verify may run", refusalOf(device, "brand-new-playlist", DeviceSourceAccess.VERIFY))
            assertFalse("verifying never makes the source usable", device.allows(1, "iptv", "brand-new-playlist"))
        }
    }

    @Test fun verifyStillRefusesASourceThisDeviceKnowsToBeOff() = runTest {
        val device = engine(cached(listOf(DevicePreferenceValue(1, source.sourceId, false, 1))))
        assertNotNull(refusalOf(device, source.sourceRef, DeviceSourceAccess.VERIFY))
    }

    @Test fun inspectionReadsADisabledSourceButDiscoveryStaysClosedAndNothingChanges() = runTest {
        val device = engine(cached(listOf(DevicePreferenceValue(1, source.sourceId, false, 1))))
        val before = device.state.value
        assertNull("inspection runs", refusalOf(device, source.sourceRef, DeviceSourceAccess.INSPECT))
        assertNotNull("discovery still refused", refusalOf(device, source.sourceRef))
        assertFalse(device.allows(1, "iptv", source.sourceRef))
        assertFalse(device.choice(1, source.sourceId))
        assertEquals("inspection cannot enable or alter anything", before.disk, device.state.value.disk)
        assertEquals(before.availabilityEpoch, device.state.value.availabilityEpoch)
    }

    @Test fun storageThatFailedAtStartupIsReadAgainOnRefreshInsteadOfStayingBrokenUntilRelaunch() = runTest {
        val memory = Memory("broken")
        val device = engine(memory)
        assertEquals("storage_error", device.state.value.mode)
        device.refresh(1, false, false)
        assertEquals("still unreadable: stays closed", "storage_error", device.state.value.mode)
        assertFalse(device.allows(1, "iptv", source.sourceRef))
        memory.value = cached().value // the keystore became readable
        device.refresh(1, false, false)
        assertEquals("ready", device.state.value.mode)
        assertNull(device.state.value.message)
        assertTrue(device.allows(1, "iptv", source.sourceRef))
    }

    @Test fun inspectingAndVerifyingScopesCarryTheirAccessKind() = runTest {
        assertNull(kotlin.coroutines.coroutineContext[DeviceSourceAccessElement])
        assertEquals(DeviceSourceAccess.INSPECT, DeviceSources.inspecting { kotlin.coroutines.coroutineContext[DeviceSourceAccessElement]?.access })
        assertEquals(DeviceSourceAccess.VERIFY, DeviceSources.verifying { kotlin.coroutines.coroutineContext[DeviceSourceAccessElement]?.access })
    }

    @Test fun refusalNamesWhoTurnedTheSourceOff() = runTest {
        val accountOff = source.copy(accountEnabled = false)
        val memory = Memory(json.encodeToString(DevicePreferenceDisk(binding = SavedDeviceBinding("setup", "Phone", "secret"), cursor = 0, sources = mapOf(1 to listOf(accountOff)))))
        assertEquals(RefusalScope.ACCOUNT, refusalOf(engine(memory), source.sourceRef, DeviceSourceAccess.VERIFY)!!.scope)
        val here = engine(cached(listOf(DevicePreferenceValue(1, source.sourceId, false, 1))))
        assertEquals(RefusalScope.DEVICE, refusalOf(here, source.sourceRef, DeviceSourceAccess.VERIFY)!!.scope)
    }

    @Test fun signInThatNeverSettlesRefusesAfterTheWaitAndASettledOneProceeds() = runTest {
        val neverSettles = kotlinx.coroutines.flow.MutableStateFlow<com.nuvio.tv.domain.model.AuthState>(com.nuvio.tv.domain.model.AuthState.Loading)
        val waiting = async { awaitAuthSettled(neverSettles) }
        testScheduler.advanceTimeBy(AUTH_SETTLE_TIMEOUT_MS - 1)
        runCurrent()
        assertFalse("still waiting just inside the limit", waiting.isCompleted)
        testScheduler.advanceTimeBy(2)
        runCurrent()
        assertFalse("refused once the wait is over", waiting.await())
        val settlesLater = kotlinx.coroutines.flow.MutableStateFlow<com.nuvio.tv.domain.model.AuthState>(com.nuvio.tv.domain.model.AuthState.Loading)
        val second = async { awaitAuthSettled(settlesLater) }
        testScheduler.advanceTimeBy(3_000)
        settlesLater.value = com.nuvio.tv.domain.model.AuthState.SignedOut
        runCurrent()
        assertTrue("proceeds as soon as sign-in settles", second.await())
    }

    // B188: a sign-in failure and a timeout used to read the same ("Could not reach your account"), and one 12 s
    // timeout wrapped every call, so slow-but-working calls added up to a false timeout.
    private fun engineFailingWith(error: Exception): DeviceSourceEngine {
        val memory = cached()
        return DeviceSourceEngine(memory, { _, _ -> throw error }, { "id" }, { "secret" }, { 1_000L }, "android")
    }

    @Test fun signedOutIsNotReportedAsUnreachable() = runTest {
        for (code in listOf(401, 403)) {
            val device = engineFailingWith(com.nuvio.tv.ui.screens.account.restException(code))
            device.refresh(1)
            assertEquals("HTTP $code", DeviceSourceFailure.SIGNED_OUT, device.state.value.failure)
        }
    }

    @Test fun anOrdinaryNetworkErrorIsStillUnreachable() = runTest {
        val device = engineFailingWith(java.io.IOException("connection lost"))
        device.refresh(1)
        assertEquals(DeviceSourceFailure.UNREACHABLE, device.state.value.failure)
    }

    @Test fun aSlowCallIsReportedAsATimeoutNotAsUnreachable() = runTest {
        val device = DeviceSourceEngine(cached(), { _, _ -> kotlinx.coroutines.delay(60_000); JsonNull }, { "id" }, { "secret" }, { 1_000L }, "android")
        device.refresh(1)
        assertEquals(DeviceSourceFailure.TIMED_OUT, device.state.value.failure)
        assertFalse(device.state.value.busy)
    }

    @Test fun eachCallGetsItsOwnTimeoutSoSlowButWorkingCallsDoNotAddUp() = runTest {
        // Three calls at 5 s each = 15 s: fine per call, over the old single 12 s budget.
        val device = DeviceSourceEngine(cached(), { name, _ ->
            kotlinx.coroutines.delay(5_000)
            when (name) {
                "device_sources_list" -> json.encodeToJsonElement(listOf(source))
                "device_setups_list" -> JsonArray(emptyList())
                "device_preferences_read" -> page()
                else -> error(name)
            }
        }, { "id" }, { "secret" }, { 1_000L }, "android")
        device.refresh(1)
        assertEquals("ready", device.state.value.mode)
        assertNull(device.state.value.failure)
        assertNull("no failure message either", device.state.value.message)
    }

    @Test fun aSuccessfulRefreshClearsTheLastFailure() = runTest {
        var fail = true
        val device = DeviceSourceEngine(cached(), { name, _ ->
            if (fail) throw java.io.IOException("down")
            when (name) {
                "device_sources_list" -> json.encodeToJsonElement(listOf(source))
                "device_setups_list" -> JsonArray(emptyList())
                else -> page()
            }
        }, { "id" }, { "secret" }, { 1_000L }, "android")
        device.refresh(1)
        assertEquals(DeviceSourceFailure.UNREACHABLE, device.state.value.failure)
        fail = false
        device.refresh(1)
        assertNull(device.state.value.failure)
    }

    /** TV-J: Main serialised a `device_*` RPC body because refresh ran its calls on the caller's (Compose Main) dispatcher. */
    @Test fun refreshRunsItsCallsAndCommitsOnTheEnginesCallContextNotTheCallers() = runTest {
        val io = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler, name = "engine-io")
        val callerInterceptor = coroutineContext[kotlin.coroutines.ContinuationInterceptor]
        val seen = mutableListOf<kotlin.coroutines.ContinuationInterceptor?>()
        val device = DeviceSourceEngine(cached(), { name, _ ->
            seen += kotlinx.coroutines.currentCoroutineContext()[kotlin.coroutines.ContinuationInterceptor]
            when (name) {
                "device_sources_list" -> json.encodeToJsonElement(listOf(source))
                "device_setups_list" -> JsonArray(emptyList())
                else -> page()
            }
        }, { "id" }, { "secret" }, { 1_000L }, "tv", callContext = io)
        device.refresh(1)
        assertEquals("ready", device.state.value.mode)
        assertTrue("the refresh made its calls", seen.isNotEmpty())
        assertTrue("every call ran on the engine's context", seen.all { it === io })
        assertFalse("no call ran on the caller's dispatcher", seen.any { it === callerInterceptor })
    }

    /**
     * TV-G / TV-19: a commit seals through the Android keystore and fsyncs prefs; dialog buttons ran setChoice,
     * resolve, startLocal and select's first commit on Main. Every storage write must run on the engine's context.
     * Red on the old code: offMain did not exist, and select committed on the caller's thread before refresh switched.
     */
    @Test fun dialogMutationsCommitOnTheEnginesCallContextNotTheCallers() = runTest {
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "engine-io") }
        val io = executor.asCoroutineDispatcher()
        try {
            val writers = java.util.Collections.synchronizedList(mutableListOf<String>())
            val memory = object : DevicePreferenceStorage {
                var value: String? = cached().value
                override fun read() = value
                override fun write(value: String) { writers += Thread.currentThread().name; this.value = value }
            }
            val device = DeviceSourceEngine(memory, { name, _ ->
                when (name) {
                    "device_sources_list" -> json.encodeToJsonElement(listOf(source))
                    "device_setups_list" -> JsonArray(emptyList())
                    else -> page()
                }
            }, { "id" }, { "secret" }, { 1_000L }, "tv", callContext = io)
            device.refresh(1)
            writers.clear()

            device.offMain { setChoice(1, source.sourceId, false) }
            device.offMain { resolve(1, source.sourceId, true) }
            device.select("This TV", profile = 1)

            assertTrue("the mutations wrote storage", writers.isNotEmpty())
            assertTrue("every storage write ran on the engine's context: $writers", writers.all { it == "engine-io" })
        } finally {
            executor.shutdownNow()
        }
    }
}
