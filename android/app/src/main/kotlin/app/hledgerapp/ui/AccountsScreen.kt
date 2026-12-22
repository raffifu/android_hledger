package app.hledgerapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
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
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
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
    val c = Ledger.colors
    val synced = !sync.busy && sync.lastSync != null
    val (bg, fg) = if (synced) c.okContainer to c.fg else c.s2 to c.fg2
    // A tonal pill; the M3 button keeps a 48 dp touch target around the 36 dp shape.
    TextButton(
        onClick = onClick, shape = RoundedCornerShape(8.dp), modifier = Modifier.heightIn(min = 36.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        colors = ButtonDefaults.textButtonColors(containerColor = bg, contentColor = fg),
    ) {
        Icon(if (synced) Icons.Filled.Check else Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun ScreenHeader(title: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = 20.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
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
    val expanded by model.expanded.collectAsState()
    val health by app.health.collectAsState()
    val conflictCopies by remember(app) { app.sync.map { it.conflictCopies }.distinctUntilChanged() }.collectAsState(app.sync.value.conflictCopies)
    val cards = remember(recap, expanded) { sections(model.rows()) }
    val scope = rememberCoroutineScope()
    var pickCustom by remember { mutableStateOf(false) }
    val today = LocalDate.now(ui.zone)
    val journalError = (health as? Load.Ready)?.value?.error ?: ((recap as? Load.Failed)?.error as? LedgerError.JournalInvalid)
    val failed = recap as? Load.Failed
    val stale = failed?.last != null

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ScreenHeader(s.accounts) { SyncBadge(app) { nav.push(Route.Settings) }; SettingsButton(nav) }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (journalError != null) item {
                    JournalErrorNotice(journalError, s, onRetry = { scope.launch { app.refresh(force = true) } }, onCopy = ui::copy)
                }
                if (conflictCopies.isNotEmpty()) item {
                    Notice(s.conflictTitle, s.conflictBody, mono = conflictCopies.joinToString("\n"), tone = Tone.Warning)
                }
                val r = recap.valueOrLast()
                when {
                    r != null -> {
                        item {
                            NetWorthCard(r, stale, failed?.last?.at, ui)
                        }
                        item {
                            Column {
                                ChipRow {
                                    Chip(s.thisMonth, period == Period.ThisMonth, { model.setPeriod(Period.ThisMonth) })
                                    Chip(s.thisYear, period == Period.ThisYear, { model.setPeriod(Period.ThisYear) })
                                    Chip(s.allTime, period == Period.AllTime, { model.setPeriod(Period.AllTime) })
                                    Chip(s.custom, period is Period.Custom, { pickCustom = true })
                                }
                                Spacer(Modifier.size(8.dp))
                                Text(periodNote(period, today, s), color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp))
                            }
                        }
                        items(cards, key = { it.first().key }) { rows ->
                            Card(shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = c.s1, contentColor = c.fg)) {
                                Column(Modifier.padding(vertical = 4.dp)) {
                                    rows.forEach { row ->
                                        TreeLine(row, s, onToggle = { model.toggle(row.key) }, onOpen = { row.account?.let { nav.push(Route.Register(it)) } })
                                    }
                                }
                            }
                        }
                        item {
                            val h = health.valueOrLast()
                            if (h != null) {
                                Text(
                                    s.figuresFrom(h.version, h.files.firstOrNull()?.substringAfterLast('/') ?: "", (h.files.size - 1).coerceAtLeast(0)),
                                    color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp),
                                )
                            }
                        }
                    }
                    recap is Load.Loading || recap is Load.Idle -> item { Loading(s) }
                    failed != null && journalError == null -> item {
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
                containerColor = c.primaryContainer, contentColor = c.onPrimaryContainer,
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
    val fg = c.onPrimary
    Card(
        shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = c.primary, contentColor = fg),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (stale && staleAt != null) {
                    Text(s.staleAt(Fmt.time(staleAt, ui.zone, LocalDate.now(ui.zone), s)), color = fg.copy(alpha = 0.85f), style = MaterialTheme.typography.labelLarge)
                } else Text(s.netWorthToday, color = fg.copy(alpha = 0.85f), style = MaterialTheme.typography.labelLarge)
                Text(
                    Fmt.amount(r.netWorth), style = Ledger.numberStyle.copy(fontSize = 32.sp, fontWeight = FontWeight.ExtraBold),
                    color = if (stale) fg.copy(alpha = 0.7f) else fg,
                )
            }
            if (assets != null || liab != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (assets != null) FigureTile(s.assets, Fmt.amount(assets), fg, Modifier.weight(1f))
                if (liab != null) FigureTile(s.liabilities, Fmt.amount(liab), fg, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun FigureTile(label: String, value: String, fg: Color, modifier: Modifier) {
    Surface(color = fg.copy(alpha = 0.14f), contentColor = fg, shape = RoundedCornerShape(12.dp), modifier = modifier) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, color = fg.copy(alpha = 0.85f), style = MaterialTheme.typography.labelMedium)
            Text(value, style = Ledger.numberStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Splits the tree rows into one card per section, each starting at its head. */
private fun sections(rows: List<TreeRow>): List<List<TreeRow>> =
    rows.fold(mutableListOf<MutableList<TreeRow>>()) { acc, r ->
        if (r.kind == TreeRow.Kind.Head || acc.isEmpty()) acc.add(mutableListOf(r)) else acc.last().add(r)
        acc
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
            .padding(start = (12 + row.depth * 20).dp, end = 16.dp)
            .semantics { if (row.kind != TreeRow.Kind.Leaf) stateDescription = if (row.expanded) s.expanded else s.collapsed },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.kind != TreeRow.Kind.Leaf) {
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = if (head) c.primary else c.fg2,
                modifier = Modifier.size(20.dp).rotate(if (row.expanded) 90f else 0f),
            )
        } else Spacer(Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            if (head) label.uppercase(s.locale) else label, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = if (head) MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.5.sp)
            else MaterialTheme.typography.bodyLarge.copy(fontWeight = if (row.depth <= 1) FontWeight.SemiBold else FontWeight.Normal),
            color = if (head) c.primary else c.fg,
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
