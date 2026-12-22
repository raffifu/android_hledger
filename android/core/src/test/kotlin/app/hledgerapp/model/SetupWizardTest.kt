package app.hledgerapp.model

import app.hledgerapp.core.GitAuth
import app.hledgerapp.core.GitAuthor
import app.hledgerapp.core.GitSync
import app.hledgerapp.core.RealRledger
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.util.Locale

class SetupWizardTest {
    @Before fun need() = RealRledger.assume()

    private val today = LocalDate.of(2026, 12, 21)
    private val id = Locale("id", "ID")
    private fun dir() = Files.createTempDirectory("setup").toFile()
    private fun engine(root: File) = RealRledger.engine(File(root, "main.beancount"))

    @Test fun textHasOptionOpensAndOneOpeningEntry() {
        val t = SetupDraft().withBalance("Assets:Bank", "1.500.000").withBalance("Assets:Cash", "45.000").text(today, id)
        assertTrue(t.startsWith("option \"operating_currency\" \"IDR\"\n\n2000-01-01 open Assets:Cash\n2000-01-01 open Assets:Bank\n"))
        assertTrue(t.contains("2000-01-01 open Equity:Opening-Balances\n"))
        assertFalse("untick Shopping", t.contains("Shopping"))
        assertTrue(t.contains("2026-12-21 * \"\" \"Opening balances\"\n"))
        assertTrue(Regex("  Assets:Bank +1500000 IDR\n").containsMatchIn(t))
        assertTrue(t.trimEnd().endsWith("Equity:Opening-Balances"))
        assertEquals(1, Regex("Opening balances").findAll(t).count())
    }

    @Test fun noBalancesNoEntry() = assertFalse(SetupDraft().text(today, id).contains("Opening balances\"\n"))

    @Test fun renameAddAndToggle() {
        val d = SetupDraft().renamed(1, "Assets:BCA").toggled(0).added("Assets:Jago")
        assertEquals(listOf("Assets:BCA", "Expenses:Food", "Expenses:Transport", "Expenses:Bills", "Income:Salary", "Assets:Jago"), d.chosen)
        assertEquals(listOf("Assets:BCA", "Assets:Jago"), d.balanceAccounts)
    }

    @Test fun problems() {
        assertEquals(emptyList<SetupProblem>(), SetupDraft().problems(id))
        assertEquals(listOf(SetupProblem.BadCurrency), SetupDraft().withCurrency("rp1").problems(id))
        assertEquals(listOf(SetupProblem.BadAccount("Assets:bank")), SetupDraft().renamed(1, "Assets:bank").problems(id))
        assertEquals(listOf(SetupProblem.DuplicateAccount("Assets:Cash")), SetupDraft().renamed(1, "Assets:Cash").problems(id))
        assertEquals(listOf(SetupProblem.BadBalance("Assets:Cash")), SetupDraft().withBalance("Assets:Cash", "abc").problems(id))
        assertEquals(listOf(SetupProblem.NoAccounts), SetupDraft(accounts = emptyList()).problems(id))
    }

    @Test fun stepsMoveAndStop() {
        var d = SetupDraft()
        repeat(5) { d = d.next() }
        assertEquals(SetupStep.Review, d.step)
        assertEquals(SetupStep.Balances, d.back().step)
    }

    @Test fun currencies() {
        assertTrue("IDR" in SetupCurrencies.search("rupiah", Locale.ENGLISH))
        assertEquals("IDR", SetupCurrencies.all().first())
        assertEquals("Rp45.000", SetupCurrencies.preview("IDR", id))
    }

    @Test fun folderModeWritesCheckedFile() = runBlocking {
        val root = dir()
        val d = SetupDraft().withCurrency("USD").withBalance("Assets:Bank", "100.5")
        val r = SetupWriter.create(d, today, root, "main.beancount", engine(root), locale = Locale.US) as SetupResult.Created
        assertNull(r.pushed)
        assertEquals(r.text, File(root, "main.beancount").readText())
        assertNull(engine(root).check(File(root, "main.beancount")))
        assertFalse(File(root, ".gitattributes").exists())
        assertEquals(listOf("main.beancount"), root.list()!!.toList())
    }

    @Test fun refusesNonEmptyJournal() = runBlocking {
        val root = dir()
        File(root, "main.beancount").writeText("; mine\n")
        assertEquals(SetupResult.NotEmpty, SetupWriter.create(SetupDraft(), today, root, "main.beancount", engine(root)))
        assertEquals("; mine\n", File(root, "main.beancount").readText())
        File(root, "main.beancount").writeText("  \n")
        assertTrue(SetupWriter.needed(File(root, "main.beancount")))
    }

    @Test fun failedCheckWritesNothing() = runBlocking {
        val root = dir()
        val real = engine(root)
        val refusing = object : app.hledgerapp.core.LedgerEngine by real {
            override suspend fun check(journal: File) = app.hledgerapp.core.LedgerError.JournalInvalid("nope", journal.path, 3)
        }
        val r = SetupWriter.create(SetupDraft(), today, root, "main.beancount", refusing)
        assertTrue(r.toString(), r is SetupResult.Rejected)
        assertEquals(emptyList<String>(), root.list()!!.toList())
    }

    @Test fun gitModeCommitsAndPushes() = runBlocking {
        val remote = dir()
        Git.init().setBare(true).setDirectory(remote).setInitialBranch("main").call().close()
        val work = dir()
        Git.init().setDirectory(work).setInitialBranch("main").call().use { g ->
            g.remoteAdd().setName("origin").setUri(org.eclipse.jgit.transport.URIish(remote.toURI().toString())).call()
        }
        val git = GitSync(work, { GitAuthor("t", "t@x") }, { null as GitAuth? })
        val d = SetupDraft().withBalance("Assets:Bank", "1000")
        val r = SetupWriter.create(d, today, work, "main.beancount", engine(work), git, Locale.US) as SetupResult.Created
        assertEquals(r.pushError, true, r.pushed)
        assertEquals("*.beancount merge=union\n*.bean merge=union\n", File(work, ".gitattributes").readText())
        Git.open(remote).use { g ->
            val head = g.log().call().first()
            assertEquals("Start journal", head.fullMessage)
        }
        Git.open(work).use { assertTrue(it.status().call().isClean) }
    }

    @Test fun failedCommitIsReportedAndTheJournalStays() = runBlocking {
        val notARepo = dir()
        val git = GitSync(notARepo, { GitAuthor("t", "t@x") }, { null as GitAuth? })
        val r = SetupWriter.create(SetupDraft().withBalance("Assets:Bank", "1000"), today, notARepo, "main.beancount", engine(notARepo), git, Locale.US) as SetupResult.Created
        assertEquals(false, r.pushed)
        assertTrue(r.pushError.toString(), r.pushError!!.contains("commit"))
        assertTrue(File(notARepo, "main.beancount").readText().isNotBlank())
    }
}
