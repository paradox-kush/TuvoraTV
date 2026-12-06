package com.nuvio.tv.core.assistant.internal

/**
 * Whether this TV offers "Ask" right now. Kids profiles have no assistant (owner decision; the sidebar entry is
 * hidden, and an open panel closes when the profile switches to a kid's). A self-hosted build has none either: the
 * assistant's tools and the pairing relay exist only on Tuvora's own backend.
 */
object AssistantEntryPolicy {
    fun available(activeProfileIsKids: Boolean?, selfHosted: Boolean): Boolean =
        !selfHosted && activeProfileIsKids == false
}
