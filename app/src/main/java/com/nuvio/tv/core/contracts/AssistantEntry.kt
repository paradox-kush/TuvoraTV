package com.nuvio.tv.core.contracts

import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.StateFlow

/**
 * Neutral seam between upstream-aligned code (MainActivity's sidebar) and the fork's assistant, "Ask". The fork side
 * implements and binds it in `core/di/AssistantModule`; nothing upstream-aligned names an assistant type.
 */
interface AssistantEntry {
    /** Whether the sidebar shows "Ask": false on a Kids profile (no assistant for kids) and in self-hosted builds. */
    val available: StateFlow<Boolean>

    /** The sidebar's "Ask" was pressed (DR-47): opens the panel over the current screen. */
    fun open()

    /**
     * The panel and its connect screen, drawn inside the activity's root. Draws nothing while closed. A pick in an
     * answer calls [onOpenTitle] with the app's own content type and id (`movie`/`series`, `tmdb:603` or `tt…`), so
     * the shell opens its details page; the panel closes itself first and never navigates. [onSignIn] opens the TV's
     * own Tuvora sign-in screen (the panel's "Ask needs a Tuvora account" gate, after the panel has closed).
     */
    @Composable
    fun Host(onOpenTitle: (type: String, id: String, name: String) -> Unit, onSignIn: () -> Unit)
}
