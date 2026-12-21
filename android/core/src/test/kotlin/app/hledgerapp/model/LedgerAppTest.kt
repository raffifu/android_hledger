package app.hledgerapp.model

import app.hledgerapp.core.RealRledger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.eclipse.jgit.api.Git
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** The whole flow the phone runs, against real rledger: set up, read, add, sync. */
class LedgerAppTest {
    @Before fun need() = RealRledger.assume()

    private fun platform() = object : Platform {
        override val rledgerBinary = RealRledger.binary!!
        override val filesDir: File = Files.createTempDirectory("app").toFile()
        override val zone: ZoneId = ZoneId.of("Asia/Jakarta")
        override fun hasAllFilesAccess() = true
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test fun folderModeReadsAndAdds() = runBlocking {
        val j = RealRledger.tempJournal()
        val app = LedgerApp(platform(), MemorySettingsStore(AppSettings(source = JournalSource.Folder(j.parentFile.absolutePath), mainFile = j.name)), scope)
        app.refresh()
        val h = (app.health.value as Load.Ready).value
        assertNull(h.error)
        assertTrue(app.accounts.value.isNotEmpty())
        val m = AddModel(app, scope)
        m.edit { it.copy(amount = "45000", category = "Expenses:Food:Eating-Out", account = "Assets:Ewallet:Gopay", description = "Kopi") }
        m.save()
        repeat(100) { if (m.phase.value is AddPhase.Done || m.error.value != null) return@repeat; Thread.sleep(100) }
        assertTrue("${m.error.value}", m.phase.value is AddPhase.Done)
        assertTrue(j.readText().contains("  Expenses:Food:Eating-Out  45000 IDR\n"))
    }

    @Test fun emptyFolderGetsMainJournal() {
        val dir = Files.createTempDirectory("empty").toFile()
        val app = LedgerApp(platform(), MemorySettingsStore(), scope)
        assertEquals(listOf("main.beancount"), app.journalCandidates(dir))
        assertTrue(File(dir, "main.beancount").isFile)
    }

    @Test fun wizardStartsAnEmptyFolderThenRefuses() = runBlocking {
        val dir = Files.createTempDirectory("empty").toFile()
        val app = LedgerApp(platform(), MemorySettingsStore(AppSettings(source = JournalSource.Folder(dir.absolutePath))), scope)
        app.journalCandidates(dir)
        assertTrue(app.setupNeeded())
        assertTrue(app.createStarter(SetupDraft()) is SetupResult.Created)
        assertFalse(app.setupNeeded())
        assertNull((app.health.value as Load.Ready).value.error)
        assertEquals(SetupResult.NotEmpty, app.createStarter(SetupDraft()))
    }

    @Test fun gitModeClonesAddsAndPushes() = runBlocking {
        val remote = Files.createTempDirectory("remote").toFile()
        Git.init().setBare(true).setDirectory(remote).setInitialBranch("main").call().close()
        val laptop = Files.createTempDirectory("laptop").toFile()
        Git.init().setDirectory(laptop).setInitialBranch("main").call().use { g ->
            File(laptop, "main.beancount").writeText(RealRledger.sample())
            File(laptop, ".gitattributes").writeText("*.beancount merge=union\n")
            g.add().addFilepattern(".").call()
            g.commit().setMessage("start").setAuthor("t", "t@x").setSign(false).call()
            g.remoteAdd().setName("origin").setUri(org.eclipse.jgit.transport.URIish(remote.toURI().toString())).call()
            g.push().setRemote("origin").add("main").call()
        }
        val app = LedgerApp(platform(), MemorySettingsStore(), scope)
        app.cloneRepo(remote.toURI().toString(), "", "", "")
        app.updateSettings { it.copy(source = JournalSource.GitRepo(remote.toURI().toString())) }
        app.refresh()
        val m = AddModel(app, scope)
        m.edit { it.copy(amount = "12500", category = "Expenses:Transport:Train", account = "Assets:Ewallet:Gopay", description = "LRT Jabodebek") }
        m.save()
        repeat(150) { if (m.phase.value is AddPhase.Done || m.error.value != null) return@repeat; Thread.sleep(100) }
        val done = m.phase.value as AddPhase.Done
        assertTrue(done.outcome.toString(), done.outcome.pushed)
        Git.open(laptop).use { g -> g.pull().setRemote("origin").setRemoteBranchName("main").call() }
        assertTrue(File(laptop, "main.beancount").readText().contains("LRT Jabodebek"))
        assertEquals(0, app.sync.value.waiting)
    }
}
