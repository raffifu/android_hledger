package app.hledgerapp.model

import app.hledgerapp.core.ConflictChoice
import app.hledgerapp.core.FakeStore
import app.hledgerapp.core.FirstSync
import app.hledgerapp.core.FirstSyncChoice
import app.hledgerapp.core.RealRledger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** Two phones on one bucket, against real rledger: join, add, sync, and a merge rledger refuses. */
class S3SyncAppTest {
    @Before fun need() = RealRledger.assume()

    private val bucket = FakeStore()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cfg = S3Config("https://acct.r2.cloudflarestorage.com", "ledger-me", "ledger/", "AKID")

    private fun phone(name: String, source: JournalSource): LedgerApp {
        val p = object : Platform {
            override val rledgerBinary = RealRledger.binary!!
            override val filesDir: File = Files.createTempDirectory("app-$name").toFile()
            override val zone: ZoneId = ZoneId.of("Asia/Jakarta")
            override fun hasAllFilesAccess() = true
            override val deviceName = name
        }
        return LedgerApp(p, MemorySettingsStore(AppSettings(source = source)), scope).also { it.objectStoreFactory = { bucket } }
    }

    private fun draft(app: LedgerApp, amount: String, what: String): AddModel {
        val m = AddModel(app, scope)
        m.edit { it.copy(amount = amount, category = "Expenses:Food:Eating-Out", account = "Assets:Ewallet:Gopay", description = what) }
        return m
    }

    private fun save(m: AddModel) {
        m.save()
        repeat(150) { if (m.phase.value is AddPhase.Done || m.error.value != null) return@repeat; Thread.sleep(100) }
        assertTrue("${m.error.value}", m.phase.value is AddPhase.Done)
    }

    @Test fun aFolderAlreadyInUseJoinsAndAnAppStoragePhoneDownloads() = runBlocking {
        val folder = RealRledger.tempJournal().parentFile
        val a = phone("A", JournalSource.Folder(folder.absolutePath))
        a.refresh()
        assertEquals(FirstSync.RemoteEmpty, a.s3FirstSync(cfg, "secret", folder))
        assertTrue(a.s3Probe(cfg, "secret", folder).conditionalWrites)
        assertEquals(1, a.s3Join(cfg, "secret", folder, FirstSyncChoice.Upload))
        assertNotNull(a.s3())

        val b = phone("B", JournalSource.AppStorage)
        val fs = b.s3FirstSync(cfg, "secret", b.appJournalDir.apply { mkdirs() })
        assertTrue(fs is FirstSync.LocalEmpty)
        b.s3Join(cfg, "secret", b.appJournalDir, FirstSyncChoice.Download)
        b.refresh()
        assertNull((b.health.value as Load.Ready).value.error)

        save(draft(a, "45000", "Kopi"))
        assertEquals(2, a.sync.value.version)
        b.refresh()
        assertTrue(File(b.appJournalDir, "main.beancount").readText().contains("Kopi"))
        assertEquals(listOf(2, 1), b.s3History().map { it.version })
    }

    @Test fun bothPhonesAddAndTheLaterOneMerges() = runBlocking {
        val folder = RealRledger.tempJournal().parentFile
        val a = phone("A", JournalSource.Folder(folder.absolutePath))
        a.s3Join(cfg, "secret", folder, FirstSyncChoice.Upload)
        val b = phone("B", JournalSource.AppStorage)
        b.s3Join(cfg, "secret", b.appJournalDir.apply { mkdirs() }, FirstSyncChoice.Download)
        // B saves offline first, then A saves; B's next sync merges both.
        val bJournal = File(b.appJournalDir, "main.beancount")
        save(draft(a, "12000", "Indomaret"))
        bJournal.appendText("\n2026-12-28 * \"Grab\" \"\"\n  Expenses:Food:Eating-Out  35000 IDR\n  Assets:Ewallet:Gopay\n")
        b.syncNow()
        assertNull(b.sync.value.conflict?.let { it.error + "\n" + String(it.merged.getValue("main.beancount")).takeLast(600) }, b.sync.value.problem)
        assertEquals(3, b.sync.value.version)
        assertTrue(bJournal.readText().let { it.contains("Indomaret") && it.contains("Grab") })
        a.syncNow()
        assertTrue(File(folder, "main.beancount").readText().contains("Grab"))
    }

    @Test fun aMergeThatBreaksABalanceAssertionWaitsForThePerson() = runBlocking {
        val folder = RealRledger.tempJournal().parentFile
        val a = phone("A", JournalSource.Folder(folder.absolutePath))
        a.s3Join(cfg, "secret", folder, FirstSyncChoice.Upload)
        val b = phone("B", JournalSource.AppStorage)
        b.s3Join(cfg, "secret", b.appJournalDir.apply { mkdirs() }, FirstSyncChoice.Download)
        val bJournal = File(b.appJournalDir, "main.beancount")
        val before = bJournal.readText()
        // Each phone opens the same account; together the journal declares it twice, which rledger refuses.
        File(folder, "main.beancount").appendText("\n2026-12-28 open Assets:Twice\n")
        a.syncNow()
        bJournal.appendText("\n2026-12-29 open Assets:Twice\n")
        b.syncNow()
        assertEquals("s3-conflict", b.sync.value.problem)
        assertNotNull(b.sync.value.conflict)
        assertEquals(before + "\n2026-12-29 open Assets:Twice\n", bJournal.readText())
        assertEquals(2, bucket.objects.keys.count { it.contains("versions/") })
        b.s3Resolve(ConflictChoice.TakeTheirs)
        assertEquals(File(folder, "main.beancount").readText(), bJournal.readText())
        assertNull(b.sync.value.conflict)
        b.s3Stop()
        assertNull(b.s3())
        assertFalse(b.settings.value.s3 != null)
    }
}
