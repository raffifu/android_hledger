package app.hledgerapp.model

import app.hledgerapp.core.AppendResult
import app.hledgerapp.core.LedgerError
import app.hledgerapp.core.Period
import app.hledgerapp.core.QueryBuilder
import app.hledgerapp.core.QueryGuard
import app.hledgerapp.core.Recap
import app.hledgerapp.core.RegisterRow
import app.hledgerapp.core.Status
import app.hledgerapp.core.Transaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate

class AccountsModel(private val app: LedgerApp, private val scope: CoroutineScope) {
    private val _period = MutableStateFlow(app.settings.value.defaultPeriod.period())
    val period: StateFlow<Period> = _period.asStateFlow()
    private val _recap = MutableStateFlow<Load<Recap>>(Load.Idle)
    val recap: StateFlow<Load<Recap>> = _recap.asStateFlow()
    private val _expanded = MutableStateFlow<Set<String>?>(null)
    val expanded: StateFlow<Set<String>?> = _expanded.asStateFlow()
    private var job: Job? = null

    init {
        // Every refresh bumps the revision, so this is the one place a reload starts (0: nothing read yet).
        scope.launch { app.revision.filter { it > 0 }.collect { load() } }
    }

    fun setPeriod(p: Period) { _period.value = p; load() }

    fun toggle(key: String) = _expanded.update { cur ->
        val base = cur ?: defaultKeys()
        if (key in base) base - key else base + key
    }

    fun rows(): List<TreeRow> {
        val r = recap.value.valueOrLast() ?: return emptyList()
        val heads = AccountTree.sections(r)
        return AccountTree.flatten(heads, expanded.value ?: AccountTree.defaultExpanded(heads))
    }

    private fun defaultKeys(): Set<String> =
        recap.value.valueOrLast()?.let { AccountTree.defaultExpanded(AccountTree.sections(it)) } ?: emptySet()

    fun load() {
        job?.cancel()
        job = scope.launch {
            val last = recap.value.let { it as? Load.Ready ?: (it as? Load.Failed)?.last }
            if (last == null) _recap.value = Load.Loading
            // A cancelled load must not write: runCatching turns the cancellation into a Failed that could land after the newer load's result.
            val r = runCatching { app.engine().recap(period.value) }
            ensureActive()
            _recap.value = r.fold({ Load.Ready(it) }, { Load.Failed(it, last) })
        }
    }
}

const val SEARCH_DELAY_MS = 400L

class TransactionsModel(private val app: LedgerApp, private val scope: CoroutineScope, initial: String = "") {
    /** What's in the search box. */
    val draft = MutableStateFlow(initial)
    /** The last query rledger accepted; the list shows its results. */
    private val _query = MutableStateFlow(initial)
    val query: StateFlow<String> = _query.asStateFlow()
    private val _results = MutableStateFlow<Load<List<Transaction>>>(Load.Idle)
    val results: StateFlow<Load<List<Transaction>>> = _results.asStateFlow()
    /** rledger's message for the last query it couldn't read. */
    private val _queryError = MutableStateFlow<String?>(null)
    val queryError: StateFlow<String?> = _queryError.asStateFlow()
    private var job: Job? = null

    init {
        scope.launch { app.revision.filter { it > 0 }.collect { run(query.value, keepDraft = true) } }
        // Search as you type: collectLatest drops a pending run when the next keystroke arrives.
        scope.launch {
            draft.drop(1).collectLatest { q ->
                delay(SEARCH_DELAY_MS)
                if (q != query.value) run(q, keepDraft = true)
            }
        }
    }

    fun submit() = run(draft.value)

    fun run(q: String, keepDraft: Boolean = false) {
        if (!keepDraft) draft.value = q
        job?.cancel()
        job = scope.launch {
            val last = results.value.let { it as? Load.Ready ?: (it as? Load.Failed)?.last }
            if (last == null) _results.value = Load.Loading
            try {
                val txns = app.engine().transactions(q)
                _query.value = q
                _queryError.value = null
                _results.value = Load.Ready(txns)
            } catch (e: LedgerError.QueryInvalid) {
                // Keep the results of the last query that worked.
                _queryError.value = e.message
                if (last == null) _results.value = Load.Ready(emptyList())
            } catch (e: Exception) {
                _results.value = Load.Failed(e, last)
            }
        }
    }

    fun terms(): List<String> = (QueryGuard.split(query.value) as? QueryGuard.Result.Ok)?.terms ?: emptyList()

    fun dropLast() = run(QueryGuard.join(terms().dropLast(1)))

    fun saveSearch(name: String) = app.updateSettings { s ->
        if (s.savedSearches.any { it.query == query.value }) s
        else s.copy(savedSearches = s.savedSearches + SavedSearch(name, query.value))
    }

    fun removeSearch(q: String) = app.updateSettings { s -> s.copy(savedSearches = s.savedSearches.filterNot { it.query == q }) }
}

/** The filter sheet: each choice is a query term, shown as text before it's applied. */
data class Filters(
    val period: String = "",
    val account: String = "",
    val status: Status? = null,
    val tag: String = "",
    val description: String = "",
    val amountAtLeast: String = "",
) {
    fun terms(): List<String> = listOfNotNull(
        period.takeIf { it.isNotBlank() }?.let { "date:$it" },
        account.takeIf { it.isNotBlank() }?.let { QueryBuilder.account(it) },
        status?.let { QueryBuilder.status(it) },
        tag.takeIf { it.isNotBlank() }?.let { QueryBuilder.tag(it) },
        QueryBuilder.description(description),
        QueryBuilder.amountAtLeast(amountAtLeast),
    )

    fun query(): String = QueryGuard.join(terms())
}

class RegisterModel(private val app: LedgerApp, private val scope: CoroutineScope, val account: String) {
    val search = MutableStateFlow("")
    private val _rows = MutableStateFlow<Load<List<RegisterRow>>>(Load.Idle)
    val rows: StateFlow<Load<List<RegisterRow>>> = _rows.asStateFlow()
    private var job: Job? = null

    init {
        scope.launch {
            search.drop(1).collectLatest {
                delay(SEARCH_DELAY_MS)
                load()
            }
        }
    }

    fun load() {
        job?.cancel()
        job = scope.launch {
            val last = rows.value as? Load.Ready
            if (last == null) _rows.value = Load.Loading
            // A cancelled load must not write: runCatching turns the cancellation into a Failed that could land after the newer load's result.
            val r = runCatching { app.engine().register(account, search.value.trim()) }
            ensureActive()
            _rows.value = r.fold({ Load.Ready(it) }, { Load.Failed(it, last) })
        }
    }
}

sealed interface AddPhase {
    data object Editing : AddPhase
    data object Checking : AddPhase
    data class Done(val outcome: AddOutcome.Saved, val amountLine: String) : AddPhase
}

/** Why the form didn't save, sorted for the message under the Save button. */
sealed interface AddError {
    data class Form(val problems: List<app.hledgerapp.core.DraftProblem>) : AddError
    data class Ledger(val message: String) : AddError
    data class JournalBroken(val message: String) : AddError
    data class Other(val message: String) : AddError
}

class AddModel(private val app: LedgerApp, private val scope: CoroutineScope, start: AddForm = AddForm()) {
    val form = MutableStateFlow(start)
    private val _phase = MutableStateFlow<AddPhase>(AddPhase.Editing)
    val phase: StateFlow<AddPhase> = _phase.asStateFlow()
    private val _error = MutableStateFlow<AddError?>(null)
    val error: StateFlow<AddError?> = _error.asStateFlow()

    fun today(): LocalDate = LocalDate.now(app.platform.zone)

    fun edit(f: (AddForm) -> AddForm) { form.update(f); _error.value = null }

    /** Starts a form with the kind's most used accounts picked. */
    fun withDefaults(kind: TxnKind): AddForm {
        val known = app.accounts.value
        val recent = app.recent.value
        val cat = AddChoices.ranked(recent, known, AddChoices.categoryTypes(kind)).firstOrNull()?.account ?: ""
        val acc = AddChoices.ranked(recent, known, AddChoices.moneyTypes).firstOrNull { it.account != cat }?.account ?: ""
        return form.value.copy(kind = kind, category = cat, account = acc, otherOpen = false, split = false)
    }

    fun save() {
        if (phase.value != AddPhase.Editing) return
        val f = form.value
        val (main, style) = app.defaultCommodity()
        val commodity = f.commodity(main)
        val problems = f.problems(today(), commodity, style)
        if (problems.isNotEmpty()) { _error.value = AddError.Form(problems); return }
        _phase.value = AddPhase.Checking
        _error.value = null
        scope.launch {
            val draft = f.draft(today(), commodity, style)
            val out = runCatching { app.add(draft) }.getOrElse { AddOutcome.NotSaved(AppendResult.NotWritable(it.message ?: "error")) }
            when (out) {
                is AddOutcome.Saved -> _phase.value = AddPhase.Done(out, f.amount)
                is AddOutcome.NotSaved -> {
                    _phase.value = AddPhase.Editing
                    _error.value = when (val r = out.result) {
                        is AppendResult.Rejected -> AddError.Ledger(r.error.message ?: "")
                        is AppendResult.JournalBroken -> AddError.JournalBroken(r.error.message ?: "")
                        is AppendResult.Incomplete -> AddError.Form(r.problems)
                        is AppendResult.NotWritable -> AddError.Other(r.message)
                        AppendResult.ChangedMeanwhile -> AddError.Other("changed")
                        is AppendResult.Saved -> null
                    }
                }
            }
        }
    }

    fun again() {
        form.value = withDefaults(form.value.kind).copy(amount = "", description = "", note = "", status = Status.Unmarked,
            date = DateChoice.Today, moreOpen = false, lines = emptyList())
        _phase.value = AddPhase.Editing
        _error.value = null
    }
}
