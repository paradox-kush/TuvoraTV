package com.nuvio.tv.core.tmdb

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.domain.model.AddonCatalogCollectionSource
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionCatalogSource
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
 * MCP add-on bricks (CONTRACT section 5): the assistant writes add-on catalog sources into collections, in the
 * same shape the collection editor writes. This build must decode them as add-on catalog sources (next to a TMDB
 * brick in the same tab) and keep them byte-for-byte when it pushes.
 *
 * [GOLDEN] is a byte-for-byte copy of `research/custom-discovery-v1/golden-addon-collection.json`.
 */
class McpGoldenAddonCollectionTest {
    private val dataStore = CollectionsDataStore(
        appContext = mockk<Context>(relaxed = true),
        factory = mockk<ProfileDataStoreFactory>(relaxed = true),
        profileManager = mockk<ProfileManager>(relaxed = true)
    )

    private fun golden(): Collection {
        val collections = dataStore.parseCollections(GOLDEN)
        assertEquals("golden entry must decode", 1, collections.size)
        return collections.single()
    }

    @Test
    fun `fixture decodes to one collection with three folders and emoji covers`() {
        val c = golden()
        assertEquals("id", "mcp-golden-0001", c.id)
        assertEquals("folder titles", listOf("Indian soaps", "Soaps and K-dramas", "Desi movies"), c.folders.map { it.title })
        assertEquals("covers", listOf("📺", "🍿", "🎬"), c.folders.map { it.coverEmoji })
        c.folders.forEach { assertNull("cover image of ${it.title}", it.coverImageUrl) }
    }

    @Test
    fun `each add-on brick reads as the add-on catalog the assistant named`() {
        val f = golden().folders
        assertEquals("tab 1", listOf(CollectionCatalogSource("org.golden.desitv", "series", "desi-soaps", "Hindi")), f[0].catalogSources)
        assertEquals("tab 2", listOf(CollectionCatalogSource("org.golden.desitv", "series", "desi-top", null)), f[1].catalogSources)
        assertEquals("tab 3", listOf(CollectionCatalogSource("org.golden.desitv", "movie", "desi-popular", "Bollywood")), f[2].catalogSources)
    }

    @Test
    fun `a tab can mix an add-on catalog with a TMDB discover brick`() {
        val sources = golden().folders[1].sources
        assertEquals("two sources", 2, sources.size)
        assertTrue("first is the add-on catalog", sources[0] is AddonCatalogCollectionSource)
        val tmdb = sources[1] as TmdbCollectionSource
        assertEquals("discover", TmdbCollectionSourceType.DISCOVER, tmdb.sourceType)
        assertEquals("series", TmdbCollectionMediaType.TV, tmdb.mediaType)
        assertEquals("language", "ko", tmdb.filters.withOriginalLanguage)
    }

    @Test
    fun `pushing the collection back keeps every add-on source as written`() {
        val pushed = dataStore.mergeOntoStored(GOLDEN, listOf(golden()))
        assertNotNull("merged blob", pushed)
        fun sources(e: JsonElement) = e.asJsonArray[0].asJsonObject["folders"].asJsonArray
            .map { f -> f.asJsonObject["sources"].asJsonArray.filter { it.asJsonObject.has("addonId") } }
        assertEquals("add-on sources unchanged", sources(JsonParser.parseString(GOLDEN)), sources(JsonParser.parseString(pushed!!)))
    }

    private companion object {
        // Canonical copy: research/custom-discovery-v1/golden-addon-collection.json (byte-for-byte).
        const val GOLDEN = """
[
  {
    "id": "mcp-golden-0001",
    "title": "Desi soaps",
    "pinToTop": true,
    "viewMode": "TABBED_GRID",
    "showAllTab": true,
    "folders": [
      {
        "id": "mcp-golden-0001-tab-1",
        "title": "Indian soaps",
        "coverEmoji": "📺",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          { "provider": "addon", "addonId": "org.golden.desitv", "type": "series", "catalogId": "desi-soaps", "genre": "Hindi" }
        ]
      },
      {
        "id": "mcp-golden-0001-tab-2",
        "title": "Soaps and K-dramas",
        "coverEmoji": "🍿",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          { "provider": "addon", "addonId": "org.golden.desitv", "type": "series", "catalogId": "desi-top" },
          { "provider": "tmdb", "tmdbSourceType": "DISCOVER", "title": "Soaps and K-dramas", "mediaType": "TV", "sortBy": "popularity.desc", "filters": { "withOriginalLanguage": "ko", "watchRegion": "IN" } }
        ]
      },
      {
        "id": "mcp-golden-0001-tab-3",
        "title": "Desi movies",
        "coverEmoji": "🎬",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          { "provider": "addon", "addonId": "org.golden.desitv", "type": "movie", "catalogId": "desi-popular", "genre": "Bollywood" }
        ]
      }
    ]
  }
]
"""
    }
}
