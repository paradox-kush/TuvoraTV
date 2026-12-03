package com.nuvio.tv.data.local

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject

/**
 * Pure JSON merge that lets an older app round-trip collection data it does not understand.
 *
 * Collections sync as one whole blob per profile, so whatever this client writes replaces what a
 * newer app or the web put there. The domain model only holds what this build understands, so a
 * write must overlay the domain onto the stored blob instead of replacing it:
 *  - collections that cannot be decoded are kept verbatim and re-inserted at their old index;
 *  - sources this build cannot decode (unknown provider, e.g. "mdblist") are kept verbatim;
 *  - unknown fields on known collections, folders, sources and filters are kept.
 * The domain stays authoritative for everything it does know: removed or cleared known fields,
 * deleted folders and deleted/reordered sources are applied.
 *
 * [fresh] must be produced with null serialisation on, so every known key is present (as
 * JsonNull when cleared); that is how "known key" is told from "unknown key" without a list.
 */
internal object CollectionsJsonMerge {

    fun merge(
        base: JsonArray?,
        fresh: JsonArray,
        isDecodableCollection: (JsonElement) -> Boolean,
        isKnownSource: (JsonObject) -> Boolean
    ): JsonArray {
        val baseItems = base?.toList().orEmpty()
        val preserved = mutableListOf<Pair<Int, JsonElement>>()
        val baseById = HashMap<String, JsonObject>()
        baseItems.forEachIndexed { index, el ->
            if (!isDecodableCollection(el)) {
                preserved += index to el
            } else {
                val obj = el.asJsonObject
                // Last wins, matching the id de-duplication done when parsing.
                baseById[obj.get("id").asString] = obj
            }
        }

        val result = mutableListOf<JsonElement>()
        for (el in fresh) {
            val obj = el.asJsonObject
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            val baseObj = id?.let { baseById[it] }
            result += mergeCollection(baseObj, obj, isKnownSource)
        }
        for ((index, el) in preserved) {
            result.add(index.coerceAtMost(result.size), el.deepCopy())
        }
        return JsonArray().also { arr -> result.forEach { arr.add(it) } }
    }

    private fun mergeCollection(base: JsonObject?, fresh: JsonObject, isKnownSource: (JsonObject) -> Boolean): JsonObject {
        if (base == null) return stripNulls(fresh)
        val out = base.deepCopy()
        for ((key, value) in fresh.entrySet()) {
            when {
                value is JsonNull -> out.remove(key)
                key == "folders" && value.isJsonArray -> out.add(key, mergeFolders(base.get(key), value.asJsonArray, isKnownSource))
                else -> out.add(key, stripNulls(value))
            }
        }
        return out
    }

    private fun mergeFolders(baseEl: JsonElement?, fresh: JsonArray, isKnownSource: (JsonObject) -> Boolean): JsonArray {
        val baseById = HashMap<String, JsonObject>()
        if (baseEl != null && baseEl.isJsonArray) {
            for (f in baseEl.asJsonArray) {
                if (f.isJsonObject) {
                    f.asJsonObject.get("id")?.takeIf { it.isJsonPrimitive }?.asString?.let { baseById[it] = f.asJsonObject }
                }
            }
        }
        val out = JsonArray()
        for (f in fresh) {
            val obj = f.asJsonObject
            val id = obj.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            out.add(mergeFolder(id?.let { baseById[it] }, obj, isKnownSource))
        }
        return out
    }

    private fun mergeFolder(base: JsonObject?, fresh: JsonObject, isKnownSource: (JsonObject) -> Boolean): JsonObject {
        if (base == null) return stripNulls(fresh)
        val out = base.deepCopy()
        for ((key, value) in fresh.entrySet()) {
            when {
                value is JsonNull -> out.remove(key)
                key == "sources" && value.isJsonArray -> out.add(key, mergeSources(base.get(key), value.asJsonArray, isKnownSource))
                else -> out.add(key, stripNulls(value))
            }
        }
        return out
    }

    private fun mergeSources(baseEl: JsonElement?, fresh: JsonArray, isKnownSource: (JsonObject) -> Boolean): JsonArray {
        val knownBase = mutableListOf<JsonObject>()
        val unknownBase = mutableListOf<Pair<Int, JsonElement>>()
        if (baseEl != null && baseEl.isJsonArray) {
            baseEl.asJsonArray.forEachIndexed { index, s ->
                if (s.isJsonObject && isKnownSource(s.asJsonObject)) knownBase += s.asJsonObject
                else unknownBase += index to s
            }
        }
        val used = BooleanArray(knownBase.size)
        val result = mutableListOf<JsonElement>()
        for (s in fresh) {
            val obj = s.asJsonObject
            val key = sourceKey(obj)
            val matchIndex = knownBase.indices.firstOrNull { !used[it] && sourceKey(knownBase[it]) == key }
            if (matchIndex == null) {
                result += stripNulls(obj)
            } else {
                used[matchIndex] = true
                result += overlay(knownBase[matchIndex], obj)
            }
        }
        for ((index, s) in unknownBase) {
            result.add(index.coerceAtMost(result.size), s.deepCopy())
        }
        return JsonArray().also { arr -> result.forEach { arr.add(it) } }
    }

    /** Known keys of [fresh] overwrite [base]; unknown keys of [base] survive; nested objects recurse. */
    private fun overlay(base: JsonObject, fresh: JsonObject): JsonObject {
        val out = base.deepCopy()
        for ((key, value) in fresh.entrySet()) {
            when {
                value is JsonNull -> out.remove(key)
                value.isJsonObject && out.get(key)?.isJsonObject == true ->
                    out.add(key, overlay(out.get(key).asJsonObject, value.asJsonObject))
                key == "items" && value.isJsonArray && out.get(key)?.isJsonArray == true ->
                    out.add(key, overlayItems(out.get(key).asJsonArray, value.asJsonArray))
                else -> out.add(key, stripNulls(value))
            }
        }
        return out
    }

    /** Picked-title items: same position and same id+type keeps the base item's unknown keys. */
    private fun overlayItems(base: JsonArray, fresh: JsonArray): JsonArray {
        fun id(e: JsonElement): String? {
            val o = e.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val t = o.get("tmdbId")?.takeIf { it.isJsonPrimitive }?.asString
            val m = o.get("mediaType")?.takeIf { it.isJsonPrimitive }?.asString?.uppercase()
            return "$m:$t"
        }
        val out = JsonArray()
        fresh.forEachIndexed { i, f ->
            val b = base.takeIf { i < it.size() }?.get(i)
            if (b != null && b.isJsonObject && f.isJsonObject && id(b) == id(f)) {
                out.add(overlay(b.asJsonObject, f.asJsonObject))
            } else {
                out.add(stripNulls(f))
            }
        }
        return out
    }

    private fun sourceKey(o: JsonObject): String {
        fun s(name: String): String? =
            o.get(name)?.takeIf { it.isJsonPrimitive }?.asString
        val provider = (s("provider") ?: "addon").lowercase()
        return when (provider) {
            "tmdb" -> "tmdb|${s("tmdbSourceType")?.uppercase()}|${s("tmdbId")}|${(s("mediaType") ?: "MOVIE").uppercase()}"
            "trakt" -> "trakt|${s("traktListId")}|${(s("mediaType") ?: "MOVIE").uppercase()}"
            "titles" -> "titles|" + (o.get("items")?.takeIf { it.isJsonArray }?.asJsonArray?.joinToString(",") { e ->
                val io = e.takeIf { it.isJsonObject }?.asJsonObject
                "${(io?.get("mediaType")?.takeIf { it.isJsonPrimitive }?.asString ?: "").uppercase()}:${io?.get("tmdbId")?.takeIf { it.isJsonPrimitive }?.asString}"
            } ?: "")
            else -> "$provider|${s("addonId")}|${s("type")}|${s("catalogId")}|${s("genre")}"
        }
    }

    fun stripNulls(el: JsonElement): JsonElement = when {
        el.isJsonObject -> JsonObject().also { out ->
            for ((k, v) in el.asJsonObject.entrySet()) if (v !is JsonNull) out.add(k, stripNulls(v))
        }
        el.isJsonArray -> JsonArray().also { out -> el.asJsonArray.forEach { out.add(stripNulls(it)) } }
        else -> el
    }

    private fun stripNulls(o: JsonObject): JsonObject = stripNulls(o as JsonElement).asJsonObject
}
