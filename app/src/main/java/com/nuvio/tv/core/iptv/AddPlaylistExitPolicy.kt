package com.nuvio.tv.core.iptv

/** Where the Add playlist flow was opened from (B290, style guide 7.5 / DR-43: Back returns to the opener). */
enum class AddPlaylistOrigin { HUB, SETTINGS }

/**
 * B290: Back out of an Add playlist flow opened on the IPTV hub returns to the hub, not to Settings > IPTV playlists.
 * Pure, so the nav host's decision tests without a NavController. Twin of the Mobile / Desktop policy of the same name.
 *
 * The flow root is the first screen the opener showed (here the add dialog). At the root with a HUB origin the exit is
 * RETURN_TO_HUB; everywhere else it is POP_ONE (a second step inside the flow goes back one step first).
 */
object AddPlaylistExitPolicy {
    enum class Exit { RETURN_TO_HUB, POP_ONE }

    fun onExit(origin: AddPlaylistOrigin, atFlowRoot: Boolean): Exit =
        if (origin == AddPlaylistOrigin.HUB && atFlowRoot) Exit.RETURN_TO_HUB else Exit.POP_ONE

    /**
     * The origin of an `IptvSettings?add=…` entry: an add dialog opened on entry came from a hub (or Sports, which
     * reaches the same settings route), a plain entry from Settings.
     */
    fun originOf(openAddOnEntry: Boolean): AddPlaylistOrigin =
        if (openAddOnEntry) AddPlaylistOrigin.HUB else AddPlaylistOrigin.SETTINGS

    /**
     * What dismissing the add dialog (Back, Cancel) without a save does on the page. Only an entry that opened the
     * dialog itself leaves the page; the dialog opened later from the playlist list just closes.
     */
    fun dialogDismissExit(openAddOnEntry: Boolean, dialogOpenedOnEntry: Boolean): Exit =
        onExit(originOf(openAddOnEntry), atFlowRoot = dialogOpenedOnEntry)
}
