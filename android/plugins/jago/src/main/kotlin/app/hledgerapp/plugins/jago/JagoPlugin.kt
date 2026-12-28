package app.hledgerapp.plugins.jago

import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.Plugin
import app.hledgerapp.plugin.PluginContext
import app.hledgerapp.plugin.PluginStorage
import app.hledgerapp.plugin.Proposal
import app.hledgerapp.plugin.Resolution
import app.hledgerapp.plugin.SyncResult
import kotlinx.serialization.json.Json

/**
 * Bank Jago transactions from the Jago Worker. The Worker reads and parses the mails; this plugin pulls its queue,
 * offers each spend for a category, and tells the Worker once the core has written the entry.
 */
class JagoPlugin(
    private val api: (url: String, token: String?) -> JagoApi = { url, token -> HttpJagoApi(url, token) },
    private val now: () -> Long = System::currentTimeMillis,
) : Plugin {
    override val id = ID
    override val name = "Jago"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun config(s: PluginStorage): JagoConfig =
        s.get("config")?.let { runCatching { json.decodeFromString(JagoConfig.serializer(), it) }.getOrNull() } ?: JagoConfig()

    fun saveConfig(s: PluginStorage, c: JagoConfig) = s.put("config", json.encodeToString(JagoConfig.serializer(), c))

    fun update(s: PluginStorage, f: (JagoConfig) -> JagoConfig) = synchronized(this) { saveConfig(s, f(config(s))) }

    fun paired(s: PluginStorage) = s.secret(TOKEN) != null && config(s).url.isNotBlank()

    private fun client(s: PluginStorage): JagoApi? {
        val token = s.secret(TOKEN) ?: return null
        val url = config(s).url.ifBlank { return null }
        return api(url, token)
    }

    /**
     * Starts a browser sign-in: keeps a fresh PKCE verifier and state (encrypted, like the token) and returns the
     * Worker page to open in a Custom Tab. The browser comes back through [finishSignIn].
     */
    fun startSignIn(s: PluginStorage, url: String): String {
        val verifier = JagoSignIn.newVerifier()
        val state = JagoSignIn.newState()
        val start = JagoSignIn.startUrl(url, JagoSignIn.challenge(verifier), state)
        s.putSecret(VERIFIER, verifier)
        s.putSecret(STATE, state)
        update(s) { it.copy(url = url.trim().trimEnd('/')) }
        return start
    }

    /**
     * The browser came back with `code` and `state` (or `error`). Checks the state is the one this phone saved,
     * trades the code and verifier for this phone's token, and stores the token encrypted. Returns the email.
     */
    suspend fun finishSignIn(s: PluginStorage, code: String?, state: String?, error: String?, deviceName: String): String {
        val saved = s.secret(STATE)
        val verifier = s.secret(VERIFIER)
        // One use only, whatever happens next.
        s.putSecret(STATE, null)
        s.putSecret(VERIFIER, null)
        if (!JagoSignIn.sameState(saved, state) || verifier == null) throw IllegalStateException("This sign-in wasn't started on this phone. Start it again.")
        if (error != null) throw IllegalStateException(JagoSignIn.describeError(error))
        if (code.isNullOrBlank()) throw IllegalStateException(JagoSignIn.describeError("google"))
        val url = config(s).url.ifBlank { throw IllegalStateException("Enter the Worker's address first.") }
        val r = api(url, null).token(code, verifier, deviceName)
        s.putSecret(TOKEN, r.token)
        // Another account means another ledger: read its queue from the start.
        update(s) { it.copy(email = r.email, role = null, since = null, lastFullSync = 0, pending = emptyList()) }
        return r.email ?: ""
    }

    suspend fun unpair(s: PluginStorage) {
        runCatching { client(s)?.unpair() }
        s.putSecret(TOKEN, null)
        update(s) { it.copy(role = null, email = null, since = null, pushEndpoint = null, pending = emptyList()) }
    }

    /** This person's signed-in phones. */
    suspend fun devices(s: PluginStorage): List<JagoDevice> = (client(s) ?: throw IllegalStateException("Sign in first")).devices()

    suspend fun removeDevice(s: PluginStorage, id: String) { (client(s) ?: throw IllegalStateException("Sign in first")).removeDevice(id) }

    /** The UnifiedPush endpoint the ntfy app gave, or null to stop wake-ups. */
    suspend fun setPushEndpoint(s: PluginStorage, endpoint: String?) {
        client(s)?.setPush(endpoint)
        update(s) { it.copy(pushEndpoint = endpoint) }
    }

    override suspend fun sync(ctx: PluginContext): SyncResult {
        val s = ctx.storage
        val api = client(s) ?: return SyncResult(problem = "Not signed in to the Jago Worker yet")
        var cfg = config(s)
        // Calls that failed last time go first, so a written entry stops being offered.
        val stillPending = cfg.pending.filterNot { p -> runCatching { send(api, p) }.isSuccess }
        // A full read once a day catches anything a since-read could miss; otherwise only what changed.
        // Also once after an update, so items that came in before then get their transaction to be mapped again from.
        val full = cfg.since == null || !cfg.inboxSources || now() - cfg.lastFullSync > DAY_MS
        val q = try {
            api.queue(if (full) null else cfg.since)
        } catch (e: Exception) {
            update(s) { it.copy(pending = stillPending) }
            return SyncResult(problem = (e as? JagoHttpError)?.let { if (it.status == 401) "This phone isn't signed in any more. Sign in again." else it.message } ?: "Couldn't reach the Jago Worker")
        }
        val accounts = ctx.accounts()
        // Learn pocket number -> printed name first, so a bare-number QRIS mail in the same batch finds its pocket.
        val seen = JagoMapper.learnPocketNames(q.items, cfg)
        val mapCfg = cfg.copy(seenPocketNames = seen)
        val proposals = ArrayList<Proposal>()
        val resolved = ArrayList<String>()
        for (t in q.items) {
            val p = JagoMapper.proposal(t, mapCfg, q.categories, accounts)
            if (p == null) resolved += t.id else proposals += p
        }
        cfg = config(s)
        val learnt = cfg.copy(seenPocketNames = cfg.seenPocketNames + seen)
        saveConfig(s, learnt.copy(
            since = q.now,
            lastSync = now(),
            lastFullSync = if (full) now() else cfg.lastFullSync,
            knownCategories = q.categories,
            knownPockets = (cfg.knownPockets + q.items.map { JagoMapper.pocketName(it, learnt) }).distinct().sorted(),
            knownPocketNumbers = (cfg.knownPocketNumbers + q.items.mapNotNull { it.sourceAccount?.takeIf(String::isNotBlank) }).distinct().sorted(),
            knownFixed = (cfg.knownFixed + q.items.mapNotNull { it.fixedAccount } + q.items.filter { it.direction == "in" && it.fixedAccount == null }.map { "income:transfers" }).distinct().sorted(),
            pending = stillPending,
            inboxSources = cfg.inboxSources || full,
        ))
        return SyncResult(proposals, resolved)
    }

    /**
     * A waiting item, mapped again from today's pocket names, account map, categories and fixed accounts, so a mapping
     * changed after the item came in is the one it shows and saves with. No network call.
     */
    override suspend fun refresh(ctx: PluginContext, proposal: Proposal): Proposal {
        val t = JagoMapper.decodeSource(proposal.source) ?: return proposal
        val cfg = config(ctx.storage)
        return JagoMapper.proposal(t, cfg, cfg.knownCategories, ctx.accounts()) ?: proposal
    }

    override suspend fun onResolved(ctx: PluginContext, proposal: Proposal, choice: Choice?, resolution: Resolution) {
        val s = ctx.storage
        val api = client(s) ?: return
        // A pick on this phone teaches the Worker's rules and shows on this person's other phones.
        val categoryId = if (resolution == Resolution.Written && proposal.target == null) choice?.key else null
        val p = PendingWritten(proposal.id, resolution == Resolution.AlreadyInJournal, categoryId, proposal.revision)
        if (runCatching { send(api, p) }.isFailure) update(s) { c -> c.copy(pending = c.pending.filterNot { it.id == p.id } + p) }
    }

    private suspend fun send(api: JagoApi, p: PendingWritten) {
        if (p.categoryId != null) {
            try {
                api.categorize(p.id, p.categoryId, p.version)
            } catch (e: JagoHttpError) {
                // 409: someone else picked first, or it's written already. The journal has the entry either way.
                if (e.status != 409 && e.status != 404) throw e
            }
        }
        try {
            api.written(p.id, p.skipped)
        } catch (e: JagoHttpError) {
            if (e.status != 404) throw e
        }
    }

    companion object {
        const val ID = "jago"
        const val TOKEN = "token"
        private const val VERIFIER = "signin_verifier"
        private const val STATE = "signin_state"
        private const val DAY_MS = 24L * 3600 * 1000
    }
}
