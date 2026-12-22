package app.hledgerapp.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.time.LocalDate

class AppenderTest {
    @Before fun need() = RealRledger.assume()

    private fun idr(v: Long) = Amount("IDR", BigDecimal(v))
    private fun draft(vararg p: Pair<String, Amount?>, date: LocalDate = LocalDate.of(2026, 12, 20), payee: String = "Kopi Kenangan", narration: String = "") =
        EntryDraft(date = date, payee = payee, narration = narration, postings = p.map { DraftPosting(it.first, it.second) })

    private fun appender(j: File, e: LedgerEngine) = JournalAppender(e, { j }, Files.createTempDirectory("bak").toFile())

    private fun message(r: AppendResult) = (r as AppendResult.Rejected).error.message!!

    @Test fun savesACheckedEntryAsBeancount() = runBlocking {
        val j = RealRledger.tempJournal()
        val e = RealRledger.engine(j)
        val r = appender(j, e).append(draft("Expenses:Food:Eating-Out" to idr(45000), "Assets:Ewallet:Gopay" to null, narration = "oat \"latte\""))
        assertTrue(r.toString(), r is AppendResult.Saved)
        val text = j.readText()
        assertTrue(text, text.endsWith("Gopay\n\n2026-12-20 * \"Kopi Kenangan\" \"oat \\\"latte\\\"\"\n  Expenses:Food:Eating-Out  45000 IDR\n  Assets:Ewallet:Gopay\n"))
        assertEquals(listOf("main.beancount"), j.parentFile.listFiles()!!.map { it.name })
        // rledger reads the amount as typed: Gopay had 462000 IDR, so 417000 IDR is left.
        j.appendText("\n2026-12-21 balance Assets:Ewallet:Gopay  417000 IDR\n")
        assertNull(e.check(j))
    }

    @Test fun anUndeclaredAccountIsRefusedAndNothingIsWritten() = runBlocking {
        val j = RealRledger.tempJournal()
        val before = j.readText()
        val r = appender(j, RealRledger.engine(j)).append(draft("Expenses:Food:Eatingout" to idr(45000), "Assets:Ewallet:Gopay" to null))
        assertTrue(r.toString(), r is AppendResult.Rejected)
        assertTrue(message(r), message(r).contains("Expenses:Food:Eatingout"))
        assertEquals(before, j.readText())
        assertEquals(listOf("main.beancount"), j.parentFile.listFiles()!!.map { it.name })
    }

    @Test fun declareRefusesANameWithASpace() = runBlocking {
        val j = RealRledger.tempJournal()
        val before = j.readText()
        val r = appender(j, RealRledger.engine(j)).declare(listOf("Expenses:Foo Bar"))
        assertEquals(AppendResult.Incomplete(listOf(DraftProblem.BadAccountName)), r)
        assertEquals(before, j.readText())
    }

    @Test fun badMetadataKeysAreLeftOutOfTheEntry() {
        val d = draft("Expenses:Food:Eating-Out" to idr(1), "Assets:Cash" to null).copy(meta = listOf("jago" to "T1", "Bad Key" to "x", "a:b" to "y", "Up" to "z"))
        assertEquals("2026-12-20 * \"Kopi Kenangan\" \"\"\n  jago: \"T1\"\n", JournalWriter.render(d).substringBefore("  Expenses"))
    }

    @Test fun unbalancedEntriesAreRefused() = runBlocking {
        val j = RealRledger.tempJournal()
        val r = appender(j, RealRledger.engine(j)).append(draft("Expenses:Food:Eating-Out" to idr(45000), "Assets:Ewallet:Gopay" to idr(-40000)))
        assertTrue(r.toString(), r is AppendResult.Rejected)
        assertTrue(message(r), message(r).contains("does not balance"))
    }

    @Test fun aBrokenBalanceAssertionIsRefused() = runBlocking {
        // Gopay is asserted at 462000 IDR on 2026-12-21; spending from it the day before breaks that.
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 balance Assets:Ewallet:Gopay  462000 IDR\n")
        val e = RealRledger.engine(j)
        assertNull(e.check(j))
        val r = appender(j, e).append(draft("Expenses:Food:Eating-Out" to idr(10000), "Assets:Ewallet:Gopay" to null, date = LocalDate.of(2026, 12, 19)))
        assertTrue(r.toString(), r is AppendResult.Rejected)
        assertTrue(message(r), message(r).contains("Balance failed for Assets:Ewallet:Gopay"))
    }

    @Test fun addingPausesWhileTheJournalHasAnError() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\n2026-12-21 * \"Broken\" \"\"\n  Expenses:Food:Groceries  10000 IDR\n  Assets:Cash  -1 IDR\n")
        val r = appender(j, RealRledger.engine(j)).append(draft("Expenses:Food:Eating-Out" to idr(1000), "Assets:Cash" to null))
        assertTrue(r.toString(), r is AppendResult.JournalBroken)
        assertTrue((r as AppendResult.JournalBroken).error.message!!, r.error.message!!.contains("does not balance"))
    }

    @Test fun writesIntoAnIncludedFileAndChecksThroughTheMainFile() = runBlocking {
        val j = RealRledger.tempJournal(RealRledger.sample() + "\ninclude \"2026b.beancount\"\n")
        val inc = File(j.parentFile, "2026b.beancount").apply { writeText("") }
        val e = RealRledger.engine(j)
        val ok = appender(j, e).append(draft("Expenses:Food:Eating-Out" to idr(5000), "Assets:Cash" to null, date = LocalDate.of(2026, 12, 21)), inc)
        assertTrue(ok.toString(), ok is AppendResult.Saved)
        assertTrue(inc.readText(), inc.readText().contains("  Expenses:Food:Eating-Out  5000 IDR\n"))
        val before = inc.readText()
        val bad = appender(j, e).append(draft("Expenses:Nope" to idr(5000), "Assets:Cash" to null, date = LocalDate.of(2026, 12, 21)), inc)
        assertTrue(bad.toString(), bad is AppendResult.Rejected)
        assertEquals(before, inc.readText())
    }

    @Test fun formProblemsAreNamedBeforeRledgerRuns() = runBlocking {
        val j = RealRledger.tempJournal()
        val r = appender(j, RealRledger.engine(j)).append(draft("Expenses:Food:Eating-Out" to null, "Assets:Cash" to null))
        assertTrue(r is AppendResult.Incomplete && DraftProblem.TooManyBlanks in r.problems)
    }
}
