package com.nuvio.tv.ui.components

import com.nuvio.tv.R
import com.nuvio.tv.domain.model.MDBListSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** UX111: every rating provider logo has a spoken label naming the provider. */
class RatingProviderLabelTest {

    @Test
    fun `known providers map to their provider name string`() {
        assertEquals("imdb", R.string.mdblist_imdb_title, ratingProviderLabelRes("imdb"))
        assertEquals("tomatoes", R.string.mdblist_tomatoes_title, ratingProviderLabelRes("tomatoes"))
        assertEquals("audience", R.string.mdblist_audience_title, ratingProviderLabelRes("audience"))
        assertEquals("metacritic", R.string.mdblist_metacritic_title, ratingProviderLabelRes("metacritic"))
    }

    @Test
    fun `every provider in the default rating order has a label`() {
        MDBListSettings.DEFAULT_RATING_ORDER.forEach { provider ->
            assertNotNull("label for $provider", ratingProviderLabelRes(provider))
        }
    }

    @Test
    fun `unknown provider has no label`() {
        assertNull("unknown", ratingProviderLabelRes("nope"))
    }
}
