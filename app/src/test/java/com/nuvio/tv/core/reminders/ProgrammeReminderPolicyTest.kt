package com.nuvio.tv.core.reminders

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** TV twin of NuvioMobile's `ProgrammeReminderPolicyTest` (F5 "Remind"), minus OS scheduling (TV has none). */
class ProgrammeReminderPolicyTest {
    private val min = 60_000L
    private val now = 1_800_000_000_000L
    private fun r(startMs: Long, channel: String = "live:1", title: String = "News") =
        ProgrammeReminder(channel, "Channel", title, startMs, startMs + 60 * min)

    @Test
    fun `toggle adds a future airing and removes it again`() {
        val one = ProgrammeReminderPolicy.toggle(emptyList(), r(now + 60 * min), now)
        assertEquals("added", 1, one.size)
        assertEquals("removed", emptyList<ProgrammeReminder>(), ProgrammeReminderPolicy.toggle(one, r(now + 60 * min), now))
    }

    @Test
    fun `an airing that already started cannot get a reminder`() {
        assertEquals("not added", emptyList<ProgrammeReminder>(), ProgrammeReminderPolicy.toggle(emptyList(), r(now - min), now))
    }

    @Test
    fun `prune drops reminders past their grace and keeps the order by start`() {
        val list = listOf(r(now + 30 * min), r(now - 10 * min), r(now - min))
        assertEquals("pruned and sorted", listOf(now - min, now + 30 * min), ProgrammeReminderPolicy.prune(list, now).map { it.startMs })
    }

    @Test
    fun `prune keeps at most the stored cap`() {
        val many = (1..(ProgrammeReminderPolicy.MAX_STORED + 20)).map { r(now + it * min, channel = "live:$it") }
        assertEquals("capped", ProgrammeReminderPolicy.MAX_STORED, ProgrammeReminderPolicy.prune(many, now).size)
    }

    @Test
    fun `the in-app card shows from the lead time until the grace after the start`() {
        val list = listOf(r(now + 4 * min), r(now + 30 * min), r(now - min, channel = "live:2"))
        assertEquals("due soonest first", listOf(now - min, now + 4 * min), ProgrammeReminderPolicy.due(list, now).map { it.startMs })
        val closed = setOf(ProgrammeReminderPolicy.idOf("live:2", now - min))
        assertEquals("minus the dismissed", listOf(now + 4 * min), ProgrammeReminderPolicy.due(list, now, closed).map { it.startMs })
    }

    @Test
    fun `the card appears exactly five minutes before and leaves two minutes after the start`() {
        val reminder = r(now)
        assertTrue("at start minus lead", ProgrammeReminderPolicy.due(listOf(reminder), now - ProgrammeReminderPolicy.LEAD_MS).isNotEmpty())
        assertTrue("not before", ProgrammeReminderPolicy.due(listOf(reminder), now - ProgrammeReminderPolicy.LEAD_MS - 1).isEmpty())
        assertTrue("not at start plus grace", ProgrammeReminderPolicy.due(listOf(reminder), now + ProgrammeReminderPolicy.GRACE_AFTER_START_MS).isEmpty())
    }

    @Test
    fun `the host sleeps until the next card change and not at all with nothing pending`() {
        assertEquals("next appearance", now + 25 * min, ProgrammeReminderPolicy.nextDueAtMs(listOf(r(now + 30 * min)), now))
        assertEquals("next departure", now + 6 * min, ProgrammeReminderPolicy.nextDueAtMs(listOf(r(now + 4 * min)), now))
        assertNull("nothing pending", ProgrammeReminderPolicy.nextDueAtMs(emptyList(), now))
    }

    @Test
    fun `while a card counts down the host wakes when its minute label changes`() {
        val shown = r(now + 3 * min + 20_000L)
        assertEquals(
            "the label next changes 20 s from now",
            now + 20_000L,
            ProgrammeReminderPolicy.nextCardChangeAtMs(listOf(shown), now),
        )
        // With no card on screen it is just the next appearance or departure.
        assertEquals("idle", now + 25 * min, ProgrammeReminderPolicy.nextCardChangeAtMs(listOf(r(now + 30 * min)), now))
        assertNull("nothing pending", ProgrammeReminderPolicy.nextCardChangeAtMs(emptyList(), now))
    }

    @Test
    fun `minutes until rounds up and never says zero`() {
        assertEquals("rounds up", 3, ProgrammeReminderPolicy.minutesUntil(r(now + 2 * min + 1), now))
        assertEquals("never zero", 1, ProgrammeReminderPolicy.minutesUntil(r(now), now))
        assertFalse("not started", ProgrammeReminderPolicy.hasStarted(r(now + 1), now))
        assertTrue("started", ProgrammeReminderPolicy.hasStarted(r(now), now))
    }
}
