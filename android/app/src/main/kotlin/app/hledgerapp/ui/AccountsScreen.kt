package app.hledgerapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.core.AccountType
import app.hledgerapp.core.LedgerError
import app.hledgerapp.core.Period
import app.hledgerapp.model.AccountsModel
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.Load
import app.hledgerapp.model.TreeRow
import app.hledgerapp.model.valueOrLast
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@Composable
fun SyncBadge(app: LedgerApp, onClick: () -> Unit) {
    val sync by app.sync.collectAsState()
    val s = Ledger.strings
    val zone = LocalUiPlatform.current.zone
    val text = when {
        sync.busy -> s.syncing
        sync.lastSync != null -> s.syncedAt(Fmt.time(sync.lastSync!!, zone, LocalDate.now(zone), s))
        else -> s.notSynced
    }
    TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 44.dp)) {
        Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(16.dp), tint = Ledger.colors.fg2)
        Spacer(Modifier.width(6.dp))
        Text(text, color = Ledger.colors.fg2, style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun ScreenHeader(title: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.weight(1f).semantics { heading() })
        trailing()
    }
}

/** The gear at the top right of each tab screen: Settings opens on top of the tab. */
@Composable
fun SettingsButton(nav: Navigator) {
    IconButton(onClick = { nav.push(Route.Settings) }) { Icon(Icons.Outlined.Settings, contentDescription = Ledger.strings.settings) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountsScreen(app: LedgerApp, model: AccountsModel, nav: Navigator) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val recap by model.recap.collectAsState()
    val period by model.period.collectAsState()
    model.expanded.collectAsState().value // re-read rows when the tree opens or closes
    val health by app.health.collectAsState()
    val sync by app.sync.collectAsState()
    val scope = rememberCoroutineScope()
    var pickCustom by remember { mutableStateOf(false) }
    val today = LocalDate.now(ui.zone)
    val journalError = (health as? Load.Ready)?.value?.error ?: ((recap as? Load.Failed)?.error as? LedgerError.JournalInvalid)
    val failed = recap as? Load.Failed
    val stale = failed?.last != null

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 96.dp)) {
            item {
                ScreenHeader(s.accounts) { SyncBadge(app) { nav.push(Route.Settings) }; SettingsButton(nav) }
            }
            if (journalError != null) item {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    JournalErrorNotice(journalError, s, onRetry = { scope.launch { app.refresh(force = true) } }, onCopy = ui::copy)
                }
            }
            if (sync.conflictCopies.isNotEmpty()) item {
                Box(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                    Notice(s.conflictTitle, s.conflictBody, mono = sync.conflictCopies.joinToString("\n"), tone = Tone.Warning)
                }
            }
            val r = recap.valueOrLast()
            when {
                r != null -> {
                    item {
                        NetWorthCard(r, stale, failed?.last?.at, ui)
                    }
                    item {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                            ChipRow {
                                Chip(s.thisMonth, period == Period.ThisMonth, { model.setPeriod(Period.ThisMonth) })
                                Chip(s.thisYear, period == Period.ThisYear, { model.setPeriod(Period.ThisYear) })
                                Chip(s.allTime, period == Period.AllTime, { model.setPeriod(Period.AllTime) })
                                Chip(s.custom, period is Period.Custom, { pickCustom = true })
                            }
                            Spacer(Modifier.size(8.dp))
                            Text(periodNote(period, today, s), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    items(model.rows(), key = { it.key }) { row ->
                        TreeLine(row, s, onToggle = { model.toggle(row.key) }, onOpen = { row.account?.let { nav.push(Route.Register(it)) } })
                    }
                    item {
                        val h = health.valueOrLast()
                        if (h != null) {
                            Text(
                                s.figuresFrom(h.version, h.files.firstOrNull()?.substringAfterLast('/') ?: "", (h.files.size - 1).coerceAtLeast(0)),
                                color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(20.dp),
                            )
                        }
                    }
                }
                recap is Load.Loading || recap is Load.Idle -> item { Loading(s) }
                failed != null && journalError == null -> item {
                    Box(Modifier.padding(16.dp)) {
                        Notice(s.engineMissing, ErrorText(failed.error, s), tone = Tone.Error,
                            actions = { SecondaryButton(s.retry) { model.load() } })
                    }
                }
            }
        }
        if (journalError == null) {
            ExtendedFloatingActionButton(
                onClick = { nav.push(Route.Add()) },
                icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                text = { Text(s.addTransaction) },
                containerColor = c.primary, contentColor = c.onPrimary,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            )
        }
    }

    if (pickCustom) CustomPeriodDialog(today, onDismiss = { pickCustom = false }) { p -> pickCustom = false; model.setPeriod(p) }
}

private fun periodNote(p: Period, today: LocalDate, s: Strings): String = when (p) {
    Period.ThisMonth -> s.periodNoteMonth(Fmt.monthYear(today, s))
    Period.ThisYear -> s.periodNoteYear(today.year)
    Period.AllTime -> s.periodNoteAll
    is Period.Custom -> s.periodNoteCustom(Fmt.mediumDate(p.start, s), Fmt.mediumDate(p.end, s))
}

@Composable
private fun NetWorthCard(r: app.hledgerapp.core.Recap, stale: Boolean, staleAt: Instant?, ui: UiPlatform) {
    val s = Ledger.strings
    val c = Ledger.colors
    val bs = r.balanceSheet.subreports
    val assets = bs.getOrNull(0)?.total
    val liab = bs.firstOrNull { it.title.startsWith("Liab", true) }?.total
    Surface(
        color = c.s1, shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(20.dp)) {
            if (stale && staleAt != null) {
                Text(s.staleAt(Fmt.time(staleAt, ui.zone, LocalDate.now(ui.zone), s)), color = c.pending, style = MaterialTheme.typography.labelMedium)
            } else Text(s.netWorthToday, color = c.fg2, style = MaterialTheme.typography.labelLarge)
            Text(
                Fmt.amount(r.netWorth), style = Ledger.numberStyle.copy(fontSize = 34.sp, fontWeight = FontWeight.ExtraBold),
                color = if (stale) c.fg2 else c.fg, modifier = Modifier.padding(vertical = 6.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                if (assets != null) Column {
                    Text(s.assets, color = c.fg2, style = MaterialTheme.typography.labelMedium)
                    Text(Fmt.amount(assets), style = Ledger.numberStyle)
                }
                if (liab != null) Column {
                    Text(s.liabilities, color = c.fg2, style = MaterialTheme.typography.labelMedium)
                    Text(Fmt.amount(liab), style = Ledger.numberStyle)
                }
            }
        }
    }
}

private fun sectionName(t: AccountType, fallback: String, s: Strings) = when (t) {
    AccountType.Asset -> s.assets
    AccountType.Liability -> s.liabilities
    AccountType.Equity -> s.equity
    AccountType.Revenue -> s.revenue
    AccountType.Expense -> s.expenses
    else -> fallback
}

@Composable
private fun TreeLine(row: TreeRow, s: Strings, onToggle: () -> Unit, onOpen: () -> Unit) {
    val c = Ledger.colors
    val head = row.kind == TreeRow.Kind.Head
    val label = if (head) sectionName(row.section, row.label, s) else row.label
    val click = if (row.kind == TreeRow.Kind.Leaf) onOpen else onToggle
    Row(
        Modifier.fillMaxWidth()
            .clickable(role = Role.Button, onClick = click)
            .heightIn(min = 48.dp)
            .padding(start = (14 + row.depth * 18).dp, end = 20.dp)
            .semantics { if (row.kind != TreeRow.Kind.Leaf) stateDescription = if (row.expanded) s.expanded else s.collapsed },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.kind != TreeRow.Kind.Leaf) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = c.fg2,
                modifier = Modifier.size(20.dp).rotate(if (row.expanded) 90f else 0f),
            )
        } else Spacer(Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            label, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = if (head) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyLarge,
            color = c.fg,
        )
        Text(Fmt.amount(row.amount), style = Ledger.numberStyle.copy(fontWeight = if (head) FontWeight.Bold else FontWeight.Medium))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomPeriodDialog(today: LocalDate, onDismiss: () -> Unit, onPicked: (Period) -> Unit) {
    val s = Ledger.strings
    var start by remember { mutableStateOf<LocalDate?>(null) }
    val state = rememberDatePickerState(initialSelectedDateMillis = (start ?: today.withDayOfMonth(1)).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                val picked = state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate() } ?: return@TextButton
                val st = start
                if (st == null) start = picked
                else if (picked.isAfter(st)) onPicked(Period.Custom(st, picked))
            }) { Text(if (start == null) s.startDate else s.apply) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } },
    ) {
        Column {
            Text(if (start == null) s.startDate else s.endDate, modifier = Modifier.padding(start = 24.dp, top = 16.dp), style = MaterialTheme.typography.titleMedium)
            DatePicker(state = state, title = null, headline = null, showModeToggle = false)
        }
    }
}
