package com.nuvio.tv.playback.wiring

import com.nuvio.tv.core.analytics.PostHogPrivacy
import com.nuvio.tv.core.telemetry.DiagArea
import com.nuvio.tv.core.telemetry.TelemetryHolder
import com.nuvio.tv.playback.core.LiveDisplaySwitchReport
import com.nuvio.tv.playback.core.LiveDisplaySwitchSink
import com.posthog.PostHog

// Fork (B316): one `live_display_switch` event per live tune, plus a breadcrumb so a user report shows it.
object PostHogLiveDisplaySwitchSink : LiveDisplaySwitchSink {
    const val EVENT = "live_display_switch"

    override fun report(report: LiveDisplaySwitchReport) {
        runCatching {
            TelemetryHolder.recorder?.record(DiagArea.PLAYBACK, "display_switch", report.toBreadcrumbFields())
        }
        runCatching {
            PostHog.capture(EVENT, properties = PostHogPrivacy.sanitize(report.toProperties()))
        }
    }
}
