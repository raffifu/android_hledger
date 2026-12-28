package app.hledgerapp.plugins.jago

import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.Flow
import app.hledgerapp.plugin.MemoryPluginStorage
import app.hledgerapp.plugin.PluginContext
import app.hledgerapp.plugin.PluginStorage
import app.hledgerapp.plugin.Resolution
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JagoPluginTest {
    private val cats = listOf(
        JagoCategory("c-food", "Food", "expenses:food", 0),
        JagoCategory("c-home", "Home", "expenses:home", 4),
        JagoCategory("c-old", "Old", "expenses:old", 9, archived = true),
    )

    private fun txn(id: String, vararg change: Pair<String, Any?>): JagoTxn {
        var t = JagoTxn(id, "qris", "out", 45000, "2026-12-20T17:30:00Z", "WARUNG CONTOH", pocket = "Main")
        for ((k, v) in change) t = when (k) {
            "fixed" -> t.copy(fixedAccount = v as String?)
            "cat" -> t.copy(categoryId = v as String?)
            "dir" -> t.copy(direction = v as String)
            "method" -> t.copy(method = v as String)
            "written" -> t.copy(writtenAt = v as String?)
            "status" -> t.copy(status = v as String)
            "pocket" -> t.copy(pocket = v as String?)
            "source" -> t.copy(sourceAccount = v as String?)
            else -> error(k)
        }
        return t
    }

    @Test fun waitingSpendGetsCategoryChoicesAndJakartaDate() {
        val p = JagoMapper.proposal(txn("t1"), JagoConfig(), cats, emptyList())!!
        // 17:30 UTC is 00:30 the next day in Jakarta
        assertEquals("2026-12-21", p.date)
        assertEquals(Flow.Spending, p.flow)
        assertNull(p.target)
        assertEquals(listOf("Food", "Home"), p.choices.map { it.label })
        assertEquals("assets:jago:main", p.account)
        assertEquals(listOf("jago" to "t1", "method" to "qris"), p.meta())
        assertEquals(false, p.auto)
    }

    @Test fun accountsFollowTheJournalAndTheMap() {
        val accounts = listOf("assets:bank:jago:main", "assets:bank:jago:sma", "expenses:food:eating-out")
        assertEquals("assets:bank:jago:main", JagoMapper.proposal(txn("t1"), JagoConfig(), cats, accounts)!!.account)
        assertEquals("assets:bank:jago:sma", JagoMapper.proposal(txn("t1", "pocket" to "SMA"), JagoConfig(), cats, accounts)!!.account)
        val cfg = JagoConfig(categories = mapOf("c-food" to "expenses:food:eating-out"), pockets = mapOf("Main" to "assets:jago"))
        val p = JagoMapper.proposal(txn("t1"), cfg, cats, accounts)!!
        assertEquals("assets:jago", p.account)
        assertEquals(Choice("Food", "expenses:food:eating-out", "c-food"), p.choices.first())
    }

    @Test fun pocketNumbersGetReadableNames() {
        // Newer QRIS mails: a bare number and no pocket name. Made-up numbers.
        val bare = txn("t1", "pocket" to null, "source" to "100000005678")
        assertEquals("100000005678", JagoMapper.pocketName(bare, JagoConfig()))
        assertEquals("assets:jago:100000005678", JagoMapper.proposal(bare, JagoConfig(), cats, emptyList())!!.account)
        // a transfer from the same pocket printed its name, so the bare one takes it
        val named = txn("t2", "pocket" to "SDC", "source" to "100000005678")
        val seen = JagoMapper.learnPocketNames(listOf(named, bare), JagoConfig())
        assertEquals(mapOf("100000005678" to "SDC"), seen)
        assertEquals("assets:jago:sdc", JagoMapper.proposal(bare, JagoConfig(seenPocketNames = seen), cats, emptyList())!!.account)
        // the owner's own name for the number wins, and the account map follows it
        val cfg = JagoConfig(seenPocketNames = seen, pocketAliases = mapOf("100000005678" to "Daily"), pockets = mapOf("Daily" to "assets:bank:jago:daily"))
        assertEquals("assets:bank:jago:daily", JagoMapper.proposal(bare, cfg, cats, emptyList())!!.account)
        assertEquals("assets:bank:jago:daily", JagoMapper.proposal(named, cfg, cats, emptyList())!!.account)
        // no number at all: the printed name, else Main
        assertEquals("SMA", JagoMapper.pocketName(txn("t3", "pocket" to "SMA"), cfg))
        assertEquals("Main", JagoMapper.pocketName(txn("t4", "pocket" to null), cfg))
        // a bare number that has a name since shows as that name in the account map
        val listed = JagoConfig(knownPockets = listOf("100000005678", "SMA"), knownPocketNumbers = listOf("100000005678"), pocketAliases = mapOf("100000005678" to "Daily"))
        assertEquals(listOf("Daily", "SMA"), JagoMapper.pocketList(listed))
        // the number never goes into the journal entry itself
        assertEquals(listOf("jago" to "t1", "method" to "qris"), JagoMapper.proposal(bare, cfg, cats, emptyList())!!.meta())
    }

    @Test fun syncLearnsPocketNamesInTheSameBatch() = runBlocking {
        val api = FakeApi()
        val plugin = JagoPlugin({ _, _ -> api }, now = { 1_000L })
        val s = MemoryPluginStorage()
        signIn(plugin, s)
        api.items = listOf(txn("t1", "pocket" to null, "source" to "100000005678"), txn("t2", "pocket" to "SDC", "source" to "100000005678"))
        val r = plugin.sync(ctx(s))
        assertEquals(listOf("assets:jago:sdc", "assets:jago:sdc"), r.proposals.map { it.account })
        val cfg = plugin.config(s)
        assertEquals(listOf("100000005678"), cfg.knownPocketNumbers)
        assertEquals(listOf("SDC"), cfg.knownPockets)
    }

    @Test fun waitingItemsFollowTheNewestPocketMap() = runBlocking {
        val api = FakeApi()
        val plugin = JagoPlugin({ _, _ -> api }, now = { 1_000L })
        val s = MemoryPluginStorage()
        signIn(plugin, s)
        // A bare-number QRIS spend comes in while its pocket maps to one account. Made-up number.
        plugin.update(s) { it.copy(pocketAliases = mapOf("100000001234" to "Daily"), pockets = mapOf("Daily" to "assets:jago:old")) }
        api.items = listOf(txn("t1", "pocket" to null, "source" to "100000001234"))
        val waiting = plugin.sync(ctx(s)).proposals.single()
        assertEquals("assets:jago:old", waiting.account)
        // The account map changes before it's saved: the item takes the newest account, with no network call.
        val queueReads = api.sinces.size
        plugin.update(s) { it.copy(pockets = mapOf("Daily" to "assets:bank:jago:daily")) }
        assertEquals("assets:bank:jago:daily", plugin.refresh(ctx(s), waiting).account)
        // and so does a new name for the pocket number
        plugin.update(s) { it.copy(pocketAliases = mapOf("100000001234" to "Bills"), pockets = it.pockets + ("Bills" to "assets:bank:jago:bills")) }
        val again = plugin.refresh(ctx(s), waiting)
        assertEquals("assets:bank:jago:bills", again.account)
        assertEquals(waiting.copy(account = again.account), again)
        assertEquals(queueReads, api.sinces.size)
        // the number still never goes into the journal entry
        assertEquals(listOf("jago" to "t1", "method" to "qris"), again.meta())
        // an item kept from before this update carries no transaction: it stays as it is
        assertEquals(waiting.copy(source = null), plugin.refresh(ctx(s), waiting.copy(source = null)))
    }

    @Test fun oneFullReadAfterTheUpdateFillsOlderInboxItems() = runBlocking {
        val api = FakeApi()
        val plugin = JagoPlugin({ _, _ -> api }, now = { 2_000L })
        val s = MemoryPluginStorage()
        signIn(plugin, s)
        // A phone that synced before this update: it has a since and a fresh full read, but no sources yet.
        plugin.update(s) { it.copy(since = "2026-12-20T00:00:00Z", lastFullSync = 1_000L, inboxSources = false) }
        plugin.sync(ctx(s))
        plugin.sync(ctx(s))
        assertEquals(listOf(null, "2026-12-21T01:00:00Z"), api.sinces)
        assertTrue(plugin.config(s).inboxSources)
    }

    @Test fun queueJsonCarriesTheSourceAccount() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val t = json.decodeFromString(JagoTxn.serializer(),
            """{"id":"t1","method":"qris","direction":"out","amount_idr":1000,"occurred_at":"2026-12-22T13:02:00Z","name":"X","pocket":null,"source_account":"100000005678"}""")
        assertEquals("100000005678", t.sourceAccount)
    }

    @Test fun picksAndFixedAccountsAreWrittenWithoutAsking() {
        val picked = JagoMapper.proposal(txn("t1", "cat" to "c-home"), JagoConfig(), cats, emptyList())!!
        assertEquals("expenses:home", picked.target)
        assertTrue(picked.auto)
        val cash = JagoMapper.proposal(txn("t2", "fixed" to "assets:cash", "method" to "cashout"), JagoConfig(), cats, emptyList())!!
        assertEquals(Flow.Transfer, cash.flow)
        assertEquals("assets:cash", cash.target)
        val fee = JagoMapper.proposal(txn("t3", "fixed" to "expenses:fees", "method" to "fee"), JagoConfig(fixed = mapOf("expenses:fees" to "expenses:bank:fees")), cats, emptyList())!!
        assertEquals(Flow.Spending, fee.flow)
        assertEquals("expenses:bank:fees", fee.target)
        val income = JagoMapper.proposal(txn("t4", "dir" to "in", "method" to "incoming"), JagoConfig(), cats, emptyList())!!
        assertEquals(Flow.Income, income.flow)
        assertEquals("income:transfers", income.target)
        val asked = JagoMapper.proposal(txn("t5", "fixed" to "assets:cash"), JagoConfig(autoWrite = false), cats, emptyList())!!
        assertEquals(false, asked.auto)
    }

    @Test fun writtenAndIgnoredLeave() {
        assertNull(JagoMapper.proposal(txn("t1", "written" to "2026-12-20T18:00:00Z"), JagoConfig(), cats, emptyList()))
        assertNull(JagoMapper.proposal(txn("t1", "status" to "ignored"), JagoConfig(), cats, emptyList()))
    }

    private class FakeApi : JagoApi {
        var items = listOf<JagoTxn>()
        var down = false
        val calls = mutableListOf<String>()
        val sinces = mutableListOf<String?>()
        var verifier: String? = null
        override suspend fun token(code: String, verifier: String, deviceName: String): JagoSignedIn {
            this.verifier = verifier
            return JagoSignedIn("tok-$code", "u1", "owner@example.com")
        }
        override suspend fun unpair() { calls += "unpair" }
        override suspend fun setPush(endpoint: String?) { calls += "push:$endpoint" }
        override suspend fun queue(since: String?): JagoQueue { sinces += since; return JagoQueue("2026-12-21T01:00:00Z", items, emptyList()) }
        override suspend fun categorize(id: String, categoryId: String, version: Int) { if (down) throw java.io.IOException("down"); calls += "cat:$id:$categoryId:$version" }
        override suspend fun written(id: String, skipped: Boolean) { if (down) throw java.io.IOException("down"); calls += "written:$id:$skipped" }
        override suspend fun devices() = listOf(JagoDevice("0123456789abcdef", "Pixel", "2026-12-23T00:00:00Z", current = true))
        override suspend fun removeDevice(id: String) { calls += "remove:$id" }
    }

    private fun ctx(s: PluginStorage) = object : PluginContext {
        override val storage = s
        override suspend fun accounts() = emptyList<String>()
    }

    /** The browser round trip as the app sees it: open the start page, and the redirect comes back with the same state. */
    private suspend fun signIn(plugin: JagoPlugin, s: PluginStorage, url: String = "https://jago.example.workers.dev/"): String {
        val start = plugin.startSignIn(s, url)
        val state = java.net.URLDecoder.decode(start.substringAfter("state="), "UTF-8")
        return plugin.finishSignIn(s, "code123", state, null, "Pixel")
    }

    @Test fun signInSyncAndRetryWrittenCalls() = runBlocking {
        val api = FakeApi()
        val plugin = JagoPlugin({ _, _ -> api }, now = { 1_000L })
        val s = MemoryPluginStorage()
        assertEquals("Not signed in to the Jago Worker yet", plugin.sync(ctx(s)).problem)
        assertEquals("owner@example.com", signIn(plugin, s))
        assertEquals("tok-code123", s.secret(JagoPlugin.TOKEN))
        assertEquals("https://jago.example.workers.dev", plugin.config(s).url)
        assertEquals("owner@example.com", plugin.config(s).email)

        api.items = listOf(txn("t1"), txn("t2", "written" to "2026-12-21T00:00:00Z"))
        val r = plugin.sync(ctx(s))
        assertEquals(listOf("t1"), r.proposals.map { it.id })
        assertEquals(listOf("t2"), r.resolved)
        plugin.sync(ctx(s))
        assertEquals(listOf(null, "2026-12-21T01:00:00Z"), api.sinces)  // full read first, then only changes

        // the network is down when the entry is written: the calls wait and go on the next sync
        api.down = true
        val p = r.proposals.single()
        plugin.onResolved(ctx(s), p, Choice("Food", "expenses:food", "c-food"), Resolution.Written)
        assertEquals(1, plugin.config(s).pending.size)
        api.down = false
        plugin.sync(ctx(s))
        assertEquals(listOf("cat:t1:c-food:1", "written:t1:false"), api.calls)
        assertTrue(plugin.config(s).pending.isEmpty())

        plugin.unpair(s)
        assertNull(s.secret(JagoPlugin.TOKEN))
        assertNull(plugin.config(s).email)
    }

    @Test fun pkceMatchesRfc7636() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", JagoSignIn.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val v = JagoSignIn.newVerifier()
        assertEquals(43, v.length)
        assertTrue(v.all { it.isLetterOrDigit() || it == '-' || it == '_' })
    }

    @Test fun signInSendsTheVerifierOfItsOwnChallenge() = runBlocking {
        val api = FakeApi()
        val plugin = JagoPlugin({ _, _ -> api })
        val s = MemoryPluginStorage()
        val start = plugin.startSignIn(s, "https://jago.example.workers.dev")
        assertTrue(start.startsWith("https://jago.example.workers.dev/auth/start?code_challenge="))
        assertTrue("code_challenge_method=S256" in start)
        val challenge = start.substringAfter("code_challenge=").substringBefore("&")
        val state = java.net.URLDecoder.decode(start.substringAfter("state="), "UTF-8")
        plugin.finishSignIn(s, "c1", state, null, "Pixel")
        assertEquals(challenge, JagoSignIn.challenge(api.verifier!!))
    }

    @Test fun signInRefusesAForeignStateAndIsOneUse() = runBlocking {
        val api = FakeApi()
        val plugin = JagoPlugin({ _, _ -> api })
        val s = MemoryPluginStorage()
        val start = plugin.startSignIn(s, "https://jago.example.workers.dev")
        val state = java.net.URLDecoder.decode(start.substringAfter("state="), "UTF-8")
        // a redirect this phone didn't start: refused, and the real one can't be used after it either
        assertTrue(runCatching { plugin.finishSignIn(s, "c1", "someone-elses-state", null, "Pixel") }.isFailure)
        assertTrue(runCatching { plugin.finishSignIn(s, "c1", state, null, "Pixel") }.isFailure)
        assertNull(s.secret(JagoPlugin.TOKEN))
        assertNull(api.verifier)
        // the Worker's error comes back in plain words
        val again = plugin.startSignIn(s, "https://jago.example.workers.dev")
        val st = java.net.URLDecoder.decode(again.substringAfter("state="), "UTF-8")
        val e = runCatching { plugin.finishSignIn(s, null, st, "not_allowed", "Pixel") }.exceptionOrNull()
        assertEquals("That Google account isn't allowed to use this Worker.", e?.message)
    }

    @Test fun onlyHttpsSignIn() {
        val e = runCatching { JagoPlugin().startSignIn(MemoryPluginStorage(), "http://jago.example") }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }

    @Test fun onlyHttpsWorkers() {
        val e = runCatching { HttpJagoApi("http://jago.example", null) }.exceptionOrNull()
        assertTrue(e is IllegalArgumentException)
    }
}
