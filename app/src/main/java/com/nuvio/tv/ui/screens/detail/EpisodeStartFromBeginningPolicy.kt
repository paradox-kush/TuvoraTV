package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.domain.model.WatchProgress

/**
 * Fork: whether an episode's options offer "Start from beginning". A resume from MDBList, Simkl or
 * Trakt playback can carry only a percentage (position 0), and the player still resumes it, so the
 * escape hatch has to be there too. Same rule as every other resume surface: [WatchProgress.isInProgress].
 */
internal object EpisodeStartFromBeginningPolicy {
    fun offers(progress: WatchProgress?): Boolean = progress?.isInProgress() == true
}
