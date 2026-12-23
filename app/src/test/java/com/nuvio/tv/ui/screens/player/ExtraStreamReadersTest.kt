package com.nuvio.tv.ui.screens.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Many IPTV playlists allow one connection. Anything beside the player that reads the film's own link opens a second
 * one, and the provider then cuts the first: the film's download died right after its first picture (12-23, the
 * Matroska chapter reader). Every such reader must ask [mayRangeReadCurrentStream] first.
 */
class ExtraStreamReadersTest {
    private val readers = listOf("MatroskaChapterLoader.load(", "OpenSubtitlesHasher.compute(")

    @Test
    fun everyExtraReaderOfTheFilmAsksFirst() {
        val dir = generateSequence(File(System.getProperty("user.dir")!!).absoluteFile) { it.parentFile }
            .map { File(it, "app/src/main/java/com/nuvio/tv") }.first { it.isDirectory }
        var found = 0
        val offenders = dir.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            val text = file.readText()
            readers.mapNotNull { call ->
                val at = text.indexOf(call).takeIf { it >= 0 } ?: return@mapNotNull null
                found++
                val body = text.substring(text.lastIndexOf("\ninternal ", at).coerceAtLeast(0), at)
                "${file.name}: $call".takeIf { "mayRangeReadCurrentStream()" !in body }
            }
        }.toList()
        assertEquals("both readers are still where this test looks", readers.size, found)
        assertTrue("a second connection on the film's link: $offenders", offenders.isEmpty())
    }
}
