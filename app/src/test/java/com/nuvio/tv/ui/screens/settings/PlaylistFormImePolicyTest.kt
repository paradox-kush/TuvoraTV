package com.nuvio.tv.ui.screens.settings

import androidx.compose.ui.text.input.ImeAction
import com.nuvio.tv.core.iptv.XtreamAccount
import com.nuvio.tv.ui.screens.settings.PlaylistFormImePolicy.After
import com.nuvio.tv.ui.screens.settings.PlaylistFormImePolicy.Field
import org.junit.Assert.assertEquals
import org.junit.Test

/** UX276: the Next chain of the Add playlist form, per source type. */
class PlaylistFormImePolicyTest {

    private fun chain(sourceType: String, manual: Boolean = true) =
        PlaylistFormImePolicy.requiredChain(sourceType, manual).map { PlaylistFormImePolicy.forField(it) }

    @Test
    fun `xtream details run Next Next then Done to Save`() {
        assertEquals(
            "server and username go on, password hands over to Save",
            listOf(
                PlaylistFormImePolicy.Ime(ImeAction.Next, After.START_NEXT_FIELD),
                PlaylistFormImePolicy.Ime(ImeAction.Next, After.START_NEXT_FIELD),
                PlaylistFormImePolicy.Ime(ImeAction.Done, After.FOCUS_SAVE),
            ),
            chain(XtreamAccount.SOURCE_XTREAM),
        )
    }

    @Test
    fun `a pasted xtream link is a single Done to Save`() {
        assertEquals("one field", listOf(PlaylistFormImePolicy.Ime(ImeAction.Done, After.FOCUS_SAVE)), chain(XtreamAccount.SOURCE_XTREAM, manual = false))
    }

    @Test
    fun `an M3U link is a single Done to Save`() {
        assertEquals("one field", listOf(PlaylistFormImePolicy.Ime(ImeAction.Done, After.FOCUS_SAVE)), chain(XtreamAccount.SOURCE_URL))
    }

    @Test
    fun `stalker runs Next from the portal to the MAC then Done to Save`() {
        assertEquals(
            "portal then MAC",
            listOf(
                PlaylistFormImePolicy.Ime(ImeAction.Next, After.START_NEXT_FIELD),
                PlaylistFormImePolicy.Ime(ImeAction.Done, After.FOCUS_SAVE),
            ),
            chain(XtreamAccount.SOURCE_STALKER),
        )
    }

    @Test
    fun `only the last required field of a chain hands over to Save`() {
        listOf(XtreamAccount.SOURCE_XTREAM, XtreamAccount.SOURCE_URL, XtreamAccount.SOURCE_STALKER).forEach { type ->
            val afters = chain(type).map { it.after }
            assertEquals("$type ends on Save", After.FOCUS_SAVE, afters.last())
            assertEquals("$type has one Save hand-over", 1, afters.count { it == After.FOCUS_SAVE })
        }
    }

    @Test
    fun `optional fields hide the keyboard and stay on the row`() {
        assertEquals("never submits", PlaylistFormImePolicy.Ime(ImeAction.Done, After.STAY_ON_ROW), PlaylistFormImePolicy.forField(Field.OTHER))
    }

    @Test
    fun `a file playlist has no typed required field`() {
        assertEquals("picker only", emptyList<Field>(), PlaylistFormImePolicy.requiredChain(XtreamAccount.SOURCE_FILE, true))
    }
}
