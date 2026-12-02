package com.nuvio.tv.core.tmdb

import android.content.Context
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.data.remote.api.TmdbDiscoverResponse
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.FolderViewMode
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import com.nuvio.tv.domain.model.TmdbSettings
import com.google.gson.JsonArray
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import retrofit2.http.Query

/**
 * MCP collection builder v1: the MCP server writes collections into the synced `collections_json`;
 * this build must decode them and turn each brick into the right TMDB discover query.
 *
 * [GOLDEN] is a byte-for-byte copy of the canonical
 * `research/custom-discovery-v1/golden-collection.json`. Keep them identical.
 *
 * The discover request is captured at the Retrofit boundary: every `discoverMovies` / `discoverTv`
 * argument is mapped back to its `@Query` name by reflection, so the assertions read as the URL
 * query the app would send.
 */
class McpGoldenCollectionTest {
    private val context = mockk<Context>(relaxed = true)
    private val settings = mockk<TmdbSettingsDataStore> {
        every { this@mockk.settings } returns MutableStateFlow(TmdbSettings(language = "en"))
    }
    private val dataStore = CollectionsDataStore(
        appContext = context,
        factory = mockk<ProfileDataStoreFactory>(relaxed = true),
        profileManager = mockk<ProfileManager>(relaxed = true)
    )

    private fun golden(): Collection {
        // parseCollections is what the sync pull path stores into and the UI reads from.
        val collections = dataStore.parseCollections(GOLDEN)
        assertEquals("golden entry must decode", 1, collections.size)
        return collections.single()
    }

    private fun queryNames(method: String): List<String> =
        TmdbApi::class.java.methods
            .first { it.name == method }
            .parameterAnnotations
            .map { annotations -> annotations.firstNotNullOfOrNull { it as? Query }?.value.orEmpty() }

    /** Runs the real resolver for folder [index] and returns the discover endpoint plus its non-null query. */
    private fun discoverRequest(index: Int): Pair<String, Map<String, Any>> {
        val source = golden().folders[index].sources.single() as TmdbCollectionSource
        val api = mockk<TmdbApi>()
        var endpoint = ""
        var captured: Map<String, Any> = emptyMap()
        val empty = Response.success(TmdbDiscoverResponse(page = 1, totalPages = 1, results = emptyList()))
        val movieNames = queryNames("discoverMovies")
        val tvNames = queryNames("discoverTv")
        coEvery {
            api.discoverMovies(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } answers {
            endpoint = "discover/movie"
            captured = movieNames.indices.filter { args[it] != null }.associate { movieNames[it] to args[it]!! }
            empty
        }
        coEvery {
            api.discoverTv(
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any()
            )
        } answers {
            endpoint = "discover/tv"
            captured = tvNames.indices.filter { args[it] != null }.associate { tvNames[it] to args[it]!! }
            empty
        }
        var result: NetworkResult<*>? = null
        kotlinx.coroutines.test.runTest {
            result = TmdbCollectionSourceResolver(context, api, settings).resolve(source)
                .first { it is NetworkResult.Success || it is NetworkResult.Error }
        }
        assertTrue("resolve must succeed: $result", result is NetworkResult.Success<*>)
        return endpoint to captured.filterKeys { it != "api_key" }
    }

    @Test
    fun `fixture decodes to one collection with four folders`() {
        val collection = golden()
        assertEquals("mcp-golden-0001", collection.id)
        assertEquals("Korean picks", collection.title)
        assertTrue("pinToTop", collection.pinToTop)
        assertEquals(FolderViewMode.TABBED_GRID, collection.viewMode)
        assertTrue("showAllTab", collection.showAllTab)
        assertEquals(4, collection.folders.size)
        assertEquals(
            "folder titles",
            listOf("Korean thrillers on Netflix", "Top K-dramas since 2015", "A24", "HBO series"),
            collection.folders.map { it.title }
        )
        collection.folders.forEach {
            assertEquals("tileShape of ${it.title}", PosterShape.POSTER, it.tileShape)
            assertFalse("hideTitle of ${it.title}", it.hideTitle)
            assertEquals("sources of ${it.title}", 1, it.sources.size)
            val source = it.sources.single() as TmdbCollectionSource
            assertEquals("sourceType of ${it.title}", TmdbCollectionSourceType.DISCOVER, source.sourceType)
        }
    }

    @Test
    fun `folder covers are one image or one emoji never both`() {
        val folders = golden().folders
        assertEquals("https://image.tmdb.org/t/p/w500/golden-netflix.png", folders[0].coverImageUrl)
        assertNull("netflix folder emoji", folders[0].coverEmoji)
        assertNull("k-drama folder image", folders[1].coverImageUrl)
        assertEquals("🎭", folders[1].coverEmoji)
        assertEquals("https://image.tmdb.org/t/p/w500/golden-a24.png", folders[2].coverImageUrl)
        assertNull("a24 folder emoji", folders[2].coverEmoji)
        assertEquals("https://image.tmdb.org/t/p/w500/golden-hbo.png", folders[3].coverImageUrl)
        assertNull("hbo folder emoji", folders[3].coverEmoji)
    }

    @Test
    fun `brick 1 korean thrillers on netflix is a movie discover`() {
        val (endpoint, query) = discoverRequest(0)
        assertEquals("discover/movie", endpoint)
        assertEquals("popularity.desc", query["sort_by"])
        assertEquals("53", query["with_genres"])
        assertEquals("ko", query["with_original_language"])
        assertEquals("IN", query["watch_region"])
        assertEquals("8", query["with_watch_providers"])
        assertEquals("flatrate|free|ads|rent|buy", query["with_watch_monetization_types"])
        assertFalse("without_genres" in query)
        assertFalse("with_origin_country" in query)
        assertFalse("vote_average.gte" in query)
    }

    @Test
    fun `brick 2 top k-dramas is a tv discover with every filter honoured`() {
        val (endpoint, query) = discoverRequest(1)
        assertEquals("discover/tv", endpoint)
        assertEquals("vote_average.desc", query["sort_by"])
        assertEquals("18", query["with_genres"])
        assertEquals("16", query["without_genres"])
        assertEquals("ko", query["with_original_language"])
        assertEquals("KR", query["with_origin_country"])
        // Retrofit renders Double via toString(): "8.0", not "8".
        assertEquals("8.0", query["vote_average.gte"].toString())
        assertEquals("200", query["vote_count.gte"].toString())
        assertEquals("2015-01-01", query["first_air_date.gte"])
        assertFalse("a tv brick must use first_air_date.*", "primary_release_date.gte" in query)
        assertEquals("pipe (any-of) is kept verbatim", "8|119", query["with_watch_providers"])
        assertEquals("IN", query["watch_region"])
    }

    @Test
    fun `brick 3 a24 is a movie company discover capped at the end of the year`() {
        val (endpoint, query) = discoverRequest(2)
        assertEquals("discover/movie", endpoint)
        assertEquals("primary_release_date.desc", query["sort_by"])
        assertEquals("41077", query["with_companies"])
        assertEquals("2026-12-31", query["primary_release_date.lte"])
        assertFalse("first_air_date.lte" in query)
        // KNOWN GAP (harmless): watchRegion with no provider filter is dropped, because the resolver
        // only sends watch_region next to with/without_watch_providers.
        assertFalse("watch_region" in query)
    }

    @Test
    fun `brick 4 hbo series is a tv discover on a network`() {
        val (endpoint, query) = discoverRequest(3)
        assertEquals("discover/tv", endpoint)
        assertEquals("popularity.desc", query["sort_by"])
        assertEquals("49", query["with_networks"])
        // Same known gap as brick 3.
        assertFalse("watch_region" in query)
        // DISCOVER type (not NETWORK) so no implicit today cap / status filter is added.
        assertFalse("first_air_date.lte" in query)
        assertFalse("with_status" in query)
    }

    @Test
    fun `entries with unknown extra keys still decode and keep those keys through a save`() {
        val root = JsonParser.parseString(GOLDEN).asJsonArray
        val collection = root[0].asJsonObject
        collection.addProperty("mcpFutureTop", "t")
        val folder = collection.getAsJsonArray("folders")[1].asJsonObject
        folder.addProperty("mcpFutureFolder", 7)
        val source = folder.getAsJsonArray("sources")[0].asJsonObject
        source.addProperty("mcpFutureSource", "s")
        source.getAsJsonObject("filters").addProperty("mcpFutureFilter", "f")
        val extended = root.toString()

        val decoded = dataStore.parseCollections(extended)
        assertEquals(1, decoded.size)
        assertEquals(4, decoded.single().folders.size)
        val tmdb = decoded.single().folders[1].sources.single() as TmdbCollectionSource
        assertEquals("8|119", tmdb.filters.withWatchProviders)

        // Same overlay every local edit goes through before the blob is pushed.
        val merged = dataStore.mergeOntoStored(extended, decoded)
        assertNotNull(merged)
        val out = JsonParser.parseString(merged).asJsonArray[0].asJsonObject
        assertEquals("t", out.get("mcpFutureTop")?.asString)
        val outFolder = out.getAsJsonArray("folders")[1].asJsonObject
        assertEquals(7, outFolder.get("mcpFutureFolder")?.asInt)
        val outSource = outFolder.getAsJsonArray("sources")[0].asJsonObject
        assertEquals("s", outSource.get("mcpFutureSource")?.asString)
        assertEquals("f", outSource.getAsJsonObject("filters").get("mcpFutureFilter")?.asString)
    }

    private companion object {
        // Canonical copy: research/custom-discovery-v1/golden-collection.json (byte-for-byte).
        const val GOLDEN = """
[
  {
    "id": "mcp-golden-0001",
    "title": "Korean picks",
    "pinToTop": true,
    "viewMode": "TABBED_GRID",
    "showAllTab": true,
    "folders": [
      {
        "id": "mcp-golden-0001-tab-1",
        "title": "Korean thrillers on Netflix",
        "coverImageUrl": "https://image.tmdb.org/t/p/w500/golden-netflix.png",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          {
            "provider": "tmdb",
            "tmdbSourceType": "DISCOVER",
            "title": "Korean thrillers on Netflix",
            "mediaType": "MOVIE",
            "sortBy": "popularity.desc",
            "filters": {
              "withGenres": "53",
              "withOriginalLanguage": "ko",
              "watchRegion": "IN",
              "withWatchProviders": "8"
            }
          }
        ]
      },
      {
        "id": "mcp-golden-0001-tab-2",
        "title": "Top K-dramas since 2015",
        "coverEmoji": "🎭",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          {
            "provider": "tmdb",
            "tmdbSourceType": "DISCOVER",
            "title": "Top K-dramas since 2015",
            "mediaType": "TV",
            "sortBy": "vote_average.desc",
            "filters": {
              "withGenres": "18",
              "withoutGenres": "16",
              "withOriginalLanguage": "ko",
              "withOriginCountry": "KR",
              "voteAverageGte": 8.0,
              "voteCountGte": 200,
              "releaseDateGte": "2015-01-01",
              "watchRegion": "IN",
              "withWatchProviders": "8|119"
            }
          }
        ]
      },
      {
        "id": "mcp-golden-0001-tab-3",
        "title": "A24",
        "coverImageUrl": "https://image.tmdb.org/t/p/w500/golden-a24.png",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          {
            "provider": "tmdb",
            "tmdbSourceType": "DISCOVER",
            "title": "A24",
            "mediaType": "MOVIE",
            "sortBy": "primary_release_date.desc",
            "filters": {
              "withCompanies": "41077",
              "releaseDateLte": "2026-12-31",
              "watchRegion": "IN"
            }
          }
        ]
      },
      {
        "id": "mcp-golden-0001-tab-4",
        "title": "HBO series",
        "coverImageUrl": "https://image.tmdb.org/t/p/w500/golden-hbo.png",
        "tileShape": "poster",
        "hideTitle": false,
        "sources": [
          {
            "provider": "tmdb",
            "tmdbSourceType": "DISCOVER",
            "title": "HBO series",
            "mediaType": "TV",
            "sortBy": "popularity.desc",
            "filters": {
              "withNetworks": "49",
              "watchRegion": "IN"
            }
          }
        ]
      }
    ]
  }
]
"""
    }
}
