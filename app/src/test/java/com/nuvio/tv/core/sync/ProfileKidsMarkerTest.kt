package com.nuvio.tv.core.sync

import com.nuvio.tv.data.remote.supabase.SupabaseProfile
import com.nuvio.tv.domain.model.UserProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kids-profile marker over the wire (nuvio-backend 20261206120000_profiles_is_kids).
 *
 * The server changes `is_kids` only when a push entry carries the key, so a client that silently
 * drops it can never set or clear the flag — the push tests fail if the key goes missing.
 */
class ProfileKidsMarkerTest {

    // Matches the supabase-kt postgrest default: unknown keys tolerated.
    private val json = Json { ignoreUnknownKeys = true }

    private val rowWithoutKids = """
        {"id":"r1","user_id":"u1","profile_index":2,"name":"Sam","avatar_color_hex":"#FF0000",
         "uses_primary_addons":true,"uses_primary_plugins":false,"avatar_id":"a1",
         "avatar_url":null,"profile_background_id":"bg","profile_background_url":null}
    """.trimIndent()

    @Test
    fun `a pull row without is_kids decodes as not kids`() {
        val decoded = json.decodeFromString<SupabaseProfile>(rowWithoutKids)
        assertFalse("older servers send no is_kids; default false", decoded.isKids)
    }

    @Test
    fun `a pull row with is_kids true decodes and maps to the domain`() {
        val row = rowWithoutKids.replace("\"profile_background_url\":null", "\"profile_background_url\":null,\"is_kids\":true")
        val profile = json.decodeFromString<SupabaseProfile>(row).toUserProfile()

        assertTrue("is_kids carried into the domain profile", profile.isKids)
        // The mapper must not drop its neighbours either.
        assertEquals("index", 2, profile.id)
        assertEquals("name", "Sam", profile.name)
        assertTrue("uses_primary_addons", profile.usesPrimaryAddons)
        assertEquals("avatar_id", "a1", profile.avatarId)
        assertEquals("profile_background_id", "bg", profile.profileBackgroundId)
    }

    @Test
    fun `a pull row with is_kids false maps to not kids`() {
        val row = rowWithoutKids.replace("\"profile_background_url\":null", "\"profile_background_url\":null,\"is_kids\":false")
        assertFalse("explicit false", json.decodeFromString<SupabaseProfile>(row).toUserProfile().isKids)
    }

    @Test
    fun `the push entry carries is_kids true`() {
        val entry = profilePushEntry(UserProfile(id = 3, name = "Kid", avatarColorHex = "#00FF00", isKids = true))
        assertTrue("is_kids key must be present", entry.containsKey("is_kids"))
        assertEquals("is_kids is a JSON boolean true", JsonPrimitive(true), entry["is_kids"])
        assertTrue("value", entry.getValue("is_kids").jsonPrimitive.boolean)
    }

    @Test
    fun `the push entry carries is_kids false - absent would leave the server value alone`() {
        val entry = profilePushEntry(UserProfile(id = 1, name = "Adult", avatarColorHex = "#1E88E5"))
        assertTrue("is_kids key must be present even when false", entry.containsKey("is_kids"))
        assertEquals("is_kids is a JSON boolean false", JsonPrimitive(false), entry["is_kids"])
    }

    @Test
    fun `the push entry keeps the existing profile fields`() {
        val entry = profilePushEntry(
            UserProfile(id = 4, name = "X", avatarColorHex = "#123456", usesPrimaryPlugins = true, isKids = true)
        )
        assertEquals("profile_index", JsonPrimitive(4), entry["profile_index"])
        assertEquals("name", JsonPrimitive("X"), entry["name"])
        assertEquals("uses_primary_plugins", JsonPrimitive(true), entry["uses_primary_plugins"])
    }

    @Test
    fun `copying a profile for an edit keeps the kids flag`() {
        val kid = UserProfile(id = 2, name = "Kid", avatarColorHex = "#000000", isKids = true)
        val renamed = kid.copy(name = "Kiddo", avatarId = "new")
        assertTrue("an edit that rebuilds via copy must keep isKids", profilePushEntry(renamed).getValue("is_kids").jsonPrimitive.boolean)
    }
}
