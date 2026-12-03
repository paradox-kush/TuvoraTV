package com.nuvio.tv.ui.screens.party

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.core.party.PartyMedia
import com.nuvio.tv.core.party.PartyRepository
import com.nuvio.tv.core.party.PartyServerResolution
import com.nuvio.tv.ui.components.NuvioUndoToast

/**
 * "Watch with the party": opens the party's title as THIS device knows it. A media-server title is
 * mapped onto this device's own connection to the same server; without one [onNotConnected] runs so
 * the screen can say why ([PartyServerNotice]) instead of landing on a title that can never play.
 * Returns whether anything was opened.
 */
internal fun openPartyMedia(
    repository: PartyRepository,
    media: PartyMedia,
    open: (PartyMedia) -> Unit,
    onNotConnected: () -> Unit,
): Boolean = when (val resolution = repository.localize(media)) {
    PartyServerResolution.NotServer -> {
        open(media)
        true
    }
    is PartyServerResolution.Local -> {
        open(resolution.media)
        true
    }
    PartyServerResolution.NotConnected -> {
        onNotConnected()
        false
    }
}

/**
 * The "this device isn't connected to the party's server" notice, drawn in-app with the TV message
 * component. DR-12: it stays until dismissed — Close takes focus; BACK or an arrow also dismisses.
 */
@Composable
internal fun PartyServerNotice(
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    NuvioUndoToast(
        message = stringResource(R.string.party_server_not_connected),
        actionLabel = stringResource(R.string.action_close),
        onAction = onDismiss,
        onDismiss = onDismiss,
        durationMillis = Long.MAX_VALUE,
        modifier = modifier,
    )
}
