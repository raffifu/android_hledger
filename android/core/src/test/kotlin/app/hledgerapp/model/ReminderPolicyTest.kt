package app.hledgerapp.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ReminderPolicyTest {
    private val jakarta = ZoneId.of("Asia/Jakarta")
    private val on = ReminderSettings(enabled = true)

    /** 2026-12-21 is a Monday. */
    private fun at(day: Int, h: Int, m: Int = 0, zone: ZoneId = jakarta) = ZonedDateTime.of(2026, 12, day, h, m, 0, 0, zone)

    @Test fun offMeansNoAlarm() {
        assertNull(ReminderPolicy.next(at(21, 8), ReminderSettings(), ReminderState()))
        assertNull(ReminderPolicy.next(at(21, 8), on.copy(times = emptyList()), ReminderState()))
    }

    @Test fun defaultsAreNoonAndSevenInTheEvening() {
        assertEquals(listOf(720, 1140), ReminderPolicy.times(ReminderSettings()))
        val first = ReminderPolicy.next(at(21, 8), on, ReminderState())!!
        assertEquals(at(21, 12), first.at)
        assertEquals(720, first.slot)
        assertFalse(first.snooze)
        assertEquals(at(21, 19), ReminderPolicy.next(at(21, 12), on, ReminderState())!!.at)
    }

    @Test fun aTimeAlreadyPastTodayMovesToTomorrow() {
        val n = ReminderPolicy.next(at(21, 19, 30), on, ReminderState())!!
        assertEquals(at(22, 12), n.at)
    }

    @Test fun weekdaysSkipTheWeekend() {
        val s = on.copy(days = ReminderDays.Weekdays)
        // Friday 2026-12-25 evening -> Monday 2026-12-28 noon
        assertEquals(at(28, 12), ReminderPolicy.next(at(25, 20), s, ReminderState())!!.at)
        assertTrue(ReminderPolicy.dayAllowed(at(25, 1).toLocalDate(), s))
        assertFalse(ReminderPolicy.dayAllowed(at(26, 1).toLocalDate(), s))
    }

    @Test fun timesAreSortedCleanedAndAtMostTwo() {
        assertEquals(listOf(600, 1200), ReminderPolicy.times(on.copy(times = listOf(1200, 600, 600, 5000, -1, 1300))))
    }

    @Test fun snoozeComesBackInAnHourAndKeepsItsSlot() {
        val now = at(21, 12, 1)
        val st = ReminderPolicy.snoozed(now, 720, ReminderState())
        val n = ReminderPolicy.next(now, on, st)!!
        assertTrue(n.snooze)
        assertEquals(at(21, 13, 1), n.at)
        assertEquals(720, n.slot)
    }

    @Test fun aSnoozePastTheNextTimeWaitsForIt() {
        val now = at(21, 18, 30)
        val st = ReminderPolicy.snoozed(now, 720, ReminderState())
        val n = ReminderPolicy.next(now, on, st)!!
        assertFalse(n.snooze)
        assertEquals(at(21, 19), n.at)
    }

    @Test fun nothingTodayStopsUntilTomorrow() {
        val now = at(21, 12, 5)
        val st = ReminderPolicy.nothingToday(now, ReminderPolicy.snoozed(now, 720, ReminderState()))
        val n = ReminderPolicy.next(now, on, st)!!
        assertEquals(at(22, 12), n.at)
        assertNull(st.snoozeUntil)
    }

    @Test fun noonStaysQuietWhenAnythingIsDatedToday() {
        assertTrue(ReminderPolicy.shouldNotify(720, on, todayCount = 0, firstCount = null))
        assertFalse(ReminderPolicy.shouldNotify(720, on, todayCount = 1, firstCount = null))
    }

    @Test fun eveningComparesWithTheNoonCount() {
        // A morning coffee doesn't silence the evening reminder...
        assertTrue(ReminderPolicy.shouldNotify(1140, on, todayCount = 1, firstCount = 1))
        // ...but something added after noon does.
        assertFalse(ReminderPolicy.shouldNotify(1140, on, todayCount = 2, firstCount = 1))
        // Without a noon count (the phone was off), any entry today counts.
        assertFalse(ReminderPolicy.shouldNotify(1140, on, todayCount = 1, firstCount = null))
        assertTrue(ReminderPolicy.shouldNotify(1140, on, todayCount = 0, firstCount = null))
    }

    @Test fun showsAnywayWhenHledgerCantSayOrTheRuleIsOff() {
        assertTrue(ReminderPolicy.shouldNotify(720, on, todayCount = null, firstCount = null))
        assertTrue(ReminderPolicy.shouldNotify(720, on.copy(onlyIfNothingToday = false), todayCount = 3, firstCount = null))
    }

    @Test fun theFirstAlarmOfTheDayRecordsItsCount() {
        val noon = ReminderFire(at(21, 12), 720, snooze = false)
        val st = ReminderPolicy.afterFire(noon, on, ReminderState(snoozeUntil = 1, snoozeSlot = 720), todayCount = 2)
        assertEquals(2, st.firstCountFor(at(21, 1).toLocalDate()))
        assertNull(st.firstCountFor(at(22, 1).toLocalDate()))
        assertNull(st.snoozeUntil)
        // A snoozed noon reminder and the evening one leave the noon count alone.
        val later = ReminderPolicy.afterFire(ReminderFire(at(21, 19), 1140, false), on, st, todayCount = 5)
        assertEquals(2, later.firstCountFor(at(21, 1).toLocalDate()))
        val snoozed = ReminderPolicy.afterFire(ReminderFire(at(21, 13), 720, true), on, st, todayCount = 4)
        assertEquals(2, snoozed.firstCountFor(at(21, 1).toLocalDate()))
    }

    @Test fun aLateAlarmStillComesWhenPlannedAgain() {
        // The noon alarm hasn't been delivered yet at 12:10 when the app starts and plans again.
        val yesterdayEvening = at(20, 19).toInstant().toEpochMilli()
        val st = ReminderState(lastFired = yesterdayEvening)
        assertEquals(at(21, 12), ReminderPolicy.next(at(21, 12, 10), on, st)!!.at)
        // Once it went off, the next one is 19:00.
        val fired = ReminderPolicy.afterFire(ReminderFire(at(21, 12), 720, false), on, st, todayCount = 0)
        assertEquals(at(21, 19), ReminderPolicy.next(at(21, 12, 10), on, fired)!!.at)
        // Longer ago than the grace time, it waits for the next one.
        assertEquals(at(21, 19), ReminderPolicy.next(at(21, 13), on, st)!!.at)
        // Without a last alarm (just turned on), nothing in the past fires.
        assertEquals(at(21, 19), ReminderPolicy.next(at(21, 12, 10), on, ReminderState())!!.at)
    }

    @Test fun followsTheGivenTimeZone() {
        val utc = ZoneId.of("UTC")
        assertEquals(at(21, 12, zone = utc), ReminderPolicy.next(at(21, 8, zone = utc), on, ReminderState())!!.at)
    }

    @Test fun stateAndSettingsSurviveJson() {
        val st = ReminderState(snoozeUntil = 123, snoozeSlot = 720, skippedOn = "2026-12-21", firstCount = 1, firstCountOn = "2026-12-21", lastFired = 9)
        assertEquals(st, ReminderState.fromJson(st.toJson()))
        assertEquals(ReminderState(), ReminderState.fromJson("not json"))
        // Settings saved before reminders existed load with the defaults.
        val old = AppSettings.fromJson("""{"theme":"Dark"}""")
        assertEquals(ReminderSettings(), old.reminder)
        val s = AppSettings(reminder = on.copy(times = listOf(600)))
        assertEquals(s, AppSettings.fromJson(s.toJson()))
    }
}
