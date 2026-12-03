package com.nuvio.tv.core.tmdb

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.CollectionsJsonMerge
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.domain.model.PickedTitle
import com.nuvio.tv.domain.model.PickedTitlesCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MCP TMDB-list and picked-titles bricks (CONTRACT section 6). A TMDB list reads as the existing LIST source;
 * `provider: "titles"` is a new row type that must decode in order and survive a push untouched.
 *
 * [GOLDEN] is a byte-for-byte copy of `research/custom-discovery-v1/golden-list-titles-collection.json`.
 */
class McpGoldenListTitlesCollectionTest {
    private val dataStore = CollectionsDataStore(
        appContext = mockk<Context>(relaxed = true),
        factory = mockk<ProfileDataStoreFactory>(relaxed = true),
        profileManager = mockk<ProfileManager>(relaxed = true)
    )

    private fun golden() = dataStore.parseCollections(GOLDEN).also {
        assertEquals("golden entry must decode", 1, it.size)
    }.single()

    @Test
    fun `fixture decodes to two folders`() {
        assertEquals("folder titles", listOf("Star Plus serials", "Weekend picks"), golden().folders.map { it.title })
    }

    @Test
    fun `tab one is a TMDB list source`() {
        val tmdb = golden().folders[0].sources.single() as TmdbCollectionSource
        assertEquals("type", TmdbCollectionSourceType.LIST, tmdb.sourceType)
        assertEquals("id", 8301234, tmdb.tmdbId)
        assertEquals("media", TmdbCollectionMediaType.MOVIE, tmdb.mediaType)
    }

    @Test
    fun `tab two is picked titles in the written order`() {
        val titles = golden().folders[1].sources.single() as PickedTitlesCollectionSource
        assertEquals("title", "Weekend picks", titles.title)
        assertEquals(
            "items",
            listOf(
                PickedTitle(1399, TmdbCollectionMediaType.TV, "Game of Thrones"),
                PickedTitle(27205, TmdbCollectionMediaType.MOVIE, "Inception"),
                PickedTitle(94605, TmdbCollectionMediaType.TV, null)
            ),
            titles.items
        )
        assertNull("third has no name", titles.items[2].name)
    }

    @Test
    fun `pushing the collection back keeps the list and titles sources as written`() {
        val pushed = dataStore.mergeOntoStored(GOLDEN, listOf(golden()))
        assertNotNull("merged blob", pushed)
        fun sources(e: JsonElement) = e.asJsonArray[0].asJsonObject["folders"].asJsonArray
            .map { f -> f.asJsonObject["sources"].asJsonArray.map { dropEmptyFilters(CollectionsJsonMerge.stripNulls(it)) } }
        assertEquals("sources unchanged", sources(JsonParser.parseString(GOLDEN)), sources(JsonParser.parseString(pushed!!)))
    }

    @Test
    fun `unknown keys inside a picked item survive a push`() {
        val stored = GOLDEN.replace(
            """"tmdbId": 27205, "mediaType": "MOVIE", "name": "Inception" """.trim(),
            """"tmdbId": 27205, "mediaType": "MOVIE", "name": "Inception", "future": "keep" """.trim()
        )
        assertTrue("fixture edit applied", stored.contains("\"future\""))
        val pushed = dataStore.mergeOntoStored(stored, dataStore.parseCollections(stored))!!
        assertTrue("unknown item key kept", pushed.contains("\"future\""))
    }

    private companion object {
        // Canonical copy: research/custom-discovery-v1/golden-list-titles-collection.json (byte-for-byte).
        const val GOLDEN = """
[
  {
    "id": "mcp-golden-0001",
    "title": "Picks",
    "pinToTop": true,
    "viewMode": "TABBED_GRID",
    "showAllTab": true,
    "folders": [
      {
        "id": "mcp-golden-0001-tab-1",
        "title": "Star Plus serials",
        "coverEmoji": "📺",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          { "provider": "tmdb", "tmdbSourceType": "LIST", "title": "Star Plus serials", "tmdbId": 8301234, "mediaType": "MOVIE", "sortBy": "original" }
        ]
      },
      {
        "id": "mcp-golden-0001-tab-2",
        "title": "Weekend picks",
        "coverEmoji": "🍿",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          { "provider": "titles", "title": "Weekend picks", "items": [
            { "tmdbId": 1399, "mediaType": "TV", "name": "Game of Thrones" },
            { "tmdbId": 27205, "mediaType": "MOVIE", "name": "Inception" },
            { "tmdbId": 94605, "mediaType": "TV" }
          ] }
        ]
      }
    ]
  }
]
"""
    }

    /** TV writes `"filters": {}` on every TMDB source it pushes (its own editor does too); the apps read it as no filters. */
    private fun dropEmptyFilters(e: JsonElement): JsonElement {
        if (!e.isJsonObject) return e
        val o = e.asJsonObject.deepCopy()
        val f = o.get("filters")
        if (f != null && f.isJsonObject && f.asJsonObject.size() == 0) o.remove("filters")
        return o
    }
}
