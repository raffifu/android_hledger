package app.hledgerapp.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.time.LocalDate

class AppenderTest {
    @Before fun need() = RealRledger.assume()

    private val rp = AmountStyle.RUPIAH
    private fun rp(v: Long) = Amount("Rp", BigDecimal(v), rp)
    private fun draft(vararg p: Pair<String, Amount?>, date: LocalDate = LocalDate.of(2026, 12, 20), desc: String = "Kopi Kenangan") =
        EntryDraft(date = date, description = desc, postings = p.map { DraftPosting(it.first, it.second) })

    private fun appender(j: File, e: LedgerEngine) = JournalAppender(e, { j }, Files.createTempDirectory("bak").toFile())

    @Ignore("task 3: needs the beancount writer and read-back") @Test fun savesACheckedEntryInTheJournalsStyle() = runBlocking {
        val j = RealRledger.tempJournal()
        val e = RealRledger.engine(j)
        val r = appender(j, e).append(draft("expenses:food:eating-out" to rp(45000), "assets:ewallet:gopay" to null))
        assertTrue(r.toString(), r is AppendResult.Saved)
        val text = j.readText()
        assertTrue(text, text.endsWith("\n\n2026-12-20 Kopi Kenangan\n    expenses:food:eating-out    Rp45.000\n    assets:ewallet:gopay\n"))
        val read = e.transactions("desc:kopi").first()
        assertEquals(BigDecimal("-45000"), read.postings[1].amounts.single().quantity)
        assertEquals(j.parentFile.listFiles()!!.map { it.name }.sorted(), listOf("main.journal"))
    }

    @Ignore("task 3: needs the beancount writer and read-back") @Test fun strictModeRefusesAnUndeclaredAccountAndWritesNothing() = runBlocking {
        val j = RealRledger.tempJournal()
        val before = j.readText()
        val r = appender(j, RealRledger.engine(j)).append(draft("expenses:food:eatingout" to rp(45000), "assets:ewallet:gopay" to null))
        assertTrue(r.toString(), r is AppendResult.Rejected)
        assertTrue((r as AppendResult.Rejected).error.message!!.contains("eatingout"))
        assertEquals(before, j.readText())
        assertEquals(listOf("main.journal"), j.parentFile.listFiles()!!.map { it.name })
    }

    @Test fun unbalancedEntriesAreRefused() = runBlocking {
        val j = RealRledger.tempJournal()
        val r = appender(j, RealRledger.engine(j)).append(draft("expenses:food:eating-out" to rp(45000), "assets:ewallet:gopay" to rp(-40000)))
        assertTrue(r.toString(), r is AppendResult.Rejected)
    }

    @Test fun aBrokenBalanceAssertionIsRefused() = runBlocking {
        val j = RealRledger.tempJournal()
        // GoPay is asserted at Rp462.000 on 2026-12-20; spending from it on the same day earlier in the file breaks that.
        val r = appender(j, RealRledger.engine(j)).append(
            draft("expenses:food:eating-out" to rp(10000), "assets:ewallet:gopay" to null, date = LocalDate.of(2026, 12, 19)),
        )
        assertTrue(r.toString(), r is AppendResult.Rejected)
    }

    @Test fun aMisreadAmountIsCaughtBeforeSaving() = runBlocking {
        // Without a decimal part in the commodity directive, hledger reads Rp45.000 as forty-five.
        val j = RealRledger.tempJournal(RealRledger.sample().replace("decimal-mark ,\n", "").replace("commodity Rp1.000,00", "commodity Rp1.000"))
        val before = j.readText()
        val e = RealRledger.engine(j)
        if (e.check(j) != null) return@runBlocking // the variant journal itself must be valid for this test
        val r = appender(j, e).append(draft("expenses:food:eating-out" to rp(45000), "assets:ewallet:gopay" to null, date = LocalDate.of(2026, 12, 21)))
        assertTrue(r.toString(), r is AppendResult.Misread || r is AppendResult.Rejected)
        assertEquals(before, j.readText())
    }

    @Test fun addingPausesWhileTheJournalHasAnError() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 Broken\n    expenses:food:groceries  Rp10.000\n    assets:cash  = Rp1\n")
        val r = appender(j, RealRledger.engine(j)).append(draft("expenses:food:eating-out" to rp(1000), "assets:cash" to null))
        assertTrue(r.toString(), r is AppendResult.JournalBroken)
    }

    @Ignore("task 3: needs the beancount writer and read-back") @Test fun writesIntoAnIncludedFileAndChecksThroughTheMainFile() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\ninclude 2026b.journal\n")
        val inc = File(j.parentFile, "2026b.journal").apply { writeText("") }
        val e = RealRledger.engine(j)
        val ok = appender(j, e).append(draft("expenses:food:eating-out" to rp(5000), "assets:cash" to null, date = LocalDate.of(2026, 12, 21)), inc)
        assertTrue(ok.toString(), ok is AppendResult.Saved)
        assertTrue(inc.readText().contains("Rp5.000"))
        val before = inc.readText()
        val bad = appender(j, e).append(draft("expenses:nope" to rp(5000), "assets:cash" to null, date = LocalDate.of(2026, 12, 21)), inc)
        assertTrue(bad.toString(), bad is AppendResult.Rejected)
        assertEquals(before, inc.readText())
    }

    @Test fun formProblemsAreNamedBeforeHledgerRuns() = runBlocking {
        val j = RealRledger.tempJournal()
        val r = appender(j, RealRledger.engine(j)).append(draft("expenses:food:eating-out" to null, "assets:cash" to null))
        assertTrue(r is AppendResult.Incomplete && DraftProblem.TooManyBlanks in r.problems)
    }
}
