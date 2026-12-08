package com.nuvio.tv.core.assistant.internal

/** What opening "Ask" does right now. */
enum class AskEntry {
    /** Kids profile or a self-hosted backend: no assistant at all, no sidebar entry. */
    Hidden,

    /** No Tuvora account on this TV: Ask is offered, and opening it shows the sign-in gate before any request. */
    NeedsTuvoraAccount,

    /** Open the chat (or the ChatGPT connect page). */
    Ready,
}

/**
 * Whether this TV offers "Ask" right now. Kids profiles have no assistant (owner decision; the sidebar entry is
 * hidden, and an open panel closes when the profile switches to a kid's). A self-hosted build has none either: the
 * assistant's tools and the pairing relay exist only on Tuvora's own backend.
 *
 * A profile or device with no Tuvora account is still offered Ask (owner decision 2026-12-08, DR-56): opening it
 * shows "Ask needs a Tuvora account" with Sign in, before any relay or ChatGPT request (F14, F17).
 */
object AssistantEntryPolicy {
    fun entry(activeProfileIsKids: Boolean?, selfHosted: Boolean, signedInToTuvora: Boolean): AskEntry = when {
        selfHosted || activeProfileIsKids != false -> AskEntry.Hidden
        !signedInToTuvora -> AskEntry.NeedsTuvoraAccount
        else -> AskEntry.Ready
    }

    /** The sidebar entry: shown in every state but [AskEntry.Hidden]. Signing in is not a condition for being offered. */
    fun available(activeProfileIsKids: Boolean?, selfHosted: Boolean): Boolean =
        entry(activeProfileIsKids, selfHosted, signedInToTuvora = true) != AskEntry.Hidden

    /** The gate alone, for the panel's own open (the profile and build were already checked by [available]). */
    fun onOpen(signedInToTuvora: Boolean): AskEntry =
        if (signedInToTuvora) AskEntry.Ready else AskEntry.NeedsTuvoraAccount
}
