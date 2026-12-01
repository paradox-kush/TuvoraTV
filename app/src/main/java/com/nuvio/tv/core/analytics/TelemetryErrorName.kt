package com.nuvio.tv.core.analytics

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.nuvio.tv.core.iptv.EpgTableMissingListingsException
import com.nuvio.tv.core.iptv.EpgTableTruncatedException
import com.nuvio.tv.core.iptv.FailoverAuthRejectedException
import com.nuvio.tv.core.iptv.FailoverInvalidResponseException
import com.nuvio.tv.core.iptv.HttpStatusException
import com.nuvio.tv.core.iptv.IptvLoadTimeoutException
import com.nuvio.tv.core.iptv.PanelHostFastFailException
import com.nuvio.tv.core.iptv.PanelHostFastFailIOException
import com.nuvio.tv.core.iptv.XtreamAccountInactiveException
import com.nuvio.tv.core.iptv.XtreamAuthRejectedException
import com.nuvio.tv.core.iptv.XtreamParseException
import com.nuvio.tv.core.iptv.stalker.StalkerAuthException
import com.nuvio.tv.core.iptv.stalker.StalkerDeviceConflictException
import com.nuvio.tv.core.iptv.stalker.StalkerLineupUnavailableException
import com.nuvio.tv.core.iptv.stalker.StalkerPortalRefusedException
import com.nuvio.tv.core.iptv.stalker.StalkerSessionUnavailableException
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.SerializationException

/**
 * Names a failure for telemetry (`iptv_load.error_type`, `epg_ingest.error_class`, `iptv_index_build.detail`,
 * the playback failure code, `app_crash_report.exception_name`, …) with a token that survives R8. The TV twin of NuvioMobile's
 * `core/telemetry/api/TelemetryErrorName` (same intent, hand-ported: TV is its own codebase).
 *
 * Why: TV reported `it::class.java.simpleName`, and a release build renames our classes AND the bundled
 * libraries' (kotlinx, okhttp3, moshi keep their package but get short names), so 14 days of
 * `guide_history` failures read `h3`, `o3`, `y0`, `a`, `y3`, `b` — nothing anyone could act on.
 *
 * So nothing here trusts a bundled class's NAME:
 *  1. A failure carrying an HTTP status (anywhere in its cause chain) is `http_<status>`.
 *  2. Known app and library types are matched by `is` (R8 rewrites the reference with the class, so the
 *     check survives) and named by a fixed string from this file, most specific first.
 *  3. Anything else walks up to its nearest PLATFORM ancestor (`java.`, `javax.`, `android.`): those live in
 *     the OS, not our dex, so R8 cannot rename them. A renamed `IOException` subclass reports `IOException`.
 *
 * Never reads the message: messages carry hosts, URLs and credentials.
 */
object TelemetryErrorName {
    const val NONE = "none"
    const val OTHER = "Throwable"

    fun of(error: Throwable?): String {
        if (error == null) return NONE
        statusOf(error)?.let { return http(it) }
        known(error)?.let { return it }
        return platformAncestor(error)
    }

    /** `http_403`; a value outside the HTTP range is `http_other`, so the vocabulary stays closed. */
    fun http(status: Int): String = if (status in 100..599) "http_$status" else "http_other"

    private fun statusOf(error: Throwable): Int? {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < MAX_CAUSE_DEPTH) {
            when (cur) {
                is HttpStatusException -> return cur.status
                is retrofit2.HttpException -> return cur.code()
                is HttpDataSource.InvalidResponseCodeException -> return cur.responseCode
            }
            cur = cur.cause?.takeIf { it !== cur }
            depth++
        }
        return null
    }

    private fun known(error: Throwable): String? = when (error) {
        // IPTV's own types. Subclasses before their parents.
        is EpgTableMissingListingsException -> "EpgTableMissingListingsException"
        is EpgTableTruncatedException -> "EpgTableTruncatedException"
        is IptvLoadTimeoutException -> "IptvLoadTimeoutException"
        is XtreamParseException -> "XtreamParseException"
        is XtreamAuthRejectedException -> "XtreamAuthRejectedException"
        is XtreamAccountInactiveException -> "XtreamAccountInactiveException"
        is FailoverInvalidResponseException -> "FailoverInvalidResponseException"
        is FailoverAuthRejectedException -> "FailoverAuthRejectedException"
        is PanelHostFastFailException -> "PanelHostFastFailException"
        is PanelHostFastFailIOException -> "PanelHostFastFailIOException"
        is StalkerLineupUnavailableException -> "StalkerLineupUnavailableException"
        is StalkerAuthException -> "StalkerAuthException"
        is StalkerDeviceConflictException -> "StalkerDeviceConflictException"
        is StalkerPortalRefusedException -> "StalkerPortalRefusedException"
        is StalkerSessionUnavailableException -> "StalkerSessionUnavailableException"
        // Bundled libraries R8 may rename (their package survives, the class name does not).
        is TimeoutCancellationException -> "TimeoutCancellationException"
        is JsonEncodingException -> "JsonEncodingException"
        is JsonDataException -> "JsonDataException"
        is SerializationException -> "SerializationException"
        is PlaybackException -> "PlaybackException"
        else -> null
    }

    private fun platformAncestor(error: Throwable): String {
        var c: Class<*>? = error.javaClass
        while (c != null) {
            val name = c.name
            if (PLATFORM_PREFIXES.any(name::startsWith)) return c.simpleName.ifEmpty { OTHER }
            c = c.superclass
        }
        return OTHER
    }

    private const val MAX_CAUSE_DEPTH = 6

    /** Classes the OS provides — never in our dex, so never renamed. (`androidx.` is bundled: not listed.) */
    private val PLATFORM_PREFIXES = listOf("java.", "javax.", "android.")
}
