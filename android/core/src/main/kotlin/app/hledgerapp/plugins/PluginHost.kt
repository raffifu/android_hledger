package app.hledgerapp.plugins

import app.hledgerapp.core.AppendResult
import app.hledgerapp.core.Transaction
import app.hledgerapp.model.AddForm
import app.hledgerapp.model.AddOutcome
import app.hledgerapp.model.DateChoice
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.PLUGIN_COMMODITY
import app.hledgerapp.model.Load
import app.hledgerapp.model.TxnKind
import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.Doubles
import app.hledgerapp.plugin.Flow
import app.hledgerapp.plugin.InboxItem
import app.hledgerapp.plugin.InboxStore
import app.hledgerapp.plugin.ItemState
import app.hledgerapp.plugin.JournalEntry
import app.hledgerapp.plugin.Plugin
import app.hledgerapp.plugin.PluginContext
import app.hledgerapp.plugin.PluginStorage
import app.hledgerapp.plugin.Proposal
import app.hledgerapp.plugin.Resolution
import app.hledgerapp.plugin.SyncResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate

/** What became of a pick, for the notification and the inbox. */
sealed interface PickOutcome {
    data class Saved(val proposal: Proposal, val pushed: Boolean) : PickOutcome
    data class NotSaved(val proposal: Proposal, val message: String) : PickOutcome
    /** The proposal is gone: written or handled meanwhile, or the plugin is off. */
    data object Gone : PickOutcome
    /** It still needs an account: open it in the Add screen. */
    data object NeedsAccount : PickOutcome
}

/**
 * Runs the plugins and owns the inbox. Only this class turns a proposal into journal text, and it does so through
 * [LedgerApp.add], so every plugin entry gets the strict check, the backup and the git push.
 *
 * The journal is the record: a proposal whose id already sits in the journal as `<plugin>: "<id>"` metadata is written, whatever
 * the inbox or the plugin's server says.
 */
class PluginHost(
    private val app: LedgerApp,
    private val store: InboxStore,
    val plugins: List<Plugin>,
    private val storageFor: (String) -> PluginStorage,
) {
    private val lock = Mutex()
    private val _items = MutableStateFlow(store.all())
    /** Everything waiting, from every plugin that is switched on. */
    val items: StateFlow<List<InboxItem>> = _items.asStateFlow()

    private val _problems = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Each plugin's last sync problem, in plain words. */
    val problems: StateFlow<Map<String, String>> = _problems.asStateFlow()

    fun plugin(id: String): Plugin? = plugins.firstOrNull { it.id == id }
    fun enabled(): List<Plugin> = plugins.filter { it.id in app.settings.value.plugins }
    fun isEnabled(id: String) = id in app.settings.value.plugins

    fun setEnabled(id: String, on: Boolean) {
        app.updateSettings { it.copy(plugins = if (on) it.plugins + id else it.plugins - id) }
        publish()
    }

    fun context(p: Plugin): PluginContext = object : PluginContext {
        override val storage: PluginStorage = storageFor(p.id)
        override suspend fun accounts(): List<String> =
            app.accounts.value.map { it.name }.ifEmpty { runCatching { app.engine().accounts().map { it.name } }.getOrDefault(emptyList()) }
    }

    private fun publish() {
        val on = app.settings.value.plugins
        _items.value = store.all().filter { it.proposal.pluginId in on }.sortedBy { it.proposal.date }
    }

    /** The journal is read before anything is written, so a background job right after start-up has accounts and amounts. */
    private suspend fun ensureLoaded() {
        if (app.health.value is Load.Idle || app.recent.value.isEmpty()) app.refresh(pull = false)
    }

    private fun journalBroken(): Boolean = app.health.value.let { it is Load.Ready && it.value.error != null }

    suspend fun syncAll() {
        for (p in enabled()) sync(p)
    }

    suspend fun sync(p: Plugin) = lock.withLock {
        if (!app.settings.value.configured || !isEnabled(p.id)) return@withLock
        ensureLoaded()
        val ctx = context(p)
        val result = runCatching { p.sync(ctx) }.getOrElse { e -> SyncResult(problem = e.message ?: e.javaClass.simpleName) }
        val problem = result.problem
        _problems.value = _problems.value.toMutableMap().apply { if (problem == null) remove(p.id) else put(p.id, problem) }

        val written = writtenEntries(p.id)
        val writtenIds = Doubles.written(p.id, written)
        store.update { list -> list.filterNot { it.proposal.pluginId == p.id && it.proposal.id in result.resolved } }
        val now = System.currentTimeMillis()
        for (prop in result.proposals) {
            if (prop.pluginId != p.id) continue
            if (prop.id in writtenIds) {
                // Written earlier (from the inbox or by hand) but the plugin's server didn't hear: tell it again.
                runCatching { p.onResolved(ctx, prop, choiceFrom(prop, written), Resolution.Written) }
                store.remove(prop.key)
                continue
            }
            val old = store.get(prop.key)
            val state = if (old?.state == ItemState.LooksAdded && !old.addAnyway) ItemState.LooksAdded else ItemState.Waiting
            store.upsert(InboxItem(prop, state, if (state == ItemState.LooksAdded) old?.message else null, old?.addAnyway ?: false, old?.addedAt ?: now))
        }
        // Items the plugin didn't send again this time still follow today's settings.
        refreshLocked(p)
        reconcileLocked(p, written)
        checkDoublesLocked(p)
        autoSaveLocked(p)
        publish()
    }

    /** After a plugin's settings changed (an account map, a pocket name): build every waiting item again from them. */
    suspend fun refresh() = lock.withLock {
        for (p in enabled()) refreshLocked(p)
        publish()
    }

    /** The proposal as the plugin would build it now; the stored one when the plugin can't. */
    private suspend fun fresh(p: Plugin, ctx: PluginContext, prop: Proposal): Proposal =
        runCatching { p.refresh(ctx, prop) }.getOrNull()?.takeIf { it.pluginId == prop.pluginId && it.id == prop.id } ?: prop

    private suspend fun refreshLocked(p: Plugin) {
        val ctx = context(p)
        val changed = store.all().filter { it.proposal.pluginId == p.id }
            .mapNotNull { item -> fresh(p, ctx, item.proposal).takeIf { it != item.proposal }?.let { item.copy(proposal = it) } }
            .associateBy { it.proposal.key }
        if (changed.isNotEmpty()) store.update { list -> list.map { changed[it.proposal.key] ?: it } }
    }

    /** After an entry was saved by hand (for example a proposal opened in the Add screen): clear what is now in the journal. */
    suspend fun reconcile() = lock.withLock {
        for (p in enabled()) reconcileLocked(p, writtenEntries(p.id))
        publish()
    }

    private suspend fun reconcileLocked(p: Plugin, written: List<JournalEntry>) {
        val ids = Doubles.written(p.id, written)
        val done = store.all().filter { it.proposal.pluginId == p.id && it.proposal.id in ids }
        for (item in done) {
            runCatching { p.onResolved(context(p), item.proposal, choiceFrom(item.proposal, written), Resolution.Written) }
            store.remove(item.proposal.key)
        }
    }

    private suspend fun checkDoublesLocked(p: Plugin) {
        val mine = store.all().filter { it.proposal.pluginId == p.id && it.state == ItemState.Waiting && !it.addAnyway }
        if (mine.isEmpty()) return
        val days = mine.mapNotNull { runCatching { LocalDate.parse(it.proposal.date) }.getOrNull() }
        if (days.isEmpty()) return
        val entries = runCatching {
            app.engine().transactions("date:${days.minBy { it.toEpochDay() }.minusDays(1)}..${days.maxBy { it.toEpochDay() }.plusDays(2)}").map { entry(it) }
        }.getOrDefault(emptyList())
        for (item in mine) {
            val similar = Doubles.similar(item.proposal, entries) ?: continue
            store.upsert(item.copy(state = ItemState.LooksAdded, message = "${similar.date} ${similar.description}".trim()))
        }
    }

    private suspend fun autoSaveLocked(p: Plugin) {
        if (journalBroken()) return
        val ready = store.all().filter { it.proposal.pluginId == p.id && it.proposal.auto && it.proposal.target != null && it.state != ItemState.LooksAdded }
        for (item in ready) saveLocked(p, item, null)
    }

    /** A button on the notification or the inbox. [choice] null means the proposal's own target (Add anyway). */
    suspend fun pick(key: String, choice: Choice?): PickOutcome = lock.withLock {
        val item = store.get(key) ?: return@withLock PickOutcome.Gone
        val p = plugin(item.proposal.pluginId)?.takeIf { isEnabled(it.id) } ?: return@withLock PickOutcome.Gone
        ensureLoaded()
        if (Doubles.written(p.id, writtenEntries(p.id)).contains(item.proposal.id)) {
            reconcileLocked(p, writtenEntries(p.id))
            publish()
            return@withLock PickOutcome.Gone
        }
        // Saved as today's settings map it, not as they were when it came in. A button from an older notification
        // keeps its category but takes that category's account as it is now.
        val now = fresh(p, context(p), item.proposal)
        if (now != item.proposal) store.upsert(item.copy(proposal = now))
        val picked = choice?.let { c -> c.key?.let { k -> now.choices.firstOrNull { it.key == k } } ?: c }
        val out = saveLocked(p, item.copy(proposal = now, addAnyway = true), picked)
        publish()
        out
    }

    /** Skip: the entry is already in the journal (typed by hand), so the plugin can stop offering it. */
    suspend fun skip(key: String) = lock.withLock {
        val item = store.get(key) ?: return@withLock
        val p = plugin(item.proposal.pluginId)
        store.remove(key)
        if (p != null) runCatching { p.onResolved(context(p), item.proposal, null, Resolution.AlreadyInJournal) }
        publish()
    }

    /** Add anyway on a "looks already added" item: it waits for a pick again, or saves now when its account is known. */
    suspend fun addAnyway(key: String): PickOutcome {
        val item = store.get(key) ?: return PickOutcome.Gone
        if (item.proposal.target == null) {
            lock.withLock { store.upsert(item.copy(state = ItemState.Waiting, message = null, addAnyway = true)); publish() }
            return PickOutcome.NeedsAccount
        }
        return pick(key, null)
    }

    private suspend fun saveLocked(p: Plugin, item: InboxItem, choice: Choice?): PickOutcome {
        val prop = item.proposal
        val account = choice?.account ?: prop.target ?: return PickOutcome.NeedsAccount
        val (_, style) = app.defaultCommodity()
        val draft = form(prop, account).draft(LocalDate.now(app.platform.zone), PLUGIN_COMMODITY, style)
        return when (val out = app.add(draft)) {
            is AddOutcome.Saved -> {
                store.remove(prop.key)
                runCatching { p.onResolved(context(p), prop, choice ?: prop.choices.firstOrNull { it.account == account }, Resolution.Written) }
                PickOutcome.Saved(prop, out.pushed)
            }
            is AddOutcome.NotSaved -> {
                val msg = describe(out.result)
                store.upsert(item.copy(state = ItemState.Failed, message = msg))
                PickOutcome.NotSaved(prop, msg)
            }
        }
    }

    /** The Add screen's form for a proposal, for Other and Edit. The metadata rides in the form, so a save there is recognised. */
    fun form(key: String): AddForm? = store.get(key)?.proposal?.let { form(it, it.target) }

    private suspend fun writtenEntries(tag: String): List<JournalEntry> =
        runCatching { app.engine().withMeta(tag).map { entry(it) } }.getOrDefault(emptyList())

    /** Which of the proposal's buttons the written entry booked to, so the plugin's server can learn from it. */
    private fun choiceFrom(p: Proposal, written: List<JournalEntry>): Choice? {
        val e = written.firstOrNull { w -> w.tags.any { it.first == p.pluginId && it.second.trim() == p.id } } ?: return null
        return p.choices.firstOrNull { c -> e.postings.any { it.first.equals(c.account, ignoreCase = true) } }
    }

    companion object {
        fun form(p: Proposal, account: String?): AddForm {
            val date = runCatching { LocalDate.parse(p.date) }.getOrNull()
            return AddForm(
                kind = when (p.flow) {
                    Flow.Spending -> TxnKind.Spending
                    Flow.Income -> TxnKind.Income
                    Flow.Transfer -> TxnKind.Transfer
                },
                amount = p.amount.toString(),
                category = account ?: "",
                account = p.account,
                description = p.payee,
                date = if (date == null) DateChoice.Today else DateChoice.Pick,
                customDate = date,
                note = "",
                meta = p.meta(),
                moreOpen = p.askNote,
            )
        }

        fun entry(t: Transaction): JournalEntry = JournalEntry(
            date = t.date.toString(),
            description = t.description,
            postings = t.postings.map { ps ->
                ps.account to ps.amounts.singleOrNull()?.quantity?.let { q -> runCatching { q.setScale(0, java.math.RoundingMode.UNNECESSARY).longValueExact() }.getOrNull() }
            },
            tags = t.tags,
        )

        fun describe(r: AppendResult): String = when (r) {
            is AppendResult.Rejected -> r.error.message ?: "rledger refused the entry"
            is AppendResult.JournalBroken -> "The journal has an error from another edit, so adding is paused:\n" + (r.error.message ?: "")
            is AppendResult.Incomplete -> "The entry is incomplete: " + r.problems.joinToString { it.name }
            is AppendResult.NotWritable -> r.message
            AppendResult.ChangedMeanwhile -> "The journal changed while saving. Try again."
            is AppendResult.Saved -> ""
        }
    }
}
