package com.nuvio.tv.core.sports.detail.screen

/**
 * What a game's highlights link (`HighlightsBlock.url`, usually TheSportsDB's strVideo) can do on a TV, where there is no
 * browser: a direct media file plays in the app's own player; a YouTube or other web page cannot, and the screen says so
 * plainly instead of a button that does nothing. Phones and desktop open every safe link in the browser as before.
 */
object HighlightsLinkPolicy {

    enum class Kind {
        /** A media file or stream the app's player opens (mp4, HLS, DASH, …). */
        PLAYABLE,
        /** A YouTube watch page: the YouTube app can open it where one is installed; our player cannot. */
        YOUTUBE,
        /** Some other web page: needs a browser. */
        WEB,
        /** Blank, or not http(s): never opened. */
        UNSAFE,
    }

    private val mediaExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "m3u8", "mpd", "ts")
    private val youTubeHosts = setOf("youtube.com", "www.youtube.com", "m.youtube.com", "youtu.be", "www.youtu.be", "youtube-nocookie.com", "www.youtube-nocookie.com")

    fun kind(url: String?): Kind {
        val raw = url?.trim().orEmpty()
        val lower = raw.lowercase()
        if (!(lower.startsWith("https://") || lower.startsWith("http://"))) return Kind.UNSAFE
        val afterScheme = lower.substringAfter("://")
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@').substringBefore(':')
        if (host.isBlank()) return Kind.UNSAFE
        if (host in youTubeHosts) return Kind.YOUTUBE
        val path = afterScheme.substringAfter('/', "").substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('/').substringAfterLast('.', "")
        return if (ext in mediaExtensions) Kind.PLAYABLE else Kind.WEB
    }

    /** The line a TV shows when the link is not [Kind.PLAYABLE]; null when it plays. */
    fun tvNotice(kind: Kind): String? = when (kind) {
        Kind.PLAYABLE -> null
        Kind.YOUTUBE -> "These highlights are on YouTube. Open the game on your phone to watch them."
        Kind.WEB -> "These highlights are on a web page the TV can't open. Open the game on your phone to watch them."
        Kind.UNSAFE -> "These highlights can't be opened."
    }
}
