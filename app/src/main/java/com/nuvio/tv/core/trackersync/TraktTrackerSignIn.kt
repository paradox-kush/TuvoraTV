package com.nuvio.tv.core.trackersync

import com.nuvio.tv.data.local.TraktAuthState

/** Trakt's stored auth -> the neutral sign-in the "keep tracker sign-ins" feature moves (twin of Mobile's). */
internal fun TraktAuthState.toTrackerSignIn(): TrackerSignIn? {
    if (!isAuthenticated) return null
    return TrackerSignIn(
        accessToken = accessToken!!,
        refreshToken = refreshToken,
        issuedAtEpochSec = createdAt,
        expiresInSec = expiresIn?.toLong(),
        userId = userSlug,
        username = username,
    )
}
