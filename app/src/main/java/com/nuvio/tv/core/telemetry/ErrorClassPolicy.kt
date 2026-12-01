package com.nuvio.tv.core.telemetry

import com.nuvio.tv.core.analytics.TelemetryErrorName

/**
 * Names a failure by a token that survives R8, for `iptv_index_build.detail`. Never includes message text.
 *
 * This used to trust any class under `kotlin.`, `kotlinx.`, `okhttp3.`, moshi or retrofit2 and report its
 * own simple name. Those libraries are bundled into our dex, so R8 keeps their package but shortens the
 * class name — the detail read `a` or `y3`. It now delegates to [TelemetryErrorName], which names known
 * library types by `is` check and otherwise walks up to a platform (`java.`/`javax.`/`android.`) ancestor.
 */
object ErrorClassPolicy {
    fun of(t: Throwable): String = TelemetryErrorName.of(t)
}
