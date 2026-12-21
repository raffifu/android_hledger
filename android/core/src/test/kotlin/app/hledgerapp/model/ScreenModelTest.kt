package app.hledgerapp.model

import app.hledgerapp.core.Period
import app.hledgerapp.core.RealRledger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Ignore
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

class ScreenModelTest {
    @Before fun need() = RealRledger.assume()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun app(): LedgerApp {
        val j = RealRledger.tempJournal()
        val p = object : Platform {
            override val hledgerBinary = RealRledger.binary!!
            override val filesDir: File = Files.createTempDirectory("app").toFile()
            override val zone: ZoneId = ZoneId.of("Asia/Jakarta")
            override fun hasAllFilesAccess() = true
        }
        return LedgerApp(p, MemorySettingsStore(AppSettings(source = JournalSource.Folder(j.parentFile.absolutePath), mainFile = j.name)), scope)
    }

    private fun waitFor(cond: () -> Boolean) { repeat(100) { if (cond()) return; Thread.sleep(50) } }

    @Test fun aBadQueryKeepsTheLastGoodResults() = runBlocking {
        val m = TransactionsModel(app(), scope)
        m.run("date:2026-12-20")
        waitFor { (m.results.value as? Load.Ready)?.value?.size == 1 }
        assertEquals(1, (m.results.value as Load.Ready).value.size)
        m.run("date:nonsense")
        waitFor { m.queryError.value != null }
        assertNotNull(m.queryError.value)
        assertEquals("date:2026-12-20", m.query.value)
        assertEquals(1, (m.results.value as Load.Ready).value.size)
        m.run("date:2026-12-19..")
        waitFor { m.queryError.value == null && m.query.value == "date:2026-12-19.." }
        assertNull(m.queryError.value)
        assertEquals(listOf("date:2026-12-19.."), m.terms())
    }

    @Test fun accountsModelBuildsTheTreeFromHledger() = runBlocking {
        val a = app()
        a.refresh()
        val m = AccountsModel(a, scope)
        m.setPeriod(Period.AllTime)
        waitFor { m.recap.value is Load.Ready }
        val rows = m.rows()
        assertTrue(rows.any { it.kind == TreeRow.Kind.Head && it.label == "Assets" })
        m.toggle("Assets:Bank")
        assertTrue(m.rows().any { it.account == "Assets:Bank:BCA" })
    }

    @Ignore("task 4: plain words become a description search") @Test fun registerTakesPlainWordsAsDescription() = runBlocking {
        val m = RegisterModel(app(), scope, "Assets:Bank:Jago:Main")
        m.search.value = "superindo"
        m.load()
        waitFor { m.rows.value is Load.Ready }
        assertEquals(1, (m.rows.value as Load.Ready).value.size)
    }
}
