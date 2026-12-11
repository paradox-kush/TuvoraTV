package com.nuvio.tv.ui.screens.iptv

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** DR-41: IPTV is the section, Live TV the tab, and what a user adds is a playlist. Fork strings only. */
class PlaylistNamingStringsTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "app/src/main/res/values/strings.xml").exists() }

    private fun strings(): Map<String, String> =
        Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(File(root, "app/src/main/res/values/strings.xml").readText())
            .associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `playlist strings never call a playlist a provider account or source`() {
        val s = strings()
        val expect = mapOf(
            "iptv_settings_hub_subtitle" to "Add a live TV / VOD playlist by URL",
            "iptv_hub_account_fallback" to "Playlist",
            "iptv_hub_no_series_title" to "This playlist has no series",
            "show_iptv_sources_first" to "Show IPTV playlists first",
            "iptv_details_turn_on_to_check" to "Turn this playlist on to check its subscription",
            "iptv_hub_add_provider" to "Add playlist",
            "iptv_settings_add_cta_title" to "Add playlist",
            "sports_add_iptv_playlist" to "Add playlist",
            "iptv_panel_sources" to "Copies · %1\$d",
            "iptv_sources_title" to "Copies of %1\$s",
        )
        expect.forEach { (key, text) -> assertEquals("string $key", text, s[key]) }
    }

    @Test
    fun `listed literals live in strings xml and name the playlist`() {
        val s = strings()
        listOf(
            "iptv_settings_add_cta_title", "iptv_settings_add_cta_body", "iptv_form_subtitle_add",
            "iptv_form_subtitle_edit", "iptv_form_type_label", "iptv_hub_playlists_on_device",
            "iptv_hub_blocked_subtitle", "sports_add_iptv_playlist",
        ).forEach { key ->
            val v = s[key]
            assertTrue("missing string $key", v != null)
            assertTrue("$key must not say provider/account/source: $v", !Regex("""\b(provider|account|source)s?\b""", RegexOption.IGNORE_CASE).containsMatchIn(v!!))
        }
        val code = listOf(
            "app/src/main/java/com/nuvio/tv/ui/screens/settings/XtreamSettingsScreen.kt",
            "app/src/main/java/com/nuvio/tv/ui/screens/iptv/XtreamHubScreen.kt",
            "app/src/main/java/com/nuvio/tv/ui/screens/radar/SportsHubScreen.kt",
            "app/src/main/java/com/nuvio/tv/core/sports/detail/screen/GameDetailLayout.kt",
            "app/src/main/java/com/nuvio/tv/core/sources/DeviceSourceSettings.kt",
            "app/src/main/java/com/nuvio/tv/ui/screens/settings/ContentDiscoverySettingsContent.kt",
            "app/src/main/java/com/nuvio/tv/core/iptv/PlaylistSaveErrorPolicy.kt",
        ).joinToString("\n") { File(root, it).readText() }
        listOf("\"Add IPTV account\"", "\"Sources on this device\"", "\"Add IPTV provider\"", "\"Add account\"", "\"Source Type\"")
            .forEach { lit -> assertTrue("hard-coded literal $lit still in code", lit !in code) }
    }

    @Test
    fun `no fork string uses the wrong noun for a level`() {
        // UX390 / DR-41: IPTV is the section (never "the IPTV tab"); a playlist is not an account or provider.
        val bad = Regex("""IPTV tab|IPTV account|IPTV provider|Xtream account""", RegexOption.IGNORE_CASE)
        strings().forEach { (key, text) -> assertTrue("$key says '$text'", !bad.containsMatchIn(text)) }
    }
}
