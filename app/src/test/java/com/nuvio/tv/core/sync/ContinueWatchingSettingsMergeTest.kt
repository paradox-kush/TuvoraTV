package com.nuvio.tv.core.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B325 cause 3: a settings pull carrying the older server blob must not undo a local Next Up dismissal. */
class ContinueWatchingSettingsMergeTest {

    private fun features(vararg dismissed: String, sortMode: String = "a"): JsonObject {
        val values = dismissed.joinToString(",") { "\"$it\"" }
        return Json.parseToJsonElement(
            """{"trakt_settings":{"other":{"type":"string","value":"$sortMode"},""" +
                """"dismissed_next_up_keys":{"type":"string_set","value":[$values]}},"layout_settings":{}}""",
        ) as JsonObject
    }

    @Test
    fun pullWithOlderBlobDoesNotResurrectALocalDismissal() {
        val base = features("tt1")
        val local = features("tt1", "tt2") // dismissed tt2 here, not pushed yet
        val remote = features("tt1")       // the server still has the older blob

        val adopted = ContinueWatchingSettingsMerge.holdLocalDismissals(base, local, remote)

        assertEquals(setOf("tt1", "tt2"), ContinueWatchingSettingsMerge.keysOf(adopted))
        assertTrue(ContinueWatchingSettingsMerge.hasUnpushedDismissals(base, local, remote))
    }

    @Test
    fun aDismissalFromAnotherDeviceArrivesAndTheLocalOneStays() {
        val adopted = ContinueWatchingSettingsMerge.holdLocalDismissals(
            base = features("tt1"),
            local = features("tt1", "tt2"),
            remote = features("tt1", "tt3"),
        )

        assertEquals(setOf("tt1", "tt2", "tt3"), ContinueWatchingSettingsMerge.keysOf(adopted))
    }

    @Test
    fun anUndoMadeElsewhereIsNotBroughtBack() {
        val base = features("tt1", "tt2")
        val remote = features("tt1")

        assertEquals(remote, ContinueWatchingSettingsMerge.holdLocalDismissals(base, base, remote))
        assertFalse(ContinueWatchingSettingsMerge.hasUnpushedDismissals(base, base, remote))
    }

    @Test
    fun aDismissalRemovedLocallyStaysRemoved() {
        val adopted = ContinueWatchingSettingsMerge.holdLocalDismissals(
            base = features("tt1", "tt2"),
            local = features("tt1"),
            remote = features("tt1", "tt2"),
        )

        assertEquals(setOf("tt1"), ContinueWatchingSettingsMerge.keysOf(adopted))
    }

    @Test
    fun noBaselineMeansTheServerWins() {
        val remote = features("tt1")

        assertEquals(remote, ContinueWatchingSettingsMerge.holdLocalDismissals(null, features("tt1", "tt2"), remote))
        assertFalse(ContinueWatchingSettingsMerge.hasUnpushedDismissals(null, features("tt1", "tt2"), remote))
    }

    @Test
    fun otherSettingsInTheFeatureFollowTheServer() {
        val adopted = ContinueWatchingSettingsMerge.holdLocalDismissals(
            base = features("tt1", sortMode = "a"),
            local = features("tt1", "tt2", sortMode = "a"),
            remote = features("tt1", sortMode = "b"),
        )

        val other = ((adopted["trakt_settings"] as JsonObject)["other"] as JsonObject)["value"].toString()
        assertEquals("\"b\"", other)
        assertEquals(setOf("tt1", "tt2"), ContinueWatchingSettingsMerge.keysOf(adopted))
    }

    @Test
    fun aRemoteBlobWithoutTheFeatureIsLeftAlone() {
        val remote = Json.parseToJsonElement("""{"layout_settings":{}}""") as JsonObject

        assertEquals(remote, ContinueWatchingSettingsMerge.holdLocalDismissals(features("tt1"), features("tt1", "tt2"), remote))
    }

    @Test
    fun aPushMergeKeepsADismissalAnotherDevicePushed() {
        val base = features("tt1", sortMode = "a")
        val local = features("tt1", sortMode = "c")   // this TV only changed another setting
        val remote = features("tt1", "tt5")           // another device dismissed tt5
        val generic = JsonObject(local) // what the leaf-wise generic merge yields: the local array wins

        val merged = ContinueWatchingSettingsMerge.mergeForPush(base, local, remote, generic)

        assertEquals(setOf("tt1", "tt5"), ContinueWatchingSettingsMerge.keysOf(merged))
    }
}
