package app.hledgerapp.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Ignore
import java.io.File
import org.junit.Test
import java.math.BigDecimal

/** Runs the real rledger: the app's numbers must be exactly rledger's. */
class EngineTest {
    @Before fun need() = RealRledger.assume()

    private fun withMore(more: String): Pair<File, File> {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\ninclude \"more.beancount\"\n")
        return j to File(j.parentFile, "more.beancount").apply { writeText(more) }
    }

    @Test fun healthReportsVersionFilesAndNoError() = runBlocking {
        val j = RealRledger.tempJournal()
        val h = RealRledger.engine(j).health()
        assertEquals("0.25.0", h.version)
        assertEquals(listOf(j.absolutePath), h.files)
        assertNull(h.error)
    }

    @Test fun healthListsIncludedFiles() = runBlocking {
        val (j, more) = withMore("2026-12-21 * \"Extra\"\n  Expenses:Food:Groceries  1000 IDR\n  Assets:Cash\n")
        val h = RealRledger.engine(j).health()
        assertNull(h.error)
        assertEquals(listOf(j.absolutePath, more.absolutePath), h.files)
    }

    @Test fun checkReportsAnUnbalancedEntryWithFileAndLine() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 * \"Broken\"\n  Expenses:Food:Groceries  10000 IDR\n  Assets:Cash  -5000 IDR\n")
        val err = RealRledger.engine(j).check(j)
        assertNotNull(err)
        assertEquals(j.absolutePath, err!!.file)
        assertEquals(RealRledger.sample().lines().size + 1, err.line)
        assertTrue(err.message, err.message!!.contains("does not balance"))
    }

    @Test fun checkIsAlwaysStrictAboutUndeclaredAccounts() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 * \"New\"\n  Expenses:Nope  1000 IDR\n  Assets:Cash\n")
        val err = RealRledger.engine(j).health().error
        assertNotNull(err)
        assertTrue(err!!.message, err.message!!.contains("Expenses:Nope"))
    }

    @Test fun checkNamesTheIncludedFileThatIsBroken() = runBlocking {
        val (j, more) = withMore("2026-13-01 * \"Bad date\"\n")
        val err = RealRledger.engine(j).check(j)
        assertEquals(more.absolutePath, err!!.file)
        assertEquals(1, err.line)
    }

    @Test fun checkOfAMissingFileIsAnError() = runBlocking {
        val j = RealRledger.tempJournal()
        val err = RealRledger.engine(j).check(File(j.parentFile, "nope.beancount"))
        assertNotNull(err)
        assertTrue(err!!.message, err.message!!.contains("not found"))
    }

    @Test fun checkLeavesNoCacheFileBehind() = runBlocking {
        val j = RealRledger.tempJournal()
        RealRledger.engine(j).health()
        assertEquals(listOf("main.beancount"), j.parentFile.list()!!.toList())
    }

    @Ignore("task 3") @Test fun transactionsAreNewestFirstAndFiltered() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        val all = e.transactions("")
        assertEquals(listOf("Kopi Kenangan", "Superindo | weekly shop", "Salary", "Opening balances"), all.map { it.description })
        assertEquals(listOf("Superindo | weekly shop"), e.transactions("desc:superindo").map { it.description })
        assertEquals(listOf("Kopi Kenangan"), e.transactions("status:!").map { it.description })
        assertEquals(2, e.transactions("acct:food").size)
        assertEquals(2, e.transactions("amt:'>10000000'").size)
    }

    @Ignore("task 3") @Test fun badQueriesComeBackAsQueryErrorsWithHledgersMessage() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        try { e.transactions("date:notadate"); fail() } catch (x: LedgerError.QueryInvalid) { assertTrue(x.message!!.isNotBlank()) }
        try { e.transactions("-f /etc/passwd"); fail() } catch (x: LedgerError.QueryInvalid) { assertEquals(QueryGuard.Reason.LooksLikeOption, x.reason) }
    }

    @Ignore("task 3") @Test fun recapMatchesHledgersReports() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        val r = e.recap(Period.Custom(java.time.LocalDate.of(2026, 12, 1), java.time.LocalDate.of(2027, 1, 1)))
        assertEquals(BigDecimal("47550000"), r.netWorth.single().quantity)
        assertEquals(BigDecimal("450000"), r.incomeStatement.subreports[1].total.single().quantity)
        assertTrue(r.balanceSheet.subreports[0].rows.any { it.account == "assets:bank:jago:main" })
    }

    @Ignore("task 3") @Test fun registerHasRunningBalance() = runBlocking {
        val rows = RealRledger.engine(RealRledger.tempJournal()).register("assets:bank:jago:main", "")
        assertEquals(listOf("Superindo | weekly shop", "Opening balances"), rows.map { it.transaction.description })
        assertEquals(BigDecimal("14588000"), rows[0].balance.single().quantity)
    }

    @Ignore("task 3") @Test fun journalErrorsCarryFileAndLine() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 Broken\n    expenses:food:groceries  Rp10.000\n    assets:cash  = Rp1\n")
        val e = RealRledger.engine(j)
        val h = e.health()
        assertNotNull(h.error)
        assertTrue(h.error!!.file!!.endsWith("main.journal"))
        try { e.transactions(""); fail() } catch (x: LedgerError.JournalInvalid) { assertNotNull(x.line) }
    }

    @Ignore("task 3") @Test fun accountsAndPayees() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        assertEquals(AccountType.Expense, e.accounts().first { it.name == "expenses:food:groceries" }.type)
        assertTrue(e.payees().contains("Superindo"))
    }

    @Ignore("task 3") @Test fun cacheIsClearedWhenTheJournalChanges() = runBlocking {
        val j = RealRledger.tempJournal()
        val e = RealRledger.engine(j)
        e.health()
        assertEquals(4, e.transactions("").size)
        Thread.sleep(1100)
        j.appendText("\n2026-12-20 Extra\n    expenses:food:groceries  Rp1.000\n    assets:cash\n")
        assertEquals(5, e.transactions("").size)
    }
}
