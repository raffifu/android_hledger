package app.hledgerapp.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal

/** Runs the real hledger: the app's numbers must be exactly hledger's. */
class EngineTest {
    @Before fun need() = RealHledger.assume()

    @Test fun healthReportsVersionFilesAndNoError() = runBlocking {
        val j = RealHledger.tempJournal()
        val h = RealHledger.engine(j).health()
        assertTrue(h.version, h.version.startsWith("2."))
        assertEquals(listOf(j.absolutePath), h.files)
        assertNull(h.error)
    }

    @Test fun transactionsAreNewestFirstAndFiltered() = runBlocking {
        val e = RealHledger.engine(RealHledger.tempJournal())
        val all = e.transactions("")
        assertEquals(listOf("Kopi Kenangan", "Superindo | weekly shop", "Salary", "Opening balances"), all.map { it.description })
        assertEquals(listOf("Superindo | weekly shop"), e.transactions("desc:superindo").map { it.description })
        assertEquals(listOf("Kopi Kenangan"), e.transactions("status:!").map { it.description })
        assertEquals(2, e.transactions("acct:food").size)
        assertEquals(2, e.transactions("amt:'>10000000'").size)
    }

    @Test fun badQueriesComeBackAsQueryErrorsWithHledgersMessage() = runBlocking {
        val e = RealHledger.engine(RealHledger.tempJournal())
        try { e.transactions("date:notadate"); fail() } catch (x: LedgerError.QueryInvalid) { assertTrue(x.message!!.isNotBlank()) }
        try { e.transactions("-f /etc/passwd"); fail() } catch (x: LedgerError.QueryInvalid) { assertEquals(QueryGuard.Reason.LooksLikeOption, x.reason) }
    }

    @Test fun recapMatchesHledgersReports() = runBlocking {
        val e = RealHledger.engine(RealHledger.tempJournal())
        val r = e.recap(Period.Custom(java.time.LocalDate.of(2026, 12, 1), java.time.LocalDate.of(2027, 1, 1)))
        assertEquals(BigDecimal("47550000"), r.netWorth.single().quantity)
        assertEquals(BigDecimal("450000"), r.incomeStatement.subreports[1].total.single().quantity)
        assertTrue(r.balanceSheet.subreports[0].rows.any { it.account == "assets:bank:jago:main" })
    }

    @Test fun registerHasRunningBalance() = runBlocking {
        val rows = RealHledger.engine(RealHledger.tempJournal()).register("assets:bank:jago:main", "")
        assertEquals(listOf("Superindo | weekly shop", "Opening balances"), rows.map { it.transaction.description })
        assertEquals(BigDecimal("14588000"), rows[0].balance.single().quantity)
    }

    @Test fun journalErrorsCarryFileAndLine() = runBlocking {
        val j = RealHledger.tempJournal(RealHledger.sample() + "\n2026-12-21 Broken\n    expenses:food:groceries  Rp10.000\n    assets:cash  = Rp1\n")
        val e = RealHledger.engine(j)
        val h = e.health()
        assertNotNull(h.error)
        assertTrue(h.error!!.file!!.endsWith("main.journal"))
        try { e.transactions(""); fail() } catch (x: LedgerError.JournalInvalid) { assertNotNull(x.line) }
    }

    @Test fun accountsAndPayees() = runBlocking {
        val e = RealHledger.engine(RealHledger.tempJournal())
        assertEquals(AccountType.Expense, e.accounts().first { it.name == "expenses:food:groceries" }.type)
        assertTrue(e.payees().contains("Superindo"))
    }

    @Test fun cacheIsClearedWhenTheJournalChanges() = runBlocking {
        val j = RealHledger.tempJournal()
        val e = RealHledger.engine(j)
        e.health()
        assertEquals(4, e.transactions("").size)
        Thread.sleep(1100)
        j.appendText("\n2026-12-20 Extra\n    expenses:food:groceries  Rp1.000\n    assets:cash\n")
        assertEquals(5, e.transactions("").size)
    }
}
