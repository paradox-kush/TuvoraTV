package com.nuvio.tv.core.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * B325 cause 3 — merge of the synced Next Up dismissals (`trakt_settings.dismissed_next_up_keys`).
 *
 * The settings-blob pull imported the server blob wholesale, so a dismissal made on this TV and not yet
 * pushed was overwritten by the older blob and the card came back. And the push merge replaced the whole
 * string-set when this TV had touched it, dropping a dismissal another device had pushed.
 *
 * Three-way by what CHANGED against [base] (the blob as this TV last synced it): a key added here stays,
 * a key removed here stays removed, everything else follows the server, so another device's dismissal and
 * its undo (watching the show again) both still arrive. A plain union would bring undone dismissals back.
 * Pure; twin: NuvioMobile / NuvioDesktop `features/watchprogress/ContinueWatchingSettingsMerge.kt`.
 */
object ContinueWatchingSettingsMerge {
    const val FEATURE = "trakt_settings"
    const val KEY = "dismissed_next_up_keys"

    fun mergeKeys(base: Set<String>, local: Set<String>, remote: Set<String>): Set<String> {
        val added = local - base
        val removed = base - local
        return (remote - removed) + added
    }

    /** Dismissed keys held by a `features` object (normalised to the content id), empty when absent. */
    fun keysOf(features: JsonObject?): Set<String> {
        val value = ((features?.get(FEATURE) as? JsonObject)?.get(KEY) as? JsonObject)?.get("value") as? JsonArray
        return value
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.map { it.trim().substringBefore("|") }
            ?.filter(String::isNotBlank)
            ?.toSet()
            .orEmpty()
    }

    /**
     * The `features` a pull should apply: [remote], except that dismissals edited here since [base] are merged
     * in. No [base], or no `trakt_settings` in the remote blob (the import skips the feature then), = [remote].
     */
    fun holdLocalDismissals(base: JsonObject?, local: JsonObject, remote: JsonObject): JsonObject {
        if (base == null) return remote
        val merged = mergeKeys(keysOf(base), keysOf(local), keysOf(remote))
        return withKeys(remote, merged)
    }

    /** True when the keys a pull would apply differ from the server's, so the server still has to hear about them. */
    fun hasUnpushedDismissals(base: JsonObject?, local: JsonObject, remote: JsonObject): Boolean {
        if (base == null) return false
        return mergeKeys(keysOf(base), keysOf(local), keysOf(remote)) != keysOf(remote)
    }

    /** Applies the dismissal merge on top of a generic [SettingsBlobMerge] result (all three are `features`). */
    fun mergeForPush(base: JsonObject, local: JsonObject, remote: JsonObject, merged: JsonObject): JsonObject =
        withKeys(merged, mergeKeys(keysOf(base), keysOf(local), keysOf(remote)))

    private fun withKeys(features: JsonObject, keys: Set<String>): JsonObject {
        val feature = features[FEATURE] as? JsonObject ?: return features
        if (keys == keysOf(features)) return features
        val encoded: JsonElement = JsonObject(
            mapOf(
                "type" to JsonPrimitive("string_set"),
                "value" to JsonArray(keys.sorted().map { JsonPrimitive(it) }),
            ),
        )
        return JsonObject(features + (FEATURE to JsonObject(feature + (KEY to encoded))))
    }
}
