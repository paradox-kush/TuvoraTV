package com.nuvio.tv.ui.screens.settings

import androidx.compose.ui.text.input.ImeAction
import com.nuvio.tv.core.iptv.XtreamAccount

/**
 * UX276: what the on-screen keyboard's action key (and hardware ENTER) does on each field of the Add playlist form.
 *
 * A form is typed top to bottom without BACK: every field that has another required field below it uses
 * [ImeAction.Next], which ends editing, hides the keyboard and starts editing the next field. The LAST required field
 * of the source type uses [ImeAction.Done]: it hides the keyboard and moves focus to Save. It never submits — only OK on
 * Save does. Optional fields keep Done with "hide and stay on the row".
 *
 * Pure so the chain tests without Compose, per source type.
 */
internal object PlaylistFormImePolicy {

    /** The form fields that take part in the Next chain. Everything else is [OTHER]. */
    enum class Field { XTREAM_SERVER, XTREAM_USERNAME, XTREAM_PASSWORD, XTREAM_LINK, M3U_URL, STALKER_PORTAL, STALKER_MAC, OTHER }

    /** What happens after the keyboard's action key ends editing the field. */
    enum class After { START_NEXT_FIELD, FOCUS_SAVE, STAY_ON_ROW }

    data class Ime(val imeAction: ImeAction, val after: After)

    fun forField(field: Field): Ime = when (field) {
        Field.XTREAM_SERVER, Field.XTREAM_USERNAME, Field.STALKER_PORTAL -> Ime(ImeAction.Next, After.START_NEXT_FIELD)
        Field.XTREAM_PASSWORD, Field.XTREAM_LINK, Field.M3U_URL, Field.STALKER_MAC -> Ime(ImeAction.Done, After.FOCUS_SAVE)
        Field.OTHER -> Ime(ImeAction.Done, After.STAY_ON_ROW)
    }

    /** The required fields of [sourceType] in focus order (Xtream: [manualMode] picks details vs a pasted link). */
    fun requiredChain(sourceType: String, manualMode: Boolean): List<Field> = when (sourceType) {
        XtreamAccount.SOURCE_XTREAM ->
            if (manualMode) listOf(Field.XTREAM_SERVER, Field.XTREAM_USERNAME, Field.XTREAM_PASSWORD) else listOf(Field.XTREAM_LINK)
        XtreamAccount.SOURCE_URL -> listOf(Field.M3U_URL)
        XtreamAccount.SOURCE_STALKER -> listOf(Field.STALKER_PORTAL, Field.STALKER_MAC)
        else -> emptyList()
    }
}
