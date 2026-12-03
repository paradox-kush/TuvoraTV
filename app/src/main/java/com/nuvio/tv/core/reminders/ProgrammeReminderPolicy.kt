package com.nuvio.tv.core.reminders

/**
 * One "Remind me" a viewer set on a guide airing (F5 "Shows in the guide"). Device-local and per profile, never synced:
 * a reminder is a moment on THIS screen, and the same reminder firing on the phone, the TV and the laptop at once is
 * noise, not parity.
 */
data class ProgrammeReminder(
    val channelContentId: String,
    val channelName: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
) {
    val id: String get() = ProgrammeReminderPolicy.idOf(channelContentId, startMs)
}

/**
 * When a programme reminder shows. Pure. TV twin of NuvioMobile's `features/notifications/ProgrammeReminderPolicy`
 * (same constants and rules), minus the OS-notification plan: Android TV launchers do not surface ordinary
 * notifications (there is no shade a viewer ever opens), so TV has no OS delivery and only the in-app card.
 *
 * Rules:
 *  1. **Only the future.** A reminder can be set only for an airing that has not started. It is kept until
 *     [GRACE_AFTER_START_MS] after the start (the card still offers Watch for a moment), then dropped.
 *  2. **The card** shows from [LEAD_MS] before the start until [GRACE_AFTER_START_MS] after it ([due]); the host
 *     sleeps until [nextCardChangeAtMs] instead of polling.
 *  3. At most [MAX_STORED] are kept.
 */
object ProgrammeReminderPolicy {
    const val LEAD_MS = 5 * 60_000L
    const val GRACE_AFTER_START_MS = 2 * 60_000L
    const val MAX_STORED = 200
    private const val MINUTE_MS = 60_000L

    fun idOf(channelContentId: String, startMs: Long): String = "$channelContentId@$startMs"

    fun canRemind(startMs: Long, nowMs: Long): Boolean = startMs > nowMs

    /** Drops reminders past their grace, keeps the soonest [MAX_STORED], ordered by start. */
    fun prune(reminders: List<ProgrammeReminder>, nowMs: Long): List<ProgrammeReminder> =
        reminders
            .filter { it.startMs + GRACE_AFTER_START_MS > nowMs }
            .distinctBy { it.id }
            .sortedBy { it.startMs }
            .take(MAX_STORED)

    /** Adds [reminder] (when it is still in the future) or removes it when already set. */
    fun toggle(reminders: List<ProgrammeReminder>, reminder: ProgrammeReminder, nowMs: Long): List<ProgrammeReminder> {
        val exists = reminders.any { it.id == reminder.id }
        val next = when {
            exists -> reminders.filterNot { it.id == reminder.id }
            canRemind(reminder.startMs, nowMs) -> reminders + reminder
            else -> reminders
        }
        return prune(next, nowMs)
    }

    /** Reminders whose in-app card is showing at [nowMs], soonest first, minus the ones the viewer closed. */
    fun due(reminders: List<ProgrammeReminder>, nowMs: Long, dismissedIds: Set<String> = emptySet()): List<ProgrammeReminder> =
        reminders
            .filter { nowMs >= it.startMs - LEAD_MS && nowMs < it.startMs + GRACE_AFTER_START_MS && it.id !in dismissedIds }
            .sortedBy { it.startMs }

    /**
     * When the in-app host next has something to change: the next card to appear or the current one to leave.
     * Null when nothing is pending — the host waits for the reminder list to change instead of ticking.
     */
    fun nextDueAtMs(reminders: List<ProgrammeReminder>, nowMs: Long): Long? =
        reminders.flatMap { listOf(it.startMs - LEAD_MS, it.startMs + GRACE_AFTER_START_MS) }
            .filter { it > nowMs }
            .minOrNull()

    /**
     * [nextDueAtMs], or sooner while a card is counting down: the moment its "Starts in N min" label next changes
     * (at most once a minute, and only for the seven minutes a card lives). Null when nothing is pending.
     */
    fun nextCardChangeAtMs(reminders: List<ProgrammeReminder>, nowMs: Long, dismissedIds: Set<String> = emptySet()): Long? {
        val labelChanges = due(reminders, nowMs, dismissedIds)
            .filter { it.startMs > nowMs }
            .map { val left = (it.startMs - nowMs) % MINUTE_MS; nowMs + if (left == 0L) MINUTE_MS else left }
        return (labelChanges + listOfNotNull(nextDueAtMs(reminders, nowMs))).minOrNull()
    }

    /** Whether the airing is still to come (Starts in N min) or has begun (Starting now). */
    fun hasStarted(reminder: ProgrammeReminder, nowMs: Long): Boolean = nowMs >= reminder.startMs

    /** Whole minutes until the start, at least 1 (for "Starts in 3 min"). */
    fun minutesUntil(reminder: ProgrammeReminder, nowMs: Long): Int =
        (((reminder.startMs - nowMs) + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
}
