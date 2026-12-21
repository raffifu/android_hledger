package app.hledgerapp.model

import app.hledgerapp.core.RealRledger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

/** The reminder's count and the widget's snapshot against real rledger, on a journal dated around today. */
class TodayAndSnapshotTest {
    @Before fun need() = RealRledger.assume()

    private val zone = ZoneId.of("Asia/Jakarta")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val today = LocalDate.now(zone)

    private fun journal(): String = """
        option "operating_currency" "IDR"

        2000-01-01 open Assets:Bank:Jago:Main
        2000-01-01 open Assets:Ewallet:Gopay
        2000-01-01 open Equity:Opening-Balances
        2000-01-01 open Expenses:Food:Eating-Out
        2000-01-01 open Expenses:Food:Groceries

        ${today.withDayOfMonth(1).minusMonths(1)} * "Opening balances"
          Assets:Bank:Jago:Main     15000000 IDR
          Equity:Opening-Balances

        ${today.minusDays(1)} * "Superindo" ""
          Expenses:Food:Groceries   412000 IDR
          Assets:Bank:Jago:Main

        $today * "Kopi Kenangan" ""
          Expenses:Food:Eating-Out  38000 IDR
          Assets:Ewallet:Gopay

        ${today.plusDays(3)} * "Planned"
          Expenses:Food:Groceries   10000 IDR
          Assets:Bank:Jago:Main
    """.trimIndent() + "\n"

    private fun app(text: String): LedgerApp {
        val j = RealRledger.tempJournal(text)
        val p = object : Platform {
            override val hledgerBinary = RealRledger.binary!!
            override val filesDir: File = Files.createTempDirectory("app").toFile()
            override val zone: ZoneId = this@TodayAndSnapshotTest.zone
            override fun hasAllFilesAccess() = true
        }
        return LedgerApp(p, MemorySettingsStore(AppSettings(source = JournalSource.Folder(j.parentFile.absolutePath), mainFile = j.name)), scope)
    }

    @Test fun countsOnlyEntriesDatedToday() = runBlocking {
        val a = app(journal())
        assertEquals(1, a.todayCount())
        val empty = app(journal().replace("$today * \"Kopi", "${today.minusDays(2)} * \"Kopi"))
        assertEquals(0, empty.todayCount())
    }

    @Test fun snapshotHasThisMonthsSpendingAndTheNewestPastEntry() = runBlocking {
        val a = app(journal())
        a.refresh(pull = false)
        val s = a.snapshot()
        assertTrue(s.configured)
        assertFalse(s.journalError)
        assertNotNull(s.spent)
        assertEquals(today.toString(), s.lastDate)
        assertEquals("Kopi Kenangan", s.lastPayee)
    }

    @Test fun notSetUpWithoutAJournal() = runBlocking {
        val p = object : Platform {
            override val hledgerBinary = RealRledger.binary!!
            override val filesDir: File = Files.createTempDirectory("app").toFile()
            override val zone: ZoneId = this@TodayAndSnapshotTest.zone
            override fun hasAllFilesAccess() = true
        }
        val a = LedgerApp(p, MemorySettingsStore(), scope)
        assertFalse(a.snapshot().configured)
    }
}
