package com.nuvio.tv.data.local

import com.nuvio.tv.domain.model.UserProfile
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The local profile cache (DataStore `profiles_json`) must round-trip the kids marker. */
class ProfileJsonKidsTest {

    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
    private val adapter = moshi.adapter<List<ProfileJson>>(
        Types.newParameterizedType(List::class.java, ProfileJson::class.java)
    )

    @Test
    fun cachedProfilesFromBeforeTheMarkerDecodeAsNotKids() {
        val legacy = """[{"id":1,"name":"Main","avatarColorHex":"#1E88E5","usesPrimaryAddons":false}]"""
        val decoded = adapter.fromJson(legacy)!!.single().toDomain()
        assertFalse("no isKids key in an old cache -> false, no migration needed", decoded.isKids)
        assertEquals("other fields intact", "Main", decoded.name)
    }

    @Test
    fun theKidsFlagSurvivesACacheRoundTrip() {
        val kid = UserProfile(id = 2, name = "Kid", avatarColorHex = "#00FF00", avatarId = "a", isKids = true)
        val restored = adapter.fromJson(adapter.toJson(listOf(ProfileJson.fromDomain(kid))))!!.single().toDomain()
        assertTrue("isKids persisted", restored.isKids)
        assertEquals("whole profile round-trips", kid, restored)
    }
}
