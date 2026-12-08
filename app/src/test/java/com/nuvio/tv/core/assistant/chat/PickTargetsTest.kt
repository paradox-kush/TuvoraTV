package com.nuvio.tv.core.assistant.chat

import com.nuvio.tv.core.assistant.internal.chat.OpenTitle
import com.nuvio.tv.core.assistant.internal.chat.PickTargets
import com.nuvio.tv.core.assistant.internal.chat.TitleArt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A poster in an answer opens its details page (owner report 12-07: the picks could not be selected). */
class PickTargetsTest {
    @Test
    fun `a discovered movie opens the movie details page`() {
        assertEquals(
            "m-id opens the movie page",
            OpenTitle("movie", "tmdb:146233", "Prisoners"),
            PickTargets.of("m146233", TitleArt("Prisoners", null)),
        )
    }

    @Test
    fun `a discovered series opens the series details page`() {
        assertEquals(
            "tv-id opens the series page",
            OpenTitle("series", "tmdb:95396", "Severance"),
            PickTargets.of("tv95396", TitleArt("Severance", null)),
        )
    }

    @Test
    fun `a watch-history title opens with the app's own id and the row's type`() {
        assertEquals(
            "imdb id keeps the row's type",
            OpenTitle("series", "tt5753856", "Dark"),
            PickTargets.of("tt5753856", TitleArt("Dark", null, type = "series")),
        )
        assertEquals(
            "tmdb app id keeps the row's type",
            OpenTitle("movie", "tmdb:603", "The Matrix"),
            PickTargets.of("tmdb:603", TitleArt("The Matrix", null, type = "movie")),
        )
    }

    @Test
    fun `a title with no known type or an unknown id shape does not open`() {
        assertNull("no type: never guess the page", PickTargets.of("tt5753856", TitleArt("Dark", null)))
        assertNull("no art: never guess the page", PickTargets.of("tt5753856", null))
        assertNull("not a title-database id", PickTargets.of("iptv:123", TitleArt("A channel", null, type = "movie")))
        assertNull("not a valid database id", PickTargets.of("m0", TitleArt("x", null)))
    }
}
