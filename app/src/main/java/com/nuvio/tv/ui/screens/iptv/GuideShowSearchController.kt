package com.nuvio.tv.ui.screens.iptv

import com.nuvio.tv.core.iptv.BoundedLoad
import com.nuvio.tv.core.iptv.GuideProgrammeSearchPolicy
import com.nuvio.tv.core.iptv.LoadStatus
import com.nuvio.tv.core.iptv.LoadSurface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** What the "Shows in the guide" list shows. [status] is Idle for a query too short to search. */
data class GuideShowSearchState(
    val query: String = "",
    val status: LoadStatus = LoadStatus.Idle,
    val groups: List<GuideProgrammeSearchPolicy.Group> = emptyList(),
)

/**
 * F5: runs the guide's programme search for the search box's text, so the screen only draws. TV twin of
 * NuvioMobile's `GuideShowSearchController`. Debounced (one search per settled query, not per keystroke), the newest
 * query wins, and every search ends — Loaded, Empty or Failed with Retry — through [BoundedLoad] (a store that cannot
 * be read is Failed, never "nothing in the guide"). Runs only when the viewer types or presses Retry: no timer.
 */
class GuideShowSearchController(
    private val scope: CoroutineScope,
    private val search: suspend (query: String) -> List<GuideProgrammeSearchPolicy.Group>,
    private val debounceMs: Long = DEBOUNCE_MS,
) {
    private val _state = MutableStateFlow(GuideShowSearchState())
    val state: StateFlow<GuideShowSearchState> = _state.asStateFlow()
    private var job: Job? = null

    fun onQuery(query: String) = start(query, keepShown = false)

    private fun start(query: String, keepShown: Boolean) {
        if (!keepShown && query == _state.value.query) return
        job?.cancel()
        if (GuideProgrammeSearchPolicy.queryTokens(query).isEmpty()) {
            _state.value = GuideShowSearchState(query = query)
            return
        }
        val shown = if (keepShown) _state.value.groups else emptyList()
        _state.value = GuideShowSearchState(query, BoundedLoad.begin(LoadSurface.GUIDE_SEARCH), shown)
        job = scope.launch {
            delay(debounceMs)
            val outcome = BoundedLoad.run(LoadSurface.GUIDE_SEARCH, isEmpty = { it.isEmpty() }) { search(query) }
            _state.value = GuideShowSearchState(query, outcome.status, outcome.valueOrNull().orEmpty())
        }
    }

    /** Search the same query again (Retry, or a reminder/lineup change), keeping what is shown until the answer lands. */
    fun refresh() = start(_state.value.query, keepShown = true)

    fun retry() = refresh()

    /** The search box closed: stop any search in flight and forget the query. */
    fun clear() {
        job?.cancel()
        _state.value = GuideShowSearchState()
    }

    companion object {
        const val DEBOUNCE_MS = 300L
    }
}
