package com.nuvio.tv.ui.screens.player

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B116: IPTV URLs carry `user/pass` (and Stalker `mac`/`token`), add-on URLs carry debrid keys, IPTV ids
 * embed the account username, and exception messages repeat the URL that failed. Every `Log.*(` call in
 * the VOD player (upstream's files included) that interpolates a url/uri, a content/video id, a command
 * line or an exception message must route it through `core.diagnostics.LogRedaction`, or log only a
 * host / hash / length. This scans the sources so a merge from upstream can't quietly bring one back.
 */
class PlayerLogRedactionGuardTest {

    @Test
    fun `player log lines never interpolate a url, id or exception message unredacted`() {
        val offenders = playerSources().flatMap { file ->
            unredactedInterpolations(file.readText()).map { (line, expr) -> "${file.name}:$line  \${$expr}" }
        }
        assertEquals("wrap these in LogRedaction.url(...) / LogRedaction.text(...):\n" + offenders.joinToString("\n"), 0, offenders.size)
    }

    /**
     * Sync 21: upstream's frame-rate probe logged the stream host and the raw exception message (which repeats the
     * URL), and the Home catalog prefetcher logged its throwable whole (add-on URLs carry debrid keys in the path).
     * These sit outside the player directory, so they are scanned by name, and no host is logged at all.
     */
    @Test
    fun `the frame-rate probe and the home prefetcher log no url, host or raw throwable`() {
        val offenders = EXTRA_SOURCES.flatMap { path ->
            val file = File(mainRoot(), path)
            val text = file.readText()
            unredactedInterpolations(text).map { (line, expr) -> "${file.name}:$line  \${$expr}" } +
                LOG_CALL.findAll(text).filter { call -> text.substring(call.range.first, text.indexOf('\n', call.range.first)).contains("parseUriHost(") }
                    .map { call -> "${file.name}:${text.substring(0, call.range.first).count { it == '\n' } + 1}  host" }
        }
        assertEquals("wrap these in LogRedaction, and log no host:\n" + offenders.joinToString("\n"), 0, offenders.size)
        val prefetcher = File(mainRoot(), "ui/screens/home/HomeCatalogPrefetcher.kt").readText()
        assertEquals("the prefetcher never hands Log a throwable (its message and cause carry the add-on URL)",
            0, Regex("""\bLog\.[dewiv]\([^\n]*,\s*(error|e|t|throwable)\)""").findAll(prefetcher).count())
    }

    @Test
    fun `the scanner itself flags a bare url and accepts a redacted one`() {
        val bad = "Log.d(TAG, \"open url=\$url id=\${stream.videoId} err=\${e.message}\")"
        val good = "Log.d(TAG, \"open url=\${LogRedaction.url(url)} host=\${url.toUri().host} err=\${LogRedaction.text(e.message)}\")"
        assertEquals(listOf("url", "stream.videoId", "e.message"), unredactedInterpolations(bad).map { it.second })
        assertEquals(emptyList<Pair<Int, String>>(), unredactedInterpolations(good))
    }

    private fun unredactedInterpolations(source: String): List<Pair<Int, String>> {
        val hits = mutableListOf<Pair<Int, String>>()
        for (call in LOG_CALL.findAll(source)) {
            var i = call.range.last + 1
            var depth = 1
            while (depth > 0 && i < source.length) {
                when (source[i]) {
                    '(' -> depth++
                    ')' -> depth--
                }
                i++
            }
            val text = source.substring(call.range.first, i)
            val line = source.substring(0, call.range.first).count { it == '\n' } + 1
            for (m in INTERPOLATION.findAll(text)) {
                val expr = m.groupValues[1].ifEmpty { m.groupValues[2] }
                if (SENSITIVE.containsMatchIn(expr) && !SAFE.containsMatchIn(expr)) hits += line to expr
            }
        }
        return hits
    }

    private fun mainRoot(): File {
        val root = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) { it.parentFile }
            .firstOrNull { File(it, "app/src/main").isDirectory } ?: error("Cannot locate NuvioTV root")
        return File(root, "app/src/main/java/com/nuvio/tv")
    }

    private fun playerSources(): List<File> {
        val dir = File(mainRoot(), "ui/screens/player")
        // clean/ is the live pipeline (its own logging rules), not the VOD player.
        return dir.walkTopDown()
            .onEnter { it.name != "clean" }
            .filter { it.isFile && it.extension == "kt" }
            .toList()
    }

    private companion object {
        val EXTRA_SOURCES = listOf("core/player/FrameRateUtils.kt", "ui/screens/home/HomeCatalogPrefetcher.kt")
        val LOG_CALL = Regex("""\bLog\.[dewiv]\(""")
        val INTERPOLATION = Regex("""\$\{((?:[^{}]|\{[^{}]*\})*)\}|\$([A-Za-z_][A-Za-z0-9_]*)""")
        val SENSITIVE = Regex("""(?i)(url|uri\b|uri\.|videoid|contentid|\bcmd\b|location|\.message\b|localizedMessage)""")
        val SAFE = Regex(
            """(LogRedaction|safeHost|safeStartupHost|safePlaybackEventsHost|\.host\b|hashCode|\.length|\.size|""" +
                """isBlank|isNullOrBlank|isNotBlank|isEmpty|isNotEmpty|!=|==|startsWith|contains\(|\.scheme|Mime)"""
        )
    }
}
