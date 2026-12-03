package com.nuvio.tv.ui.screens.player.clean

import androidx.lifecycle.ViewModel
import com.nuvio.tv.core.radar.LiveNowShowingGame
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject

/**
 * S1b: the live player's Game control state — the game route id for what the channel is showing now, or null. The route
 * asks [check] while the player is resumed; the decision is the shared [com.nuvio.tv.core.radar.NowShowingGamePolicy].
 */
@HiltViewModel
class LiveNowShowingViewModel @Inject constructor(
    private val lookup: LiveNowShowingGame,
) : ViewModel() {
    private val _gameId = MutableStateFlow<String?>(null)
    val gameId: StateFlow<String?> = _gameId.asStateFlow()

    suspend fun check(channelId: String?, channelName: String?) {
        if (channelId.isNullOrBlank() || channelName.isNullOrBlank()) { _gameId.value = null; return }
        _gameId.value = try {
            lookup.gameIdFor(channelId, channelName, System.currentTimeMillis())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        /** The decision is local and cheap; the guide behind it is re-asked only once its programme ends (GuideCache). */
        const val RECHECK_MS = 60_000L
    }
}
