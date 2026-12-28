package app.hledgerapp.plugins

import app.hledgerapp.core.RealRledger
import app.hledgerapp.model.AddOutcome
import app.hledgerapp.model.AppSettings
import app.hledgerapp.model.JournalSource
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.MemorySettingsStore
import app.hledgerapp.model.Platform
import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.Flow
import app.hledgerapp.plugin.InboxStore
import app.hledgerapp.plugin.ItemState
import app.hledgerapp.plugin.MemoryPluginStorage
import app.hledgerapp.plugin.Plugin
import app.hledgerapp.plugin.PluginContext
import app.hledgerapp.plugin.Proposal
import app.hledgerapp.plugin.Resolution
import app.hledgerapp.plugin.SyncResult
import app.hledgerapp.plugin.Tag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** Plugin proposals through the real save path: strict check, tags, doubles, and never written twice. */
class PluginHostTest {
    @Before fun need() = RealRledger.assume()

    private class FakePlugin : Plugin {
        override val id = "jago"
        override val name = "Test"
        var next: List<Proposal> = emptyList()
        val resolved = mutableListOf<Pair<String, Resolution>>()
        /** The plugin's settings as they are now, applied to a waiting proposal. */
        var remap: (Proposal) -> Proposal = { it }
        override suspend fun sync(ctx: PluginContext) = SyncResult(next)
        override suspend fun refresh(ctx: PluginContext, proposal: Proposal) = remap(proposal)
        override suspend fun onResolved(ctx: PluginContext, proposal: Proposal, choice: Choice?, resolution: Resolution) {
            resolved += proposal.id to resolution
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun setup(journal: String = RealRledger.sample()): Triple<LedgerApp, PluginHost, FakePlugin> {
        val j = RealRledger.tempJournal(journal)
        val files = Files.createTempDirectory("app").toFile()
        val platform = object : Platform {
            override val rledgerBinary = RealRledger.binary!!
            override val filesDir: File = files
            override val zone: ZoneId = ZoneId.of("Asia/Jakarta")
            override fun hasAllFilesAccess() = true
        }
        val app = LedgerApp(platform, MemorySettingsStore(AppSettings(source = JournalSource.Folder(j.parentFile.absolutePath), mainFile = j.name, plugins = setOf("jago"))), scope)
        val plugin = FakePlugin()
        val storage = MemoryPluginStorage()
        return Triple(app, PluginHost(app, InboxStore(File(files, "inbox.json")), listOf(plugin), { storage }), plugin)
    }

    private fun spend(id: String, amount: Long, target: String? = null, auto: Boolean = target != null, date: String = "2026-12-20") = Proposal(
        pluginId = "jago", id = id, date = date, amount = amount, payee = "Warung Contoh", flow = Flow.Spending,
        account = "Assets:Bank:Jago:Main", target = target, auto = auto,
        choices = listOf(Choice("Eating out", "Expenses:Food:Eating-Out", "c1"), Choice("Groceries", "Expenses:Food:Groceries", "c2")),
        tags = listOf(Tag("method", "qris")), detail = "QRIS",
    )

    @Test fun autoProposalIsWrittenOnceWithTags() = runBlocking {
        val (app, host, plugin) = setup()
        plugin.next = listOf(spend("T1", 45000, "Expenses:Food:Eating-Out"))
        host.sync(plugin)
        val text = app.mainJournal()!!.readText()
        assertTrue(text, text.contains("2026-12-20 * \"Warung Contoh\" \"\"\n  jago: \"T1\"\n  method: \"qris\"\n"))
        assertTrue(text, text.contains("  Expenses:Food:Eating-Out  45000 IDR"))
        assertTrue(text, !text.contains("#"))
        assertTrue(host.items.value.isEmpty())
        assertEquals(listOf("T1" to Resolution.Written), plugin.resolved)
        // The server didn't hear and offers it again: the journal metadata wins, nothing is written twice.
        host.sync(plugin)
        assertEquals(1, Regex("jago: \"T1\"").findAll(app.mainJournal()!!.readText()).count())
        assertEquals(2, plugin.resolved.size)
    }

    @Test fun pluginEntriesAreRupiahWhateverTheMainCurrency() = runBlocking {
        val (app, host, plugin) = setup(RealRledger.sample().replace("\"operating_currency\" \"IDR\"", "\"operating_currency\" \"USD\""))
        plugin.next = listOf(spend("T9", 45000, "Expenses:Food:Eating-Out"))
        host.sync(plugin)
        val text = app.mainJournal()!!.readText()
        assertTrue(text, text.contains("  Expenses:Food:Eating-Out  45000 IDR"))
        assertTrue(text, !text.contains("45000 USD"))
    }

    @Test fun waitingProposalSavesOnPick() = runBlocking {
        val (app, host, plugin) = setup()
        plugin.next = listOf(spend("T2", 27000, date = "2026-12-18"))
        host.sync(plugin)
        assertEquals(1, host.items.value.size)
        val item = host.items.value.single()
        assertEquals(ItemState.Waiting, item.state)
        val out = host.pick(item.proposal.key, item.proposal.choices[1])
        assertTrue(out.toString(), out is PickOutcome.Saved)
        assertTrue(app.mainJournal()!!.readText().contains("2026-12-18 * \"Warung Contoh\""))
        assertTrue(app.mainJournal()!!.readText().contains("  Expenses:Food:Groceries  27000 IDR\n"))
        assertTrue(host.items.value.isEmpty())
    }

    @Test fun handTypedEntryLooksAlreadyAdded() = runBlocking {
        val (_, host, plugin) = setup()
        // The fixture has Superindo, Rp412.000 from assets:bank:jago:main on 2026-12-19, typed by hand.
        plugin.next = listOf(spend("T3", 412000, "Expenses:Food:Groceries", date = "2026-12-20"))
        host.sync(plugin)
        val item = host.items.value.single()
        assertEquals(ItemState.LooksAdded, item.state)
        assertTrue(item.message!!.contains("Superindo"))
        host.skip(item.proposal.key)
        assertEquals(listOf("T3" to Resolution.AlreadyInJournal), plugin.resolved)
    }

    @Test fun undeclaredAccountFailsUntilDeclared() = runBlocking {
        val (app, host, plugin) = setup()
        plugin.next = listOf(spend("T4", 15000, "expenses:charity", date = "2026-12-21"))
        host.sync(plugin)
        val item = host.items.value.single()
        assertEquals(ItemState.Failed, item.state)
        assertTrue(item.message!!.contains("Expenses:Charity"))
        assertTrue(!app.mainJournal()!!.readText().contains("jago: \"T4\""))
        val declared = app.declareAccounts(listOf("expenses:charity"))
        assertTrue(declared.toString(), declared is AddOutcome.Saved)
        host.sync(plugin)
        assertTrue(host.items.value.isEmpty())
        assertTrue(app.mainJournal()!!.readText().contains("2000-01-01 open Expenses:Charity\n"))
        assertTrue(app.mainJournal()!!.readText().contains("jago: \"T4\""))
    }

    @Test fun lowercaseAccountsAreWrittenCapitalised() = runBlocking {
        val (app, host, plugin) = setup()
        plugin.next = listOf(spend("T5", 9000, "expenses:food:groceries", date = "2026-12-21").copy(account = "assets:bank:jago:main"))
        host.sync(plugin)
        assertTrue(app.mainJournal()!!.readText().contains("  Expenses:Food:Groceries  9000 IDR\n  Assets:Bank:Jago:Main\n"))
    }

    @Test fun waitingItemFollowsTheNewestMappingUntilSaved() = runBlocking {
        val (app, host, plugin) = setup()
        plugin.next = listOf(spend("T6", 33333, date = "2026-12-21"))
        host.sync(plugin)
        assertEquals("Assets:Bank:Jago:Main", host.items.value.single().proposal.account)
        // The pocket is mapped to another account after the item came in; the server doesn't send it again.
        plugin.next = emptyList()
        plugin.remap = { it.copy(account = "Assets:Bank:BCA") }
        host.refresh()
        assertEquals("Assets:Bank:BCA", host.items.value.single().proposal.account)
        // Mapped once more, and this time a category moved too: the save takes both as they are now, even from a
        // notification button shown before the change.
        plugin.remap = { p -> p.copy(account = "Assets:Cash", choices = p.choices.map { if (it.key == "c2") it.copy(account = "Expenses:Food:Eating-Out") else it }) }
        val out = host.pick("jago:T6", Choice("Groceries", "Expenses:Food:Groceries", "c2"))
        assertTrue(out.toString(), out is PickOutcome.Saved)
        val text = app.mainJournal()!!.readText()
        assertTrue(text, text.contains("  Expenses:Food:Eating-Out  33333 IDR\n  Assets:Cash\n"))
        assertTrue(host.items.value.isEmpty())
    }

    @Test fun syncRemapsItemsTheServerDidNotSendAgain() = runBlocking {
        val (_, host, plugin) = setup()
        plugin.next = listOf(spend("T7", 44444, date = "2026-12-21"))
        host.sync(plugin)
        plugin.next = emptyList()
        plugin.remap = { it.copy(account = "Assets:Bank:BCA") }
        host.sync(plugin)
        assertEquals("Assets:Bank:BCA", host.items.value.single().proposal.account)
        // A plugin that fails to rebuild leaves the item as it was.
        plugin.remap = { error("broken settings") }
        host.sync(plugin)
        assertEquals("Assets:Bank:BCA", host.items.value.single().proposal.account)
    }
}
