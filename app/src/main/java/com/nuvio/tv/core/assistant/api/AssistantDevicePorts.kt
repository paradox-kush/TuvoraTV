package com.nuvio.tv.core.assistant.api

/**
 * Port: the data Tuvora Assistant's DEVICE tools read (PATTERN §11.1) — the title database through the app's own TMDB
 * access, and this profile's own watch data and stored TV guide. Provided at the composition root
 * (`FeatureWiring.kt`), so the feature names no foreign object. Nothing here touches Tuvora's servers.
 *
 * Every read is local except [titleDatabase], which leaves from this device to TMDB (as every poster row of the app
 * already does). What reaches the model is decided by the shaping policies in `internal/device`, never here.
 */
interface AssistantDeviceDataPort {
    /**
     * GET one TMDB v3 endpoint ([path] like `discover/movie`) with [query] (values already URL-encoded), using the
     * app's own key. Returns the body; throws on any failure (no connection, non-2xx, timeout) — never an empty body
     * dressed up as "nothing found".
     */
    suspend fun titleDatabase(path: String, query: Map<String, String>): String

    /** The app's TMDB language (`en-GB`), for titles in the language the person reads. */
    fun titleLanguage(): String

    /** This profile's watch progress, as stored on this device (synced rows included). */
    suspend fun watchProgress(): List<WatchProgressFact>

    /** This profile's watched marks, as stored on this device. */
    suspend fun watched(): List<WatchedFact>

    /**
     * The stored guide (never a provider request): programmes on this profile's own channels overlapping
     * [fromMs, toMs). With [query], programmes whose title or channel matches it; without, the person's favourite
     * channels. At most [limit] programmes.
     */
    suspend fun guide(query: String?, fromMs: Long, toMs: Long, limit: Int): GuideRead
}

/** One title this profile has progress in. [id] is the app's own meta id (`tt…`, `tmdb:…`, or an IPTV id). */
data class WatchProgressFact(
    val id: String,
    /** `movie` or `series` (anything else is not a title-database title). */
    val type: String,
    val name: String,
    val posterUrl: String?,
    val season: Int?,
    val episode: Int?,
    /** 0–100 of the movie or of the episode reached. */
    val percent: Int,
    val finished: Boolean,
    val updatedAtMs: Long,
)

/** One watched mark (a movie, or an episode of [id]). */
data class WatchedFact(
    val id: String,
    val type: String,
    val name: String,
    val posterUrl: String?,
    val year: Int?,
    val season: Int?,
    val episode: Int?,
    val markedAtMs: Long,
)

/** A read of the stored guide: programmes (possibly none), no stored guide at all, or a failed read. Never mixed. */
sealed interface GuideRead {
    data class Ok(val programmes: List<GuideProgrammeFact>) : GuideRead
    /** No playlist has a stored guide, or no channel matched. Says which, so the reply can be honest. */
    data class Nothing(val cause: GuideEmptyCause) : GuideRead
    data object Failed : GuideRead
}

enum class GuideEmptyCause { NO_GUIDE, NO_FAVOURITE_CHANNELS, NO_MATCH }

data class GuideProgrammeFact(val channel: String, val title: String, val startMs: Long, val endMs: Long)

/**
 * Port: the assistant's own choices on this device (PATTERN §4.6, §7), for the ChatGPT connection here — never per
 * profile, never per question, never synced.
 */
interface AssistantPrefsPort {
    /**
     * The version of the data-use notice shown with this connection (on the connect screen, or once as a banner for
     * a connection made before the notice existed); null = never shown. Connecting after seeing it is the consent.
     */
    suspend fun dataNoticeVersion(): Int?
    suspend fun recordDataNotice(version: Int)
    /** Disconnecting forgets it: the next connect shows the notice again. */
    suspend fun clearDataNotice()

    /** Assistant settings › "Use this profile's watch history": on unless the person turned it off. */
    suspend fun watchSharingOn(): Boolean
    suspend fun setWatchSharingOn(on: Boolean)
}
