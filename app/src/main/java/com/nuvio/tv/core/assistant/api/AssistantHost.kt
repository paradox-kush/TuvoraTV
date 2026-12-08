package com.nuvio.tv.core.assistant.api

import kotlinx.coroutines.flow.StateFlow

/**
 * Port: what the assistant needs from the app around it, provided at the composition root (`FeatureWiring.kt`), so
 * the feature names no foreign object. Each platform feeds it honestly; nothing here is a fake of another OS.
 */
interface AssistantHostPort {
    /** The active Tuvora profile; chats are kept per profile (D41). Null before a profile is chosen. */
    val activeProfile: StateFlow<AssistantProfile?>

    /**
     * AppliedSurfaceRefresh (PATTERN §3.0): pull ONE sync surface for the active profile, once, right after an apply
     * confirmed — so the screen behind the panel changes in place without waiting for Realtime. Never a poll.
     */
    fun refreshSurface(surface: String)

    /**
     * Whether this device holds a full (non-anonymous) Tuvora session. Read when Ask opens, never polled: Ask needs
     * the account's collections, rows and playlists, so without one it shows the sign-in gate instead of the chat.
     */
    fun isSignedInToTuvora(): Boolean = true

    /** The system browser (Manage usage, See ChatGPT plans). */
    fun openInBrowser(url: String)

    /**
     * This device's country as the OS reports it (the locale's region, e.g. `GB`), or null when it has none. Each
     * platform reads its own locale; the assistant fills it into tools that need a country instead of asking.
     */
    fun regionCode(): String? = null
}

data class AssistantProfile(val id: String, val name: String)

/** Port: the app's own Tuvora session, for `/api/assistant/tools`. */
interface TuvoraSessionPort {
    /** The signed-in, non-anonymous access token on the hosted backend; null when there is none. */
    suspend fun accessToken(): String?

    /** One refresh of the Supabase session after a 401. True when a new token is in place. */
    suspend fun refresh(): Boolean

    /** `https://tuvora.co` in release builds (a debug build may point at a local nuvio-web). */
    fun webBaseUrl(): String
}
