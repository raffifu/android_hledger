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

/** The reminder's count and the widget's snapshot against real hledger, on a journal dated around today. */
class TodayAndSnapshotTest {
    @Before fun need() = RealRledger.assume()

    private val zone = ZoneId.of("Asia/Jakarta")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val today = LocalDate.now(zone)

    private fun journal(): String = """
        decimal-mark ,
        commodity Rp1.000,00

        account assets            ; type: A
        account assets:bank:jago:main
        account assets:ewallet:gopay
        account equity            ; type: E
        account equity:opening-balances
        account expenses          ; type: X
        account expenses:food:eating-out
        account expenses:food:groceries

        ${today.withDayOfMonth(1).minusMonths(1)} * Opening balances
            assets:bank:jago:main     Rp15.000.000
            equity:opening-balances

        ${today.minusDays(1)} * Superindo
            expenses:food:groceries   Rp412.000
            assets:bank:jago:main

        $today Kopi Kenangan
            expenses:food:eating-out  Rp38.000
            assets:ewallet:gopay

        ${today.plusDays(3)} Planned
            expenses:food:groceries   Rp10.000
            assets:bank:jago:main
    """.trimIndent() + "\n"

    private fun app(text: String): LedgerApp {
        val j = RealRledger.tempJournal(text)
        val p = object : Platform {
            override val hledgerBinary = RealRledger.binary!!
            override val filesDir: File = Files.createTempDirectory("app").toFile()
            override val zone: ZoneId = this@TodayAndSnapshotTest.zone
            override fun hasAllFilesAccess() = true
        }
        return LedgerApp(p, MemorySettingsStore(AppSettings(source = JournalSource.Folder(j.parentFile.absolutePath))), scope)
    }

    @Ignore("task 3") @Test fun countsOnlyEntriesDatedToday() = runBlocking {
        val a = app(journal())
        assertEquals(1, a.todayCount())
        val empty = app(journal().replace("$today Kopi", "${today.minusDays(2)} Kopi"))
        assertEquals(0, empty.todayCount())
    }

    @Ignore("task 3") @Test fun snapshotHasThisMonthsSpendingAndTheNewestPastEntry() = runBlocking {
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
