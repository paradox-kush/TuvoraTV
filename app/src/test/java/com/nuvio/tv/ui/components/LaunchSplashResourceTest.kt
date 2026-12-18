package com.nuvio.tv.ui.components

import com.google.gson.JsonParser
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * DR-63 + the sync-21 blocker: upstream owns `res/raw/splash*.json`, the launcher themes and the
 * `ic_splash_logo*` drawables, so a later merge can restore Nuvio's artwork (an intro spelling NUVIO,
 * Nuvio's mark on the system splash) without a conflict. This pins the Tuvora files and their shape.
 */
class LaunchSplashResourceTest {

    private val res: File by lazy {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main/res").isDirectory } ?: error("Cannot locate NuvioTV root")
        File(root, "app/src/main/res")
    }

    private val splashFiles: List<File>
        get() = File(res, "raw").listFiles { f -> f.name.startsWith("splash") && f.extension == "json" }.orEmpty().sortedBy { it.name }

    @Test
    fun `every launch animation is the Tuvora splash with the intro and loop shape`() {
        assertEquals(
            "TV has the default and five alternate icons",
            listOf("splash", "splash_arctic_blue", "splash_copper", "splash_emerald", "splash_graphite", "splash_rose_gold"),
            splashFiles.map { it.nameWithoutExtension },
        )
        for (file in splashFiles) {
            val json = JsonParser.parseString(file.readText()).asJsonObject
            assertEquals("${file.name} nm", "Tuvora splash", json.get("nm")?.asString)
            assertEquals("${file.name} frame rate", LaunchIntroPolicy.FRAME_RATE, json.get("fr").asInt)
            assertEquals("${file.name} out point", LaunchIntroPolicy.TOTAL_FRAMES, json.get("op").asInt)
            val markers = json.getAsJsonArray("markers")?.map { it.asJsonObject }.orEmpty()
                .associate { it.get("cm").asString to (it.get("tm").asInt to it.get("dr").asInt) }
            assertEquals("${file.name} markers", mapOf(
                "intro" to (0 to LaunchIntroPolicy.INTRO_FRAMES),
                "loop" to (LaunchIntroPolicy.INTRO_FRAMES to LaunchIntroPolicy.LOOP_FRAMES),
            ), markers)
        }
    }

    @Test
    fun `no launcher theme references a Nuvio splash asset`() {
        val themes = File(res, "values/themes.xml").readText()
        val launcherStyles = Regex("""<style name="Theme\.MyApplication\.Launcher[^"]*"[\s\S]*?</style>""").findAll(themes).map { it.value }.toList()
        assertEquals("the default and five alternates", 6, launcherStyles.size)
        for (style in launcherStyles) {
            val name = Regex("""name="([^"]+)"""").find(style)!!.groupValues[1]
            assertTrue("$name must not use upstream's ic_splash_logo", !style.contains("ic_splash_logo"))
            assertTrue("$name shows the Tuvora mark on the system splash", style.contains("<item name=\"windowSplashScreenAnimatedIcon\">@drawable/app_logo_mark</item>"))
            val animation = Regex("""<item name="launchAnimation">([^<]+)</item>""").find(style)?.groupValues?.get(1)
            assertTrue("$name plays a Tuvora splash, not '$animation'", animation == null || animation.startsWith("@raw/splash"))
        }
        assertTrue("the default launcher plays the splash", launcherStyles.first().contains("<item name=\"launchAnimation\">@raw/splash</item>"))
    }

    @Test
    fun `upstream's splash artwork is deleted`() {
        val leftovers = res.listFiles().orEmpty().filter { it.isDirectory }
            .flatMap { dir -> dir.listFiles().orEmpty().filter { it.name.startsWith("ic_splash_logo") } }
            .map { "${it.parentFile.name}/${it.name}" }
        assertEquals("delete Nuvio's splash marks", emptyList<String>(), leftovers)
    }
}
