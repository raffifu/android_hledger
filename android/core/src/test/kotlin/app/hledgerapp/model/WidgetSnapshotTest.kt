package app.hledgerapp.model

import app.hledgerapp.core.Recorded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/** Built from rledger output recorded on fixtures/sample.beancount. */
class WidgetSnapshotTest {
    private val now = ZonedDateTime.of(2026, 12, 20, 21, 4, 0, 0, ZoneId.of("Asia/Jakarta"))

    private fun recap() = Recorded.recap

    private val recent get() = Recorded.transactions
    private val known get() = Recorded.accounts

    @Test fun showsHledgersExpensesForTheMonth() {
        val s = WidgetSnapshot.build(recap(), recent, known, waiting = 2, journalError = false, now = now)
        assertTrue(s.configured)
        // rledger: Rp450.000 of expenses in December (groceries 412.000 + eating out 38.000)
        assertNotNull(s.spent)
        assertTrue(s.spent!!, s.spent!!.contains("450.000"))
        assertFalse(s.spent!!.contains("12.500.000"))
        assertEquals("2026-12", s.month)
        assertEquals(2, s.waiting)
    }

    @Test fun lastEntryAndPayees() {
        val s = WidgetSnapshot.build(recap(), recent, known, 0, false, now)
        assertEquals("2026-12-20", s.lastDate)
        assertEquals("Kopi Kenangan", s.lastPayee)
        assertTrue(s.payees.size <= 3)
        assertEquals("Kopi Kenangan", s.payees.first())
    }

    @Test fun aJournalErrorHidesTheFigure() {
        val s = WidgetSnapshot.build(null, recent, known, 0, journalError = true, now = now)
        assertTrue(s.journalError)
        assertNull(s.spent)
    }

    @Test fun notSetUpAndJson() {
        val n = WidgetSnapshot.notSetUp(now)
        assertFalse(n.configured)
        val s = WidgetSnapshot.build(recap(), recent, known, 1, false, now)
        assertEquals(s, WidgetSnapshot.fromJson(s.toJson()))
        assertNull(WidgetSnapshot.fromJson("{"))
        assertNull(WidgetSnapshot.fromJson(null))
    }
}
