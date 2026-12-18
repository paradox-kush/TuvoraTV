package com.nuvio.tv.data.remote.supabase

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * TUVORA-ANDROID-TV-1A: the profile avatar lookup listed the avatar cache folder on the main
 * thread at every launch (MainActivity composition). The folder is now indexed off the main
 * thread and the lookup reads this in-memory index; these tests pin the index's choice so it
 * picks the same file the old disk scan picked.
 */
class MemberAvatarFileIndexTest {

    @Test
    fun `picks the highest asset version per avatar`() {
        val index = latestMemberAvatarFileNames(
            listOf("crown-v1.png", "crown-v3.png", "crown-v2.webp", "star-v7.png")
        )
        assertEquals("highest version wins", "crown-v3.png", index["crown"])
        assertEquals("other avatars are kept", "star-v7.png", index["star"])
    }

    @Test
    fun `ids that contain -v keep their full id`() {
        val index = latestMemberAvatarFileNames(listOf("gold-vip-v2.png", "gold-vip-v10.png"))
        assertEquals("version is the last -v segment", "gold-vip-v10.png", index["gold-vip"])
        assertNull("no truncated id", index["gold"])
    }

    @Test
    fun `numbered version beats an unreadable one`() {
        val index = latestMemberAvatarFileNames(listOf("crown-vX.png", "crown-v1.png"))
        assertEquals("unreadable version ranks lowest", "crown-v1.png", index["crown"])
    }

    @Test
    fun `temporary and malformed names are ignored`() {
        val index = latestMemberAvatarFileNames(listOf(".crown-v2.png.tmp", "noversion.png", "-v3.png"))
        assertEquals("nothing indexed", emptyMap<String, String>(), index)
    }
}
