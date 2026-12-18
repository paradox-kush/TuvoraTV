package com.nuvio.tv.core.iptv.stalker

/**
 * A live Stalker link that names no stream, repaired from the channel's own cmd.
 *
 * Xtream-Codes-style panels (their Stalker emulation) answer a live `create_link` with
 * `http://host[:port]/play/live.php?mac=..&stream=&extension=ts&play_token=..`: the play token is minted, but the
 * `stream` id is EMPTY (also seen: `0`, `null`, or no `stream` at all). The panel refuses that URL - in the field,
 * HTTP 405 on every live channel at open (Desktop 1.23.3, Windows; reproduced by curl on another portal in 2026-07).
 * The channel row's cmd names the stream (`ffmpeg http://localhost/ch/61523_`, or a cmd carrying `stream=61523`), so
 * the id is filled in from it and the minted token is kept. Same repair as the StreamVault reference player
 * (`StalkerProvider.repairCreateLinkUrl`, with field URLs from two panels in its tests).
 *
 * Only a `/play/live.php` link with no usable stream id is touched; every other link, and a cmd that names no stream,
 * comes back exactly as minted. Pure: no I/O, no logging (the URL carries the mac and the play token).
 */
object StalkerLiveLinkRepair {

    fun repair(mintedUrl: String, requestedCmd: String): String {
        val fragmentAt = mintedUrl.indexOf('#')
        val body = if (fragmentAt < 0) mintedUrl else mintedUrl.substring(0, fragmentAt)
        val fragment = if (fragmentAt < 0) "" else mintedUrl.substring(fragmentAt)
        val queryAt = body.indexOf('?')
        val base = if (queryAt < 0) body else body.substring(0, queryAt)
        if (!base.lowercase().endsWith(LIVE_PLAY_PATH)) return mintedUrl
        val query = if (queryAt < 0) "" else body.substring(queryAt + 1)
        if (isUsableStreamId(queryParameter(query, STREAM))) return mintedUrl
        val id = streamIdOf(requestedCmd) ?: return mintedUrl
        val parts = query.split('&').filter { it.isNotEmpty() }
        var replaced = false
        val updated = parts.map { part ->
            val key = part.substringBefore('=')
            if (!replaced && key.equals(STREAM, ignoreCase = true)) {
                replaced = true
                "$key=$id"
            } else {
                part
            }
        }
        val newQuery = (if (replaced) updated else updated + "$STREAM=$id").joinToString("&")
        return "$base?$newQuery$fragment"
    }

    /** The stream id a channel cmd names: its own `stream=` parameter, else the `/ch/<id>` segment (XC adds a `_`). */
    private fun streamIdOf(cmd: String): String? {
        val target = StalkerProtocol.stripLauncherPrefix(cmd)
        val query = target.substringAfter('?', "").substringBefore('#')
        queryParameter(query, STREAM)?.trim()?.takeIf { isUsableStreamId(it) && it.all(Char::isDigit) }?.let { return it }
        return CHANNEL_SEGMENT.find(target)?.groupValues?.get(1)?.takeIf { isUsableStreamId(it) }
    }

    private fun queryParameter(query: String, name: String): String? =
        query.split('&').firstOrNull { it.substringBefore('=').equals(name, ignoreCase = true) }
            ?.substringAfter('=', "")

    private fun isUsableStreamId(value: String?): Boolean {
        val v = value?.trim() ?: return false
        return v.isNotEmpty() && v != "0" && !v.equals("null", ignoreCase = true)
    }

    private const val STREAM = "stream"
    private const val LIVE_PLAY_PATH = "/play/live.php"
    private val CHANNEL_SEGMENT = Regex("""/ch/(\d+)_?(?:[/?#\s]|$)""", RegexOption.IGNORE_CASE)
}
