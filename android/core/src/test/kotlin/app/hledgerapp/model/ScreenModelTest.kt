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
        return LedgerApp(p, MemorySettingsStore(AppSettings(source = JournalSource.Folder(j.parentFile.absolutePath))), scope)
    }

    private fun waitFor(cond: () -> Boolean) { repeat(100) { if (cond()) return; Thread.sleep(50) } }

    @Ignore("task 3") @Test fun aBadQueryKeepsTheLastGoodResults() = runBlocking {
        val m = TransactionsModel(app(), scope)
        m.run("desc:superindo")
        waitFor { (m.results.value as? Load.Ready)?.value?.size == 1 }
        assertEquals(1, (m.results.value as Load.Ready).value.size)
        m.run("date:nonsense")
        waitFor { m.queryError.value != null }
        assertNotNull(m.queryError.value)
        assertEquals("desc:superindo", m.query.value)
        assertEquals(1, (m.results.value as Load.Ready).value.size)
        m.run("acct:food")
        waitFor { m.queryError.value == null && m.query.value == "acct:food" }
        assertNull(m.queryError.value)
        assertEquals(listOf("acct:food"), m.terms())
    }

    @Ignore("task 3") @Test fun accountsModelBuildsTheTreeFromHledger() = runBlocking {
        val a = app()
        a.refresh()
        val m = AccountsModel(a, scope)
        m.setPeriod(Period.AllTime)
        waitFor { m.recap.value is Load.Ready }
        val rows = m.rows()
        assertTrue(rows.any { it.kind == TreeRow.Kind.Head && it.label == "Assets" })
        m.toggle("assets:bank")
        assertTrue(m.rows().any { it.account == "assets:bank:bca" })
    }

    @Ignore("task 3") @Test fun registerTakesPlainWordsAsDescription() = runBlocking {
        val m = RegisterModel(app(), scope, "assets:bank:jago:main")
        m.search.value = "superindo"
        m.load()
        waitFor { m.rows.value is Load.Ready }
        assertEquals(1, (m.rows.value as Load.Ready).value.size)
    }
}
