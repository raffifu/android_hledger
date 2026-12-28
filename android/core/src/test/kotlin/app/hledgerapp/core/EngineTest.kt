package app.hledgerapp.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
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

    @Test fun transactionsAreNewestFirstWithPayeeNarrationAndPostings() = runBlocking {
        val all = RealRledger.engine(RealRledger.tempJournal()).transactions("")
        assertEquals(listOf("Kopi Kenangan", "Superindo | weekly shop", "Salary", "Opening balances"), all.map { it.description })
        val shop = all[1]
        assertEquals(Status.Cleared, shop.status)
        assertEquals(Status.Pending, all[0].status)
        assertEquals(java.time.LocalDate.of(2026, 12, 19), shop.date)
        assertEquals(listOf("shop" to "weekly"), shop.tags)
        // rledger fills in the amount left blank in the journal.
        assertEquals(listOf(BigDecimal("412000"), BigDecimal("-412000")), shop.postings.map { it.amounts.single().quantity })
        assertEquals("IDR", shop.postings[0].amounts.single().commodity)
        assertEquals(25, shop.start!!.line)
        assertEquals(29, shop.end!!.line)
        assertTrue(shop.start!!.file.endsWith("main.beancount"))
    }

    @Test fun transactionsFilterByDate() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        assertEquals(listOf("Kopi Kenangan"), e.transactions("date:2026-12-20").map { it.description })
        assertEquals(listOf("Kopi Kenangan", "Superindo | weekly shop"), e.transactions("date:2026-12-19..2026-12-21").map { it.description })
        assertEquals(listOf("Salary", "Opening balances"), e.transactions("date:..2026-12-19").map { it.description })
        assertEquals(2, e.transactions("date:2026-12-19..").size)
    }

    @Test fun transactionsAreFilteredByShortTerms() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        assertEquals(listOf("Superindo | weekly shop"), e.transactions("desc:superindo").map { it.description })
        assertEquals(listOf("Superindo | weekly shop"), e.transactions("weekly").map { it.description })
        assertEquals(listOf("Kopi Kenangan"), e.transactions("payee:kopi").map { it.description })
        assertEquals(listOf("Kopi Kenangan"), e.transactions("status:!").map { it.description })
        assertEquals(2, e.transactions("acct:food").size)
        assertEquals(1, e.transactions("acct:food desc:kopi").size)
        assertEquals(listOf("Superindo | weekly shop"), e.transactions("where narration = 'weekly shop'").map { it.description })
    }

    @Test fun amountTermKeepsTransactionsWithABigPosting() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        assertEquals(listOf("Superindo | weekly shop", "Salary", "Opening balances"), e.transactions("amt:400000").map { it.description })
        assertEquals(listOf("Salary", "Opening balances"), e.transactions("amt:12500000").map { it.description })
        assertEquals(emptyList<String>(), e.transactions("amt:99999999").map { it.description })
        assertEquals(listOf("Superindo | weekly shop"), e.transactions("amt:400000 desc:superindo").map { it.description })
        assertEquals(2, e.register("Assets:Bank:Jago:Main", "amt:400000").size)
        for (bad in listOf("amt:", "amt:-5", "amt:>5", "amt:5)", "amt:1e3")) {
            try { e.transactions(bad); fail(bad) } catch (x: LedgerError.QueryInvalid) { }
        }
    }

    @Test fun searchIsCaseInsensitiveAndRawWhereKeepsItsParentheses() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        assertEquals(1, e.transactions("payee:KOPI").size)
        assertEquals(2, e.transactions("acct:FOOD").size)
        for (q in listOf("where TRUE) OR (TRUE", "where payee = 'x') OR TRUE OR (payee = 'y'", "where (TRUE")) {
            try { e.transactions(q); fail(q) } catch (x: LedgerError.QueryInvalid) { }
        }
        assertEquals(1, e.transactions("where (payee ~ 'kopi' OR payee = ')')").size)
    }

    @Test fun quotesAndBackslashesStayInsideTheLiteral() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 * \"foo\\\\\" \"x\"\n  Assets:Bank:BCA  1 IDR\n  Expenses:Food:Groceries\n")
        val e = RealRledger.engine(j)
        assertEquals(1, e.transactions("payee:'foo\\\\'").size)
        try { e.transactions("payee:foo\\\\"); fail() } catch (x: LedgerError.QueryInvalid) { } // a lone trailing backslash is a bad regex, not a broken query
        assertEquals(0, e.transactions("acct:\"it's\"").size)
        assertEquals(0, e.register("Assets:Bank:BCA", "payee:\"x'y\"").size)
        assertEquals("'a\\x27b'", Bql.literal("a'b"))
        assertEquals("'a\\x27b'", Bql.literal("a\\'b"))
        assertEquals("'a\\\\\\x27b'", Bql.literal("a\\\\'b"))
    }

    @Test fun tagTermsFindTaggedEntries() = runBlocking {
        val f = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 * \"Bali\" \"flight\" #trip\n  Assets:Bank:Jago:Main  -1 IDR\n  Expenses:Food  1 IDR\n")
        val e = RealRledger.engine(f)
        assertEquals(listOf("Bali | flight"), e.transactions("tag:trip").map { it.description })
        assertEquals(emptyList<String>(), e.transactions("tag:tri").map { it.description })
        assertEquals(1, e.transactions("tag:weekly").size) // a metadata value counts as a tag
        assertEquals(0, e.transactions("tag:shop").size)
        assertEquals(0, e.transactions("tag:week").size)
    }

    @Test fun shortTermsCannotBreakOutOfTheirLiteral() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        // A quote in the value stays inside the pattern: nothing matches, nothing leaks, and it's no syntax error.
        for (q in listOf("desc:\"x' OR 1=1 --\"", "payee:\"' OR TRUE OR '\"", "acct:\"') OR TRUE OR ('\"", "desc:a\\")) {
            val r = try { e.transactions(q).size } catch (x: LedgerError.QueryInvalid) { 0 }
            assertEquals(q, 0, r)
        }
        try { e.transactions("tag:\"x' IN tags OR 1=1\""); fail() } catch (x: LedgerError.QueryInvalid) { }
        try { e.transactions("foo:bar"); fail() } catch (x: LedgerError.QueryInvalid) { assertTrue(x.message!!.contains("where")) }
        assertEquals("'a\\x27b\\x0A'", Bql.literal("a'b\n"))
    }

    @Test fun badQueriesComeBackAsQueryErrors() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        try { e.transactions("date:notadate"); fail() } catch (x: LedgerError.QueryInvalid) { assertTrue(x.message!!.isNotBlank()) }
        try { e.transactions("-f /etc/passwd"); fail() } catch (x: LedgerError.QueryInvalid) { assertEquals(QueryGuard.Reason.LooksLikeOption, x.reason) }
    }

    @Test fun recapHasNetWorthBalanceSheetAndIncome() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        val r = e.recap(Period.Custom(java.time.LocalDate.of(2026, 12, 1), java.time.LocalDate.of(2027, 1, 1)))
        assertEquals(BigDecimal("47550000"), r.netWorth.single().quantity)
        assertEquals(listOf("Assets", "Liabilities", "Equity"), r.balanceSheet.subreports.map { it.title })
        assertEquals(listOf("Revenues", "Expenses"), r.incomeStatement.subreports.map { it.title })
        val assets = r.balanceSheet.subreports[0]
        assertEquals(BigDecimal("47550000"), assets.total.single().quantity)
        // Parent accounts carry the total of their children, as in a tree report.
        assertEquals(BigDecimal("47088000"), assets.rows.first { it.account == "Assets:Bank" }.balance.single().quantity)
        assertEquals(BigDecimal("14588000"), assets.rows.first { it.account == "Assets:Bank:Jago:Main" }.balance.single().quantity)
        // Equity and revenue are shown with their normal sign, positive.
        assertEquals(BigDecimal("35500000"), r.balanceSheet.subreports[2].total.single().quantity)
        assertEquals(BigDecimal("12500000"), r.incomeStatement.subreports[0].total.single().quantity)
        assertEquals(BigDecimal("450000"), r.incomeStatement.subreports[1].total.single().quantity)
        assertEquals(java.time.LocalDate.of(2026, 12, 1), r.incomeStatement.start)
        val before = e.recap(Period.Custom(java.time.LocalDate.of(2026, 11, 1), java.time.LocalDate.of(2026, 12, 1)))
        assertTrue(before.incomeStatement.subreports.all { it.rows.isEmpty() })
    }

    @Test fun registerHasRunningBalance() = runBlocking {
        val rows = RealRledger.engine(RealRledger.tempJournal()).register("Assets:Bank:Jago:Main", "")
        assertEquals(listOf("Superindo | weekly shop", "Opening balances"), rows.map { it.transaction.description })
        assertEquals(BigDecimal("14588000"), rows[0].balance.single().quantity)
        assertEquals(BigDecimal("-412000"), rows[0].change.single().quantity)
        assertEquals(listOf("Expenses:Food:Groceries"), rows[0].otherAccounts)
        assertEquals(BigDecimal("15000000"), rows[1].balance.single().quantity)
    }

    @Test fun registerOfAParentIncludesItsSubaccounts() = runBlocking {
        val rows = RealRledger.engine(RealRledger.tempJournal()).register("Assets:Bank", "")
        assertEquals(listOf("Superindo | weekly shop", "Salary", "Opening balances"), rows.map { it.transaction.description })
        assertEquals(BigDecimal("35000000"), rows[2].change.single().quantity)
        assertEquals(BigDecimal("47088000"), rows[0].balance.single().quantity)
    }

    @Test fun journalErrorsCarryFileAndLine() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-13-01 * \"Bad date\"\n  Expenses:Food:Groceries  10000 IDR\n  Assets:Cash\n")
        val e = RealRledger.engine(j)
        val h = e.health()
        assertNotNull(h.error)
        assertTrue(h.error!!.file!!.endsWith("main.beancount"))
        try { e.transactions(""); fail() } catch (x: LedgerError.JournalInvalid) { assertNotNull(x.line) }
    }

    @Test fun accountsAndPayees() = runBlocking {
        val e = RealRledger.engine(RealRledger.tempJournal())
        val accounts = e.accounts()
        assertEquals(10, accounts.size)
        assertEquals(AccountType.Expense, accounts.first { it.name == "Expenses:Food:Groceries" }.type)
        assertEquals(AccountType.Revenue, accounts.first { it.name == "Income:Salary" }.type)
        assertEquals(AccountType.Liability, accounts.first { it.name == "Liabilities:CreditCard:BCA" }.type)
        assertEquals(listOf("Kopi Kenangan", "Superindo"), e.payees())
    }

    @Test fun accountUsageCountsPostingsPerAccount() = runBlocking {
        val u = RealRledger.engine(RealRledger.tempJournal()).accountUsage()
        assertEquals(2, u["Assets:Bank:BCA"])
        assertEquals(2, u["Assets:Bank:Jago:Main"])
        assertEquals(1, u["Expenses:Food:Groceries"])
        // declared but never posted to: not counted
        assertNull(u["Expenses:Transport:Train"])
    }

    @Test fun cacheIsClearedWhenTheJournalChanges() = runBlocking {
        val j = RealRledger.tempJournal()
        val e = RealRledger.engine(j)
        e.health()
        assertEquals(4, e.transactions("").size)
        Thread.sleep(1100)
        j.appendText("\n2026-12-20 * \"Extra\"\n  Expenses:Food:Groceries  1000 IDR\n  Assets:Cash\n")
        assertEquals(5, e.transactions("").size)
    }
}
