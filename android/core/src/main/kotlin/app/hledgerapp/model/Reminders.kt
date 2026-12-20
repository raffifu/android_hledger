package app.hledgerapp.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/**
 * What the reminders remember between alarms. Kept apart from [AppSettings] because it is state, not a choice.
 * Dates are ISO strings so the JSON stays readable.
 */
@Serializable
data class ReminderState(
    /** A snoozed reminder comes back at this time (epoch milliseconds). */
    val snoozeUntil: Long? = null,
    /** The daily time the snoozed reminder stands for, in minutes after midnight. */
    val snoozeSlot: Int? = null,
    /** "Nothing today" was pressed on this day: no more reminders until tomorrow. */
    val skippedOn: String? = null,
    /** Entries dated today that the first reminder of the day counted, and the day it counted them. */
    val firstCount: Int? = null,
    val firstCountOn: String? = null,
    /** The planned time of the last alarm that went off (epoch milliseconds). */
    val lastFired: Long? = null,
) {
    fun skipped(day: LocalDate): Boolean = skippedOn == day.toString()

    fun firstCountFor(day: LocalDate): Int? = if (firstCountOn == day.toString()) firstCount else null

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun fromJson(s: String?): ReminderState =
            s?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: ReminderState()
    }
}

/** One planned alarm: when it goes off and which daily time it stands for. */
data class ReminderFire(val at: ZonedDateTime, val slot: Int, val snooze: Boolean)

/** The reminder rules as plain functions, so they are tested on the computer. The phone only sets alarms. */
object ReminderPolicy {
    const val SNOOZE_MINUTES = 60L

    /**
     * Android may deliver an inexact alarm some minutes late. When the next alarm is planned again in that gap (the app
     * starts, or the phone restarts), a time up to this long ago that hasn't gone off yet still counts, and fires at once.
     */
    const val GRACE_MINUTES = 30L

    /** The daily times in order, without duplicates or impossible values, at most two. */
    fun times(s: ReminderSettings): List<Int> = s.times.filter { it in 0 until 24 * 60 }.distinct().sorted().take(2)

    fun dayAllowed(day: LocalDate, s: ReminderSettings): Boolean =
        s.days == ReminderDays.Every || day.dayOfWeek !in setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

    fun at(day: LocalDate, slot: Int, now: ZonedDateTime): ZonedDateTime =
        day.atTime(LocalTime.of(slot / 60, slot % 60)).atZone(now.zone)

    /**
     * The next alarm, or null when reminders are off or have no times. It can be up to [GRACE_MINUTES] in the past
     * when an alarm since the last one that went off is still due.
     */
    fun next(now: ZonedDateTime, s: ReminderSettings, st: ReminderState): ReminderFire? {
        if (!s.enabled) return null
        val ts = times(s)
        if (ts.isEmpty()) return null
        val from = st.lastFired?.let { Instant.ofEpochMilli(it).atZone(now.zone) }
            ?.let { last -> now.minusMinutes(GRACE_MINUTES).let { g -> if (last.isAfter(g)) last else g } } ?: now
        var daily: ReminderFire? = null
        for (offset in -1L..8L) {
            val day = now.toLocalDate().plusDays(offset)
            if (!dayAllowed(day, s) || st.skipped(day)) continue
            val slot = ts.firstOrNull { at(day, it, now).isAfter(from) } ?: continue
            daily = ReminderFire(at(day, slot, now), slot, snooze = false)
            break
        }
        val snooze = st.snoozeUntil?.let { Instant.ofEpochMilli(it).atZone(now.zone) }
            ?.takeIf { it.isAfter(from) && !st.skipped(it.toLocalDate()) }
            ?.let { ReminderFire(it, st.snoozeSlot ?: ts.first(), snooze = true) }
        return when {
            snooze == null -> daily
            daily == null || !daily.at.isBefore(snooze.at) -> snooze
            else -> daily
        }
    }

    /** True when [slot] is the first reminder of the day (12:00 by default). */
    fun isFirst(slot: Int, s: ReminderSettings): Boolean = times(s).firstOrNull()?.let { slot <= it } ?: true

    /**
     * Whether a reminder should show. [todayCount] is how many entries are dated today, or null when hledger couldn't
     * say: then it shows anyway, since a missed reminder is worse than one you didn't need. The first reminder stays quiet
     * when anything is dated today; a later one only when the count went up since the first one counted.
     */
    fun shouldNotify(slot: Int, s: ReminderSettings, todayCount: Int?, firstCount: Int?): Boolean {
        if (!s.onlyIfNothingToday) return true
        if (todayCount == null) return true
        if (isFirst(slot, s) || firstCount == null) return todayCount == 0
        return todayCount <= firstCount
    }

    /** The state after an alarm went off: a daily alarm clears the snooze, and the first one of the day records its count. */
    fun afterFire(fire: ReminderFire, s: ReminderSettings, st: ReminderState, todayCount: Int?): ReminderState {
        val day = fire.at.toLocalDate().toString()
        var n = st.copy(snoozeUntil = null, snoozeSlot = null, lastFired = fire.at.toInstant().toEpochMilli())
        if (!fire.snooze && isFirst(fire.slot, s) && todayCount != null) n = n.copy(firstCount = todayCount, firstCountOn = day)
        return n
    }

    fun snoozed(now: ZonedDateTime, slot: Int, st: ReminderState): ReminderState =
        st.copy(snoozeUntil = now.plusMinutes(SNOOZE_MINUTES).toInstant().toEpochMilli(), snoozeSlot = slot)

    fun nothingToday(now: ZonedDateTime, st: ReminderState): ReminderState =
        st.copy(skippedOn = now.toLocalDate().toString(), snoozeUntil = null, snoozeSlot = null)
}
