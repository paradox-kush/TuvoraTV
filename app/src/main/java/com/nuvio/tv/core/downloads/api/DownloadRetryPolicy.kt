package com.nuvio.tv.core.downloads.api

/** What went wrong with one attempt. Built by the transfer, judged by [DownloadRetryPolicy]. */
sealed interface DownloadFailure {
    data class Http(val code: Int) : DownloadFailure
    data class Io(val timedOut: Boolean) : DownloadFailure

    /** The device had no network when the attempt failed. */
    data object Offline : DownloadFailure

    /** The source would not mint a link for a deferred stream. */
    data object MintFailed : DownloadFailure

    /** The answer was not the video: a playlist, a manifest or a page. */
    data class NotMedia(val kind: DownloadPayloadPolicy.Kind) : DownloadFailure

    /** The body ended before the declared length, or a length-less body was implausibly small. */
    data object ShortRead : DownloadFailure
    data class NoSpace(val needBytes: Long?, val freeBytes: Long) : DownloadFailure
    data object DriveMissing : DownloadFailure
}

/**
 * Retry or give up, and with which reason. Pure. Mobile retries 408/429/5xx and I/O up to 4 times
 * (`shouldRetryAndroidDownload`); TV keeps that and adds what its links need:
 * - a link that can be renewed (a deferred Stalker edition) is re-minted after a refusal;
 * - a single-use link that cannot be renewed never re-requests a spent token: it fails with the reason;
 * - an expiring (debrid) link refused with 401/403/404/410 is LINK_EXPIRED, not "provider refused";
 * - offline does not use an attempt, it waits for the network.
 * A failure never leaves a playlist or a page behind as a "download": [Decision.Fail.keepPartial] is false then.
 */
object DownloadRetryPolicy {
    const val MAX_RETRIES = 4
    const val BASE_DELAY_MS = 10_000L
    const val MAX_DELAY_MS = 5 * 60_000L
    const val NETWORK_RECHECK_MS = 30_000L

    sealed interface Decision {
        data class Retry(val delayMs: Long) : Decision
        data object WaitForNetwork : Decision
        data class Fail(val problem: DownloadProblem, val keepPartial: Boolean, val needBytes: Long? = null, val freeBytes: Long? = null) : Decision
    }

    fun backoffMs(retryCount: Int): Long {
        var d = BASE_DELAY_MS
        repeat(retryCount.coerceIn(0, 10)) { d = (d * 3).coerceAtMost(MAX_DELAY_MS) }
        return d
    }

    fun decide(failure: DownloadFailure, linkKind: DownloadLinkKind, canRenew: Boolean, retryCount: Int): Decision {
        val retriesLeft = retryCount < MAX_RETRIES
        val retry = Decision.Retry(backoffMs(retryCount))
        return when (failure) {
            DownloadFailure.Offline -> Decision.WaitForNetwork
            is DownloadFailure.NoSpace -> Decision.Fail(DownloadProblem.NO_SPACE, keepPartial = true, failure.needBytes, failure.freeBytes)
            DownloadFailure.DriveMissing -> Decision.Fail(DownloadProblem.DRIVE_MISSING, keepPartial = true)
            DownloadFailure.MintFailed -> if (retriesLeft) retry else Decision.Fail(DownloadProblem.PROVIDER_REFUSED, keepPartial = true)
            is DownloadFailure.NotMedia -> when (failure.kind) {
                DownloadPayloadPolicy.Kind.HLS_PLAYLIST, DownloadPayloadPolicy.Kind.DASH_MANIFEST ->
                    Decision.Fail(DownloadProblem.UNSUPPORTED_FORMAT, keepPartial = false)
                else -> when {
                    canRenew && retriesLeft -> retry
                    linkKind == DownloadLinkKind.SINGLE_USE -> Decision.Fail(DownloadProblem.SINGLE_USE_LINK, keepPartial = false)
                    linkKind == DownloadLinkKind.EXPIRING -> Decision.Fail(DownloadProblem.LINK_EXPIRED, keepPartial = false)
                    else -> Decision.Fail(DownloadProblem.NOT_A_VIDEO, keepPartial = false)
                }
            }
            is DownloadFailure.Http -> http(failure.code, linkKind, canRenew, retriesLeft, retry)
            is DownloadFailure.Io, DownloadFailure.ShortRead -> when {
                // The token is spent: asking again would only fetch an error, so say why now.
                linkKind == DownloadLinkKind.SINGLE_USE && !canRenew -> Decision.Fail(DownloadProblem.SINGLE_USE_LINK, keepPartial = false)
                retriesLeft -> retry
                else -> Decision.Fail(DownloadProblem.NETWORK, keepPartial = true)
            }
        }
    }

    private fun http(code: Int, kind: DownloadLinkKind, canRenew: Boolean, retriesLeft: Boolean, retry: Decision.Retry): Decision = when {
        code == 401 || code == 403 || code == 404 || code == 410 -> when {
            canRenew && retriesLeft -> retry
            kind == DownloadLinkKind.SINGLE_USE -> Decision.Fail(DownloadProblem.SINGLE_USE_LINK, keepPartial = false)
            kind == DownloadLinkKind.EXPIRING -> Decision.Fail(DownloadProblem.LINK_EXPIRED, keepPartial = false)
            else -> Decision.Fail(DownloadProblem.PROVIDER_REFUSED, keepPartial = true)
        }
        code == 408 || code == 429 || code in 500..599 ->
            if (retriesLeft) retry else Decision.Fail(DownloadProblem.NETWORK, keepPartial = true)
        else -> Decision.Fail(DownloadProblem.PROVIDER_REFUSED, keepPartial = true)
    }
}
