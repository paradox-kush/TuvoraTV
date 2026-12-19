package com.nuvio.tv.core.player

/**
 * Whether a VOD server's answer is definitely not media, from the two closed classes the playback stack already
 * computes: the `Content-Type` ([com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys.contentTypeClass]) and the
 * shape of the first bytes ([com.nuvio.tv.core.telemetry.playback.PlaybackTelemetryKeys.bodyClass]).
 *
 * 12-18 (in-app reports, TV 1.30.4): a movie sat in "buffering before first frame" for ~50 s while the report already
 * said `content_type_class=html body_class=empty` — a dead debrid / add-on link answering with a web page. Such an
 * answer ends the load as Failed at once instead.
 *
 * Media bytes always win over a label: a server that sends a video as `text/html` or `application/octet-stream`
 * still plays. Only text-shaped (or empty) bodies under an HTML label, and HTML / JSON bodies under any label, count.
 * Playlists (`#EXTM3U`) and DASH / subtitle text under a non-HTML label are left to the engine. Twin of NuvioMobile's
 * `NotMediaResponsePolicy`.
 *
 * 12-19 (in-app report, Fire TV 1.30.5): an `.mkv` link answered `body_class=xml` under a non-HTML label — a storage
 * or debrid error document (`<Error><Code>AccessDenied…`) — and buffered 25 s. An XML body now counts as not media
 * unless its root element is one a player reads ([MEDIA_XML_ROOTS]: DASH, TTML, SMIL), or the root is not in the
 * peeked bytes at all (then the engine decides).
 */
object NotMediaResponsePolicy {
    /** First bytes that are, or may be, media: a container's magic, a playlist, or bytes that are not text. */
    private val MEDIA_BODIES = setOf("mp4", "mkv", "ts", "hls", "binary")

    /** Bodies that are a page or an API answer whatever the label says. */
    private val PAGE_BODIES = setOf("html", "json")

    /** XML roots a player can read: a DASH manifest, a TTML subtitle, a SMIL playlist (local names, lower case). */
    private val MEDIA_XML_ROOTS = setOf("mpd", "tt", "smil")

    /**
     * The local name of the first element in [head] (lower case, namespace prefix dropped), skipping the XML
     * declaration, processing instructions, comments and a DOCTYPE; null when [head] holds no complete element name.
     */
    fun xmlRootOf(head: ByteArray): String? {
        val text = head.toString(Charsets.UTF_8)
        var i = 0
        while (true) {
            val lt = text.indexOf('<', i)
            if (lt < 0 || lt + 1 >= text.length) return null
            when {
                text.startsWith("<?", lt) -> i = text.indexOf("?>", lt).takeIf { it >= 0 }?.plus(2) ?: return null
                text.startsWith("<!--", lt) -> i = text.indexOf("-->", lt).takeIf { it >= 0 }?.plus(3) ?: return null
                text.startsWith("<!", lt) -> i = text.indexOf('>', lt).takeIf { it >= 0 }?.plus(1) ?: return null
                else -> {
                    val end = (lt + 1 until text.length).firstOrNull { text[it].isWhitespace() || text[it] == '>' || text[it] == '/' }
                        ?: return null
                    val name = text.substring(lt + 1, end).substringAfterLast(':').lowercase()
                    return name.takeIf { it.isNotEmpty() }
                }
            }
        }
    }

    /** [xmlRoot] is [xmlRootOf] the same head; it only matters when [bodyClass] is `xml`. */
    fun isDefinitelyNotMedia(contentTypeClass: String?, bodyClass: String, xmlRoot: String? = null): Boolean = when {
        bodyClass in MEDIA_BODIES -> false
        bodyClass in PAGE_BODIES -> true
        contentTypeClass == "html" -> true
        bodyClass == "xml" -> xmlRoot != null && xmlRoot !in MEDIA_XML_ROOTS
        else -> false
    }

    /** How the error screen words a not-media answer. */
    enum class Wording { WEB_PAGE, ERROR_MESSAGE }

    /**
     * 12-19 (sim pass): an XML storage/debrid error document was worded "sent a web page". XML and JSON bodies are an
     * error or API answer; everything else (HTML, empty, plain text) reads as a web page. Twin of NuvioMobile's.
     */
    fun wordingFor(bodyClass: String): Wording =
        if (bodyClass == "xml" || bodyClass == "json") Wording.ERROR_MESSAGE else Wording.WEB_PAGE
}
