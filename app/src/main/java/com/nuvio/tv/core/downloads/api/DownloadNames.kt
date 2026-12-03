package com.nuvio.tv.core.downloads.api

/** Keys and file names. Pure, mirrors Mobile's DownloadsRepository naming. */
object DownloadNames {
    /** One download per movie, or per episode: a new one for the same key replaces the old. */
    fun logicalKey(contentId: String, season: Int?, episode: Int?): String =
        if (season != null && episode != null) "${contentId.trim()}|$season|$episode" else "${contentId.trim()}|movie"

    fun fileName(title: String, season: Int?, episode: Int?, episodeTitle: String?, fallbackTitle: String, sourceUrl: String, id: String): String {
        val base = if (season != null && episode != null) {
            buildString {
                append(title)
                append(" S").append(season.toString().padStart(2, '0'))
                append('E').append(episode.toString().padStart(2, '0'))
                if (!episodeTitle.isNullOrBlank()) append(' ').append(episodeTitle)
            }
        } else {
            title.ifBlank { fallbackTitle }
        }
        val safe = base.trim().replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "download" }.take(92)
        return "${safe}_$id.${extension(sourceUrl)}"
    }

    fun extension(url: String): String {
        val suffix = url.substringBefore('?').substringBefore('#').substringAfterLast('/').substringAfterLast('.', "").lowercase().trim()
        return if (suffix.length in 2..5 && suffix.all { it.isLetterOrDigit() } && suffix !in NOT_MEDIA) suffix else "mp4"
    }

    /** Path suffixes that name a script, not the file (`/play/movie.php?...`). */
    private val NOT_MEDIA = setOf("php", "asp", "aspx", "cgi", "jsp", "html", "htm")
}
