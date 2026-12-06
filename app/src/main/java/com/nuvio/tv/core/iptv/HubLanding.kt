package com.nuvio.tv.core.iptv

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** DR-40: where a playlist save goes. An add lands on the new playlist's Live TV tab; an edit returns to the list. */
sealed interface AfterSaveDestination {
    data object BackToList : AfterSaveDestination
    data class LiveTvOf(val accountId: String) : AfterSaveDestination
}

object AfterSavePolicy {
    fun after(isEdit: Boolean, savedId: String?): AfterSaveDestination =
        if (isEdit || savedId == null) AfterSaveDestination.BackToList else AfterSaveDestination.LiveTvOf(savedId)
}

/**
 * Process-wide, in-memory request: "open the IPTV hub on this playlist, Live TV tab". Raised by every add
 * path (add dialog, phone pairing, setup code); the nav host opens the hub, and the hub view model applies
 * it once the playlist is in its list, then consumes it.
 */
object HubLanding {
    const val MAX_AGE_MS = 60_000L

    data class Request(val accountId: String, val createdAtMs: Long)

    private val _pending = MutableStateFlow<Request?>(null)
    val pending: StateFlow<Request?> = _pending

    fun request(accountId: String, nowMs: Long = System.currentTimeMillis()) {
        _pending.value = Request(accountId, nowMs)
    }

    fun consume(request: Request) {
        _pending.compareAndSet(request, null)
    }

    fun isStale(request: Request, nowMs: Long): Boolean = nowMs - request.createdAtMs > MAX_AGE_MS

    /** The playlist id to land on now, or null (no request, stale, or the playlist has not arrived yet). */
    fun resolve(request: Request?, accountIds: List<String>, nowMs: Long): String? =
        request?.takeIf { !isStale(it, nowMs) && it.accountId in accountIds }?.accountId
}

/** DR-40: how the nav host opens the hub for a [HubLanding] request: no leftover Settings, no second hub entry. */
object HubLandingNavPolicy {
    sealed interface Plan {
        /** The hub is already on the back stack: pop back to it. */
        data object ReturnToHub : Plan
        /** Open the hub and pop the add/settings/pairing route we came from. */
        data class NavigateAndPop(val route: String) : Plan
        data object NavigateOnly : Plan
    }

    fun plan(currentRoute: String?, hubInStack: Boolean, hubRoute: String, popRoutes: Set<String>): Plan = when {
        hubInStack -> Plan.ReturnToHub
        currentRoute != null && currentRoute != hubRoute && currentRoute in popRoutes -> Plan.NavigateAndPop(currentRoute)
        else -> Plan.NavigateOnly
    }
}
