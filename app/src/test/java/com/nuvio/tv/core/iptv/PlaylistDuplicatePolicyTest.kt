package com.nuvio.tv.core.iptv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** UX360 / DR-64: the pure "is this login already saved" check (twin of the Mobile / Desktop test). */
class PlaylistDuplicatePolicyTest {

    private fun stalker(portal: String, mac: String, name: String = "saved") = XtreamAccount(
        id = PlaylistKey.stalker(portal, mac)!!, name = name, baseUrl = portal, username = "", password = "",
        sourceType = XtreamAccount.SOURCE_STALKER, portalUrl = portal, macAddress = mac,
    )

    @Test
    fun `same portal and MAC in a different case and with a default port is a match`() {
        val saved = stalker("http://portal.example.test", "00:1A:79:AB:CD:EF")
        val candidate = stalker("HTTP://Portal.Example.Test:80/c/", "00:1a:79:ab:cd:ef", name = "other")
        assertEquals("a login is one playlist", saved, PlaylistDuplicatePolicy.find(candidate.id, listOf(saved)))
    }

    @Test
    fun `same portal with another MAC is not a match`() {
        val saved = stalker("http://portal.example.test", "00:1A:79:AB:CD:EF")
        val candidate = stalker("http://portal.example.test", "00:1A:79:AB:CD:00")
        assertNull("another MAC is another playlist", PlaylistDuplicatePolicy.find(candidate.id, listOf(saved)))
    }

    @Test
    fun `another portal with the same MAC is not a match`() {
        val saved = stalker("http://portal.example.test", "00:1A:79:AB:CD:EF")
        val candidate = stalker("http://other.example.test", "00:1A:79:AB:CD:EF")
        assertNull("another portal is another playlist", PlaylistDuplicatePolicy.find(candidate.id, listOf(saved)))
    }

    @Test
    fun `xtream matches on server and username only`() {
        val saved = XtreamAccount(
            id = PlaylistKey.xtream("http://panel.example.test:8080", "alice")!!,
            name = "panel", baseUrl = "http://panel.example.test:8080", username = "alice", password = "one",
        )
        assertEquals("same login", saved, PlaylistDuplicatePolicy.find(PlaylistKey.xtream("HTTP://PANEL.example.test:8080/", "alice"), listOf(saved)))
        assertNull("other user", PlaylistDuplicatePolicy.find(PlaylistKey.xtream("http://panel.example.test:8080", "bob"), listOf(saved)))
    }

    @Test
    fun `a legacy row whose stored id differs still matches by its own fields`() {
        val legacy = XtreamAccount(id = "legacy-id", name = "legacy", baseUrl = "http://panel.example.test", username = "alice", password = "p")
        assertEquals("matched by fields", legacy, PlaylistDuplicatePolicy.find(PlaylistKey.xtream("http://panel.example.test", "alice"), listOf(legacy)))
    }

    @Test
    fun `an M3U link matches the same link`() {
        val saved = XtreamAccount(
            id = PlaylistKey.m3uUrl("http://lists.example.test/uk.m3u")!!, name = "uk",
            baseUrl = "http://lists.example.test/uk.m3u", username = "", password = "", sourceType = XtreamAccount.SOURCE_URL,
        )
        assertEquals("same link", saved, PlaylistDuplicatePolicy.find(PlaylistKey.m3uUrl("lists.example.test/uk.m3u"), listOf(saved)))
    }

    @Test
    fun `an M3U file never matches`() {
        val file = XtreamAccount(id = "m3u_file|a.m3u|1", name = "a", baseUrl = "", username = "", password = "", sourceType = XtreamAccount.SOURCE_FILE)
        assertNull("same id", PlaylistDuplicatePolicy.find("m3u_file|a.m3u|1", listOf(file)))
        assertNull("a new add", PlaylistDuplicatePolicy.find(PlaylistKey.m3uFile("a.m3u", 2), listOf(file)))
    }

    @Test
    fun `a null or blank candidate matches nothing`() {
        val saved = stalker("http://portal.example.test", "00:1A:79:AB:CD:EF")
        assertNull("null", PlaylistDuplicatePolicy.find(null, listOf(saved)))
        assertNull("blank", PlaylistDuplicatePolicy.find("", listOf(saved)))
    }

    @Test
    fun `update it keeps the saved name unless one was typed`() {
        val saved = stalker("http://portal.example.test", "00:1A:79:AB:CD:EF", name = "stalker")
        assertEquals("kept", "stalker", PlaylistDuplicatePolicy.nameAfterUpdate(null, saved))
        assertEquals("blank is not a name", "stalker", PlaylistDuplicatePolicy.nameAfterUpdate("   ", saved))
        assertEquals("typed wins", "OnnTest", PlaylistDuplicatePolicy.nameAfterUpdate(" OnnTest ", saved))
    }

    @Test
    fun `an unnamed or host-named playlist is shown as Playlist N`() {
        val a = XtreamAccount(id = "a", name = "Sports", baseUrl = "http://a.example.test", username = "u", password = "p")
        val b = a.copy(id = "b", name = "b.example.test")
        assertEquals("its position", "Playlist 2", PlaylistDuplicatePolicy.displayName(b, listOf(a, b)))
        assertEquals("its own name", "Sports", PlaylistDuplicatePolicy.displayName(a, listOf(a, b)))
    }
}
