package com.nuvio.tv.data.local

import android.content.Context
import com.google.gson.JsonParser
import com.nuvio.tv.core.profile.ProfileManager
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Format safety: a build that does not know a source/field must round-trip it untouched. */
class CollectionsDataStoreUnknownDataTest {
    private val store = CollectionsDataStore(
        appContext = mockk<Context>(relaxed = true),
        factory = mockk<ProfileDataStoreFactory>(relaxed = true),
        profileManager = mockk<ProfileManager>(relaxed = true)
    )

    private fun roundTrip(stored: String): String? =
        store.mergeOntoStored(stored, store.parseCollections(stored))

    private fun assertJsonEquals(message: String, expected: String, actual: String?) {
        assertNotNull("$message (null result)", actual)
        assertEquals(message, JsonParser.parseString(expected), JsonParser.parseString(actual!!))
    }

    @Test
    fun `unknown provider source survives load and export`() {
        val stored = """
            [{"id":"c1","title":"Mixed","viewMode":"TABBED_GRID","pinToTop":false,"showAllTab":true,"focusGlowEnabled":true,
              "folders":[{"id":"f1","title":"F","tileShape":"SQUARE","hideTitle":false,"focusGifEnabled":true,
                "catalogSources":[{"addonId":"a","type":"movie","catalogId":"top"}],
                "sources":[
                  {"provider":"addon","addonId":"a","type":"movie","catalogId":"top"},
                  {"provider":"mdblist","catalogId":"123","title":"X","listSlug":"u/l","extra":{"k":1}},
                  {"provider":"trakt","title":"T","traktListId":7,"mediaType":"MOVIE","sortBy":"rank","sortHow":"asc"}
                ]}]}]
        """.trimIndent()
        assertEquals("mdblist is not rendered", 2, store.parseCollections(stored).single().folders.single().sources.size)
        assertJsonEquals("export keeps the mdblist source", stored, roundTrip(stored))
    }

    @Test
    fun `unknown extra fields on a tmdb source and its folder survive`() {
        val stored = """
            [{"id":"c1","title":"T","viewMode":"TABBED_GRID","pinToTop":false,"showAllTab":true,"focusGlowEnabled":true,"futureCollectionField":"z",
              "folders":[{"id":"f1","title":"F","tileShape":"SQUARE","hideTitle":false,"focusGifEnabled":true,"catalogSources":[],"futureFolderField":[1,2],
                "sources":[{"provider":"tmdb","tmdbSourceType":"DISCOVER","title":"Disc","mediaType":"MOVIE",
                  "sortBy":"popularity.desc","futureSourceField":"keep",
                  "filters":{"withGenres":"28","futureFilterField":true}}]}]}]
        """.trimIndent()
        assertJsonEquals("all unknown fields survive", stored, roundTrip(stored))
    }

    @Test
    fun `one undecodable collection does not drop the others and stays on export`() {
        val stored = """
            [{"id":"a","title":"A","folders":[]},
             {"id":"broken","title":"B","folders":"not-a-list"},
             {"title":"no id"},
             {"id":"c","title":"C","folders":[]}]
        """.trimIndent()
        val parsed = store.parseCollections(stored)
        assertEquals("decodable collections still load", listOf("a", "c"), parsed.map { it.id })
        val exported = JsonParser.parseString(roundTrip(stored)!!).asJsonArray
        assertEquals("undecodable entries are re-emitted", 4, exported.size())
        assertTrue("broken entry kept verbatim", exported.any { it.asJsonObject.get("id")?.asString == "broken" && it.asJsonObject.get("folders").asString == "not-a-list" })
        assertTrue("id-less entry kept verbatim", exported.any { it.asJsonObject.get("title").asString == "no id" })
    }

    @Test
    fun `editing a known field still applies and unknown source is kept`() {
        val stored = """
            [{"id":"c1","title":"Old","folders":[{"id":"f1","title":"F","sources":[
              {"provider":"mdblist","catalogId":"1"},
              {"provider":"addon","addonId":"a","type":"movie","catalogId":"top"}]}]}]
        """.trimIndent()
        val edited = store.parseCollections(stored).single().copy(title = "New")
        val out = JsonParser.parseString(store.mergeOntoStored(stored, listOf(edited))!!).asJsonArray.single().asJsonObject
        assertEquals("title edit applied", "New", out.get("title").asString)
        val sources = out.getAsJsonArray("folders").single().asJsonObject.getAsJsonArray("sources")
        assertEquals("mdblist stays first", "mdblist", sources[0].asJsonObject.get("provider").asString)
        assertEquals("addon source stays", 2, sources.size())
    }

    @Test
    fun `removing the last visible collection keeps an undecodable one`() {
        val stored = """[{"id":"a","title":"A","folders":[]},{"id":"x","folders":7}]"""
        val out = store.mergeOntoStored(stored, emptyList())
        assertJsonEquals("only the raw entry remains", """[{"id":"x","folders":7}]""", out)
    }
}
