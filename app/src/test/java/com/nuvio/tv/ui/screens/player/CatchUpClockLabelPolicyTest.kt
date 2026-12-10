package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.ui.screens.player.CatchUpClockLabelPolicy.AiredDay
import com.nuvio.tv.ui.screens.player.CatchUpClockLabelPolicy.Left
import java.util.Calendar
import org.junit.Assert.assertEquals
import org.junit.Test

class CatchUpClockLabelPolicyTest {
    private fun at(dayOffset: Int, hour: Int): Long = Calendar.getInstance().apply {
        set(2026, Calendar.DECEMBER, 11, hour, 0, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, dayOffset)
    }.timeInMillis

    private val now = at(0, 17)
    private val min = 60_000L

    @Test
    fun `aired today yesterday and earlier this week`() {
        assertEquals("today", AiredDay.TODAY, CatchUpClockLabelPolicy.aired(at(0, 9), now).day)
        assertEquals("yesterday", AiredDay.YESTERDAY, CatchUpClockLabelPolicy.aired(at(-1, 23), now).day)
        assertEquals("earlier", AiredDay.EARLIER, CatchUpClockLabelPolicy.aired(at(-3, 17), now).day)
    }

    @Test
    fun `remaining minutes at 1x and 1_5x`() {
        assertEquals("1x", Left.Minutes(24), CatchUpClockLabelPolicy.left(30 * min, 6 * min, 1f))
        assertEquals("1.5x", Left.Minutes(16), CatchUpClockLabelPolicy.left(30 * min, 6 * min, 1.5f))
    }

    @Test
    fun `under a minute is its own case`() {
        assertEquals("less", Left.LessThanMinute, CatchUpClockLabelPolicy.left(30 * min, 30 * min - 59_000L, 1f))
        assertEquals("past end", Left.LessThanMinute, CatchUpClockLabelPolicy.left(30 * min, 31 * min, 1f))
    }
}
