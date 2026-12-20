package app.hledgerapp.core

import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.time.LocalDate

class WriterAndMergeTest {
    private val rp = AmountStyle.RUPIAH

    @Test fun rendersAnEntry() {
        val d = EntryDraft(
            date = LocalDate.of(2026, 12, 20), status = Status.Pending, description = "Kopi; Kenangan", comment = "trip: bandung",
            postings = listOf(DraftPosting("expenses:food:eating-out", Amount("Rp", BigDecimal(45000), rp)), DraftPosting("assets:ewallet:gopay", null)),
        )
        assertEquals(
            "2026-12-20 ! Kopi  ; Kenangan, trip: bandung\n    expenses:food:eating-out    Rp45.000\n    assets:ewallet:gopay\n",
            JournalWriter.render(d),
        )
    }

    @Test fun appendsWithOneBlankLine() {
        assertEquals("\nX\n", JournalWriter.appendText("a\n", "X\n"))
        assertEquals("X\n", JournalWriter.appendText("a\n\n", "X\n"))
        assertEquals("\n\nX\n", JournalWriter.appendText("a", "X\n"))
        assertEquals(3, JournalWriter.startLine("a\n", "X\n"))
        assertEquals(1, JournalWriter.startLine("", "X\n"))
    }

    @Test fun namesFormProblems() {
        fun d(vararg p: DraftPosting) = EntryDraft(LocalDate.now(), postings = p.toList())
        val a = Amount("Rp", BigDecimal(1), rp)
        assertTrue(DraftProblem.SameAccount in JournalWriter.problems(d(DraftPosting("x", a), DraftPosting("x", null))))
        assertTrue(DraftProblem.MissingAccount in JournalWriter.problems(d(DraftPosting("x", a), DraftPosting("", a))))
        assertTrue(DraftProblem.BadAccountName in JournalWriter.problems(d(DraftPosting("a  b", a), DraftPosting("y", null))))
        assertTrue(DraftProblem.NoAmount in JournalWriter.problems(d(DraftPosting("x", null), DraftPosting("y", null))))
        assertEquals(emptyList<DraftProblem>(), JournalWriter.problems(d(DraftPosting("x", a), DraftPosting("y", null))))
    }

    @Test fun unionKeepsEntriesAddedOnBothSides() {
        val base = "2026-12-01 A\n  a  1\n  b\n"
        val ours = base + "\n2026-12-20 Phone\n  a  2\n  b\n"
        val theirs = base + "\n2026-12-20 Laptop\n  a  3\n  b\n"
        val merged = String(UnionMerge.merge(base.toByteArray(), ours.toByteArray(), theirs.toByteArray()))
        assertTrue(merged, merged.contains("Phone") && merged.contains("Laptop"))
        assertTrue(merged.startsWith(base))
        assertTrue(merged.indexOf("Phone") < merged.indexOf("Laptop"))
    }

    private fun tmp() = Files.createTempDirectory("git").toFile()

    /** A bare remote and a laptop clone with one commit of [file] on main. */
    private fun laptopAndRemote(file: String, text: String): Pair<File, File> {
        val remote = tmp()
        Git.init().setBare(true).setDirectory(remote).setInitialBranch("main").call().close()
        val laptop = tmp()
        Git.init().setDirectory(laptop).setInitialBranch("main").call().use { g ->
            File(laptop, file).writeText(text)
            g.add().addFilepattern(file).call()
            g.commit().setMessage("start").setAuthor("t", "t@x").setSign(false).call()
            g.remoteAdd().setName("origin").setUri(org.eclipse.jgit.transport.URIish(remote.toURI().toString())).call()
            g.push().setRemote("origin").add("main").call()
        }
        return remote to laptop
    }

    @Test fun gitSyncMergesJournalLinesFromTwoDevices() {
        val (remote, laptop) = laptopAndRemote("main.journal", "2026-12-01 A\n  a  1\n  b\n")
        val phoneDir = tmp()
        val phone = GitSync(phoneDir, { GitAuthor("Phone", "phone@example.invalid") }, { null })
        phone.cloneFrom(remote.toURI().toString())
        // both add an entry
        File(phoneDir, "main.journal").appendText("\n2026-12-20 Phone\n  a  2\n  b\n")
        assertTrue(phone.commit(listOf("main.journal"), "Add Phone"))
        Git.open(laptop).use { g ->
            File(laptop, "main.journal").appendText("\n2026-12-20 Laptop\n  a  3\n  b\n")
            g.add().addFilepattern("main.journal").call()
            g.commit().setMessage("laptop").setAuthor("t", "t@x").setSign(false).call()
            g.push().setRemote("origin").add("main").call()
        }
        assertEquals(GitSync.PushResult.Rejected, phone.push())
        val r = phone.pull()
        assertTrue(r.toString(), r is PullResult.Merged)
        val text = File(phoneDir, "main.journal").readText()
        assertTrue(text, text.contains("Phone") && text.contains("Laptop"))
        assertEquals(GitSync.PushResult.Pushed, phone.push())
        assertEquals(0, phone.state().ahead)
        assertEquals(GitSync.PushResult.NothingToPush, phone.push())
    }

    @Test fun nonJournalConflictsAreLeftAlone() {
        val (remote, laptop) = laptopAndRemote("notes.txt", "one\n")
        val phoneDir = tmp()
        val phone = GitSync(phoneDir, { GitAuthor("Phone", "p@x") }, { null })
        phone.cloneFrom(remote.toURI().toString())
        File(phoneDir, "notes.txt").writeText("phone\n"); phone.commit(listOf("notes.txt"), "p")
        Git.open(laptop).use { g -> File(laptop, "notes.txt").writeText("laptop\n"); g.add().addFilepattern("notes.txt").call(); g.commit().setMessage("l").setAuthor("t", "t@x").setSign(false).call(); g.push().setRemote("origin").add("main").call() }
        val r = phone.pull()
        assertTrue(r.toString(), r is PullResult.Conflict)
        assertEquals("phone\n", File(phoneDir, "notes.txt").readText())
    }
}
