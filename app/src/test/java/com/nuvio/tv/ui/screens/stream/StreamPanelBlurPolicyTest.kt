package com.nuvio.tv.ui.screens.stream

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamPanelBlurPolicyTest {
    @Test
    fun `blur is off below Android 12`() {
        assertEquals("API 30 has no RenderEffect", false, StreamPanelBlurPolicy.isEnabled(30))
        assertEquals("API 28 stays plain", false, StreamPanelBlurPolicy.isEnabled(28))
    }

    @Test
    fun `blur is on from Android 12`() {
        assertEquals("API 31 is the first with blur", true, StreamPanelBlurPolicy.isEnabled(31))
        assertEquals("API 34 blurs", true, StreamPanelBlurPolicy.isEnabled(34))
    }
}
