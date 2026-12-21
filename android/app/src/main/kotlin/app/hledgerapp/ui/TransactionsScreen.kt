package app.hledgerapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hledgerapp.core.AccountType
import app.hledgerapp.core.SignMode
import app.hledgerapp.core.Status
import app.hledgerapp.core.Transaction
import app.hledgerapp.model.Accounts
import app.hledgerapp.model.Filters
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.Load
import app.hledgerapp.model.TransactionsModel
import app.hledgerapp.model.TxnKind
import app.hledgerapp.model.TxnView
import app.hledgerapp.model.valueOrLast
import kotlinx.coroutines.launch
import java.time.LocalDate

private const val PAGE = 50

@Composable
fun TransactionsScreen(app: LedgerApp, model: TransactionsModel, nav: Navigator) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val draft by model.draft.collectAsState()
    val query by model.query.collectAsState()
    val results by model.results.collectAsState()
    val queryError by model.queryError.collectAsState()
    val settings by app.settings.collectAsState()
    val accounts by app.accounts.collectAsState()
    val health by app.health.collectAsState()
    var sheet by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var shown by remember(query) { mutableIntStateOf(PAGE) }
    val today = LocalDate.now(ui.zone)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val journalError = (health as? Load.Ready)?.value?.error

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(s.transactions) {
            SyncBadge(app) { nav.tab(Route.Settings) }
            if (journalError == null) IconButton(onClick = { nav.push(Route.Add()) }) { Icon(Icons.Filled.Add, contentDescription = s.addTransaction) }
        }
        val inbox = LocalPlugins.current?.host?.items?.collectAsState()?.value?.size ?: 0
        if (inbox > 0) {
            Notice(s.inboxWaiting(inbox), tone = Tone.Plain, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                LinkButton(s.open) { nav.push(Route.Inbox) }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = draft, onValueChange = { model.draft.value = it },
                label = { Text(s.hledgerQuery) },
                placeholder = { Mono(s.queryPlaceholder) },
                textStyle = Ledger.monoStyle.copy(color = c.fg),
                singleLine = true,
                isError = queryError != null,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    Row {
                        IconButton(onClick = { model.submit() }) { Icon(Icons.Filled.Search, contentDescription = s.runQuery) }
                        IconButton(onClick = { sheet = true }) { Icon(Icons.Outlined.Tune, contentDescription = s.filters) }
                    }
                },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Search, autoCorrectEnabled = false),
                keyboardActions = KeyboardActions(onSearch = { model.submit() }),
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = c.s1, focusedContainerColor = c.s1),
                modifier = Modifier.fillMaxWidth(),
            )
            if (queryError != null) {
                Spacer(Modifier.size(8.dp))
                Notice(s.queryErrorTitle, s.queryErrorKeep, mono = queryError, tone = Tone.Error)
            }
            Spacer(Modifier.size(10.dp))
            ChipRow {
                settings.savedSearches.forEach { ss ->
                    Chip(ss.name, ss.query == query, { model.run(if (ss.query == query) "" else ss.query) })
                }
                if (query.isNotBlank() && queryError == null && settings.savedSearches.none { it.query == query }) {
                    TextButton(onClick = { naming = true }, modifier = Modifier.heightIn(min = 40.dp)) {
                        Icon(Icons.Outlined.BookmarkAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(s.saveSearch)
                    }
                }
            }
        }
        if (journalError != null) {
            Column(Modifier.padding(16.dp)) { JournalErrorNotice(journalError, s, { scope.launch { app.refresh(force = true) } }, ui::copy) }
        }
        val list = results.valueOrLast()
        when {
            list == null && results is Load.Failed -> Column(Modifier.padding(16.dp)) {
                Notice(s.engineMissing, ErrorText((results as Load.Failed).error, s), actions = { SecondaryButton(s.retry) { model.run(query) } })
            }
            list == null -> Loading(s)
            list.isEmpty() -> {
                val suggestion = model.suggestion()
                EmptyState(s.noneMatch, if (suggestion != null) s.plainWordsHint else s.widenHint) {
                    ChipRow {
                        if (suggestion != null) Chip(suggestion, false, { model.run(suggestion) }, mono = true)
                        if (model.terms().isNotEmpty()) SecondaryButton(s.removeLastFilter) { model.dropLast() }
                    }
                }
            }
            else -> {
                Text(s.count(list.size), color = c.fg2, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp))
                val page = list.take(shown)
                val groups = page.groupBy { it.date }
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                    groups.forEach { (day, txns) ->
                        item(key = "h$day") {
                            Text(
                                Fmt.dayLabel(day, today, s), style = MaterialTheme.typography.labelLarge, color = c.fg2,
                                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                            )
                        }
                        items(txns, key = { "t${it.start?.file}:${it.start?.line}:${it.index}" }) { t ->
                            TxnLine(t, accounts, s) { nav.push(Route.Detail(t)) }
                        }
                    }
                    if (list.size > shown) item {
                        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) {
                            SecondaryButton(s.showMore) { shown += PAGE }
                        }
                    }
                }
            }
        }
    }

    if (sheet) FilterSheet(app, onDismiss = { sheet = false }) { q -> sheet = false; model.run(q) }
    if (naming) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(s.saveSearch) },
            text = {
                Column {
                    Mono(query)
                    Spacer(Modifier.size(8.dp))
                    OutlinedTextField(name, { name = it }, label = { Text(s.saveSearchName) }, singleLine = true)
                }
            },
            confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { model.saveSearch(name.trim()); naming = false }) { Text(s.save) } },
            dismissButton = { TextButton(onClick = { naming = false }) { Text(s.cancel) } },
        )
    }
}

@Composable
fun TxnLine(t: Transaction, accounts: List<app.hledgerapp.core.AccountInfo>, s: Strings, onClick: () -> Unit) {
    val c = Ledger.colors
    val sum = TxnView.summarize(t, accounts)
    val lead = sum.lead?.account?.let(Accounts::short) ?: ""
    val other = sum.other?.account?.let(Accounts::short) ?: ""
    val line = when (sum.kind) {
        TxnKind.Spending -> if (other.isEmpty()) lead else s.from(lead, other)
        TxnKind.Income -> if (lead.isEmpty()) other else s.into(other, lead)
        TxnKind.Transfer -> if (other.isEmpty()) lead else s.to(other, lead)
    }
    val (amount, color) = when (sum.kind) {
        TxnKind.Income -> Fmt.amount(sum.amount, SignMode.Always) to c.ok
        TxnKind.Transfer -> Fmt.amount(sum.amount, SignMode.None) to c.fg2
        TxnKind.Spending -> Fmt.amount(sum.amount, SignMode.None) to c.fg
    }
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusMark(t.status, s)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(t.payee.ifBlank { t.description }, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(line, color = c.fg2, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text(amount, style = Ledger.numberStyle, color = color)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FilterSheet(app: LedgerApp, onDismiss: () -> Unit, onApply: (String) -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    val accounts by app.accounts.collectAsState()
    val recent by app.recent.collectAsState()
    var f by remember { mutableStateOf(Filters()) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Account chips: the top-level groups people filter by most, from the journal itself.
    val acctChips = remember(accounts, recent) {
        val used = recent.flatMap { t -> t.postings.map { it.account } }
            .filter { a -> Accounts.typeOf(a, accounts) in setOf(AccountType.Expense, AccountType.Asset, AccountType.Liability) }
            .map { a -> a.split(':').let { p -> p.drop(1).firstOrNull() ?: p[0] } }
        used.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(6).map { it.key }
    }
    val tagChips = remember(recent) { recent.flatMap { t -> t.tags.map { it.first } }.distinct().take(4) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = c.s1) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.filters, style = MaterialTheme.typography.titleLarge)
            Text(s.filtersHint, color = c.fg2, style = MaterialTheme.typography.bodyMedium)
            SectionLabel(s.period)
            ChipRow {
                listOf("thismonth" to s.thisMonth, "lastmonth" to s.lastMonth, "lastweek" to s.lastWeek, "thisyear" to s.thisYear).forEach { (v, l) ->
                    Chip(l, f.period == v, { f = f.copy(period = if (f.period == v) "" else v) })
                }
            }
            if (acctChips.isNotEmpty()) {
                SectionLabel(s.account)
                ChipRow { acctChips.forEach { a -> Chip(Accounts.label(a), f.account == a, { f = f.copy(account = if (f.account == a) "" else a) }) } }
            }
            SectionLabel(s.status)
            ChipRow {
                listOf(Status.Cleared to s.cleared, Status.Pending to s.pending, Status.Unmarked to s.unmarked).forEach { (st, l) ->
                    Chip(l, f.status == st, { f = f.copy(status = if (f.status == st) null else st) })
                }
            }
            if (tagChips.isNotEmpty()) {
                SectionLabel(s.tag)
                ChipRow { tagChips.forEach { t -> Chip(t, f.tag == t, { f = f.copy(tag = if (f.tag == t) "" else t) }, mono = true) } }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(f.description, { f = f.copy(description = it) }, label = { Text(s.descriptionHas) }, singleLine = true,
                    placeholder = { Text("kopi") }, modifier = Modifier.weight(1f))
                OutlinedTextField(f.amountAtLeast, { v -> f = f.copy(amountAtLeast = v.filter { it.isDigit() }) }, label = { Text(s.amountAtLeast) },
                    singleLine = true, placeholder = { Text("100000") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f))
            }
            HorizontalDivider(color = c.outline)
            Mono(f.query().ifBlank { s.noFilters }, color = if (f.query().isBlank()) c.fg2 else c.fg)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                LinkButton(s.clearAll) { f = Filters() }
                Spacer(Modifier.weight(1f))
                PrimaryButton(s.showResults, onClick = { onApply(f.query()) })
            }
        }
    }
}
