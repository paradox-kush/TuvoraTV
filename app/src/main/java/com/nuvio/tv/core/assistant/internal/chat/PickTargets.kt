package com.nuvio.tv.core.assistant.internal.chat

import com.nuvio.tv.core.assistant.internal.device.Media
import com.nuvio.tv.core.assistant.internal.device.TitleIds

/** Where a pick in an answer opens: the app's own details page for [type] + [id]. */
data class OpenTitle(val type: String, val id: String, val name: String)

/**
 * A poster in an answer opens that title's details page. Two id shapes reach the panel:
 * - title-database ids the device handed out (`m603`, `tv1396`), which carry their own type;
 * - the app's own ids from watch history (`tt0903747`, `tmdb:1396`), whose type came with the row.
 * Anything else (no known type, an unknown id shape) does not open: a select must never land on a wrong page.
 */
object PickTargets {
    fun of(id: String, art: TitleArt?): OpenTitle? {
        val name = art?.name.orEmpty()
        TitleIds.parse(id)?.let { (media, tmdbId) ->
            return OpenTitle(if (media == Media.MOVIE) "movie" else "series", "tmdb:$tmdbId", name)
        }
        val type = art?.type?.takeIf { it == "movie" || it == "series" } ?: return null
        return if (id.startsWith("tt") || id.startsWith("tmdb:")) OpenTitle(type, id, name) else null
    }
}
