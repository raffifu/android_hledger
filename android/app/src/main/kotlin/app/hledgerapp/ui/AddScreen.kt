package app.hledgerapp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountFormat
import app.hledgerapp.core.SignMode
import app.hledgerapp.core.Status
import app.hledgerapp.model.AddChoices
import app.hledgerapp.model.AddError
import app.hledgerapp.model.AddForm
import app.hledgerapp.model.AddModel
import app.hledgerapp.model.AddPhase
import app.hledgerapp.model.DateChoice
import app.hledgerapp.model.JournalSource
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.Load
import app.hledgerapp.model.SplitLine
import app.hledgerapp.model.TxnKind
import java.time.Instant
import java.time.ZoneOffset

@Composable
fun AddScreen(app: LedgerApp, start: AddForm?, nav: Navigator, focusAmount: Boolean = false, onSeeList: () -> Unit) {
    val scope = rememberCoroutineScope()
    val model = remember { AddModel(app, scope) }
    remember(start) {
        // A form from a widget names only the kind or a payee; a plugin's proposal brings its amount, date, account and
        // tags too, and those stay as they are. Only what's still blank gets the usual defaults.
        model.form.value = start?.let { f ->
            if (f.category.isNotBlank()) f
            else model.withDefaults(f.kind).let { d -> f.copy(category = d.category, account = f.account.ifBlank { d.account }) }
        } ?: model.withDefaults(TxnKind.Spending)
        true
    }
    val phase by model.phase.collectAsState()
    val s = Ledger.strings
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { nav.pop() }) { Icon(Icons.Filled.Close, contentDescription = s.closeWithoutSaving) }
            Text(s.newTransaction, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        }
        when (val p = phase) {
            is AddPhase.Done -> SavedView(app, model, p, onSeeList)
            else -> EditView(app, model, p == AddPhase.Checking, focusAmount)
        }
    }
}

@Composable
private fun EditView(app: LedgerApp, model: AddModel, checking: Boolean, focusAmount: Boolean = false) {
    val s = Ledger.strings
    val c = Ledger.colors
    val f by model.form.collectAsState()
    val error by model.error.collectAsState()
    val accounts by app.accounts.collectAsState()
    val recent by app.recent.collectAsState()
    val usage by app.usage.collectAsState()
    val health by app.health.collectAsState()
    val settings by app.settings.collectAsState()
    val (main, style) = remember(recent) { app.defaultCommodity() }
    val commodity = f.commodity(main)
    val today = model.today()
    var pickDate by remember { mutableStateOf(false) }
    val journalError = (health as? Load.Ready)?.value?.error
    val amountFocus = remember { FocusRequester() }
    LaunchedEffect(focusAmount) { if (focusAmount && f.amount.isEmpty()) runCatching { amountFocus.requestFocus() } }

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (journalError != null) Notice(s.pausedTitle, s.pausedHelp, mono = journalError.message, tone = Tone.Error)
            // Spending / Income / Transfer: one outlined pill, the chosen part tinted
            Row(Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(22.dp)).border(1.dp, c.outline, RoundedCornerShape(22.dp)).selectableGroup()) {
                listOf(TxnKind.Spending to s.spending, TxnKind.Income to s.income, TxnKind.Transfer to s.transfer).forEachIndexed { i, (k, label) ->
                    val on = f.kind == k
                    if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(c.outline))
                    Row(
                        Modifier.weight(1f).fillMaxHeight().background(if (on) c.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                            .selectable(selected = on, role = Role.RadioButton, onClick = { model.edit { model.withDefaults(k).copy(amount = it.amount, description = it.description) } }),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center,
                    ) {
                        if (on) { Icon(Icons.Filled.Check, contentDescription = null, tint = c.onPrimaryContainer, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)) }
                        Text(label, color = if (on) c.onPrimaryContainer else c.fg, style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            // The amount, big
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = s.amountLabel }) {
                Text(commodity, style = Ledger.numberStyle.copy(fontSize = 28.sp), color = c.fg2)
                Spacer(Modifier.width(8.dp))
                val shown = f.amountValue()?.let { AmountFormat.format(Amount(commodity, it), SignMode.None, withCommodity = false) } ?: ""
                // The cursor stays at the end, since dots are added as you type.
                BasicTextField(
                    value = TextFieldValue(shown, TextRange(shown.length)),
                    onValueChange = { v -> model.edit { it.copy(amount = v.text.filter { ch -> ch.isDigit() }.trimStart('0')) } },
                    textStyle = Ledger.numberStyle.copy(fontSize = 44.sp, fontWeight = FontWeight.ExtraBold, color = c.fg),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true, cursorBrush = SolidColor(c.primary),
                    decorationBox = { inner ->
                        Box { if (shown.isEmpty()) Text("0", style = Ledger.numberStyle.copy(fontSize = 44.sp, fontWeight = FontWeight.ExtraBold), color = c.outline); inner() }
                    },
                    modifier = Modifier.weight(1f).focusRequester(amountFocus),
                )
            }
            HorizontalDivider(color = if (error is AddError.Form && f.amountValue() == null) c.error else c.outline)

            OutlinedTextField(
                value = f.description, onValueChange = { v -> model.edit { it.copy(description = v) } },
                label = { Text(s.descriptionOptional) }, placeholder = { Text(s.descriptionPlaceholder) },
                singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp),
            )
            val payees = AddChoices.payees(recent, accounts, f.description)
            if (payees.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()).semantics { contentDescription = s.recentFills }, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    payees.forEach { r ->
                        Chip(r.payee, false, { model.edit { it.copy(description = r.payee, kind = r.kind, category = r.category, account = r.account, split = false) } })
                    }
                }
            }

            if (!f.split) SimpleAccounts(f, model, accounts, usage, recent, s) else SplitLines(f, model, accounts, usage, s)

            OutlinedTextField(
                value = f.note, onValueChange = { v -> model.edit { it.copy(note = v) } },
                label = { Text(s.noteOrTags) }, placeholder = { Text(s.notePlaceholder) }, singleLine = true,
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(8.dp),
            )
            ChipRow {
                Chip(s.today, f.date == DateChoice.Today, { model.edit { it.copy(date = DateChoice.Today) } })
                Chip(s.yesterday, f.date == DateChoice.Yesterday, { model.edit { it.copy(date = DateChoice.Yesterday) } })
                Chip(if (f.date == DateChoice.Pick && f.customDate != null) Fmt.mediumDate(f.customDate!!, s) else s.pickDate, f.date == DateChoice.Pick, { pickDate = true })
            }
            val file = (settings.appendFile ?: settings.mainFile).substringAfterLast('/')
            SectionLabel(s.writtenTo(file).uppercase())
            Surface(color = c.s2, shape = RoundedCornerShape(12.dp)) {
                Mono(f.preview(today, commodity, style).trimEnd(), Modifier.padding(horizontal = 12.dp, vertical = 10.dp).horizontalScroll(rememberScrollState()), color = c.fg, size = 11)
            }
            TextButton(onClick = { model.edit { it.copy(moreOpen = !it.moreOpen) } }, modifier = Modifier.heightIn(min = 44.dp)) {
                Text(s.moreOptions)
                Icon(Icons.Filled.KeyboardArrowDown, contentDescription = null, modifier = Modifier.rotate(if (f.moreOpen) 180f else 0f))
            }
            if (f.moreOpen) {
                SectionLabel(s.status.uppercase())
                ChipRow {
                    listOf(Status.Unmarked to s.none, Status.Pending to s.pending, Status.Cleared to s.cleared).forEach { (st, l) ->
                        Chip(l, f.status == st, { model.edit { it.copy(status = st) } })
                    }
                }
                if (!f.split) LinkButton(s.splitAcross) { model.edit { it.startSplit() } }
            }
            Spacer(Modifier.size(8.dp))
        }
        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            error?.let { e -> ErrorBox(e, s) }
            PrimaryButton(
                if (checking) s.ledgerChecking else s.save, onClick = { model.save() },
                enabled = journalError == null, busy = checking, modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (pickDate) DatePick(initial = f.customDate ?: today, onDismiss = { pickDate = false }) { d ->
        pickDate = false; model.edit { it.copy(date = DateChoice.Pick, customDate = d) }
    }
}

@Composable
private fun SimpleAccounts(
    f: AddForm, model: AddModel, accounts: List<app.hledgerapp.core.AccountInfo>, usage: Map<String, Int>,
    recent: List<app.hledgerapp.core.Transaction>, s: Strings,
) {
    val (catLabel, accLabel) = when (f.kind) {
        TxnKind.Spending -> s.spentOn to s.paidFrom
        TxnKind.Income -> s.receivedFor to s.intoAccount
        TxnKind.Transfer -> s.movedTo to s.fromAccount
    }
    // Which row's tree is open: the category row, the account row, or neither.
    var picking by remember { mutableStateOf<String?>(null) }
    val catTypes = AddChoices.categoryTypes(f.kind)
    val cats = AddChoices.ranked(recent, accounts, catTypes)
    SectionLabel(catLabel.uppercase())
    ChipRow {
        cats.forEach { ch -> Chip(ch.label, f.category == ch.account, { model.edit { it.copy(category = ch.account) } }) }
        AllAccountsChip(f.category, cats, s) { picking = "category" }
    }
    val money = AddChoices.ranked(recent, accounts, AddChoices.moneyTypes).filter { it.account != f.category }
    SectionLabel(accLabel.uppercase())
    ChipRow {
        money.forEach { ch -> Chip(ch.label, f.account == ch.account, { model.edit { it.copy(account = ch.account) } }) }
        AllAccountsChip(f.account, money, s) { picking = "account" }
    }
    when (picking) {
        "category" -> AccountPickerSheet(catLabel, accounts, usage, f.category, catTypes,
            onPick = { a -> picking = null; model.edit { it.copy(category = a) } }, onDismiss = { picking = null })
        "account" -> AccountPickerSheet(accLabel, accounts, usage, f.account, AddChoices.moneyTypes,
            onPick = { a -> picking = null; model.edit { it.copy(account = a) } }, onDismiss = { picking = null })
    }
}

/** The last chip of a row: opens the tree. When the chosen account isn't one of the chips, it shows that account instead. */
@Composable
private fun AllAccountsChip(chosen: String, chips: List<app.hledgerapp.model.Chip>, s: Strings, onClick: () -> Unit) {
    val custom = chosen.isNotBlank() && chips.none { it.account == chosen }
    Chip(if (custom) AddChoices.label(listOf(chosen)).first().label else s.allAccounts, custom, onClick)
}

@Composable
private fun SplitLines(f: AddForm, model: AddModel, accounts: List<app.hledgerapp.core.AccountInfo>, usage: Map<String, Int>, s: Strings) {
    val c = Ledger.colors
    // The split line whose account is being picked from the tree.
    var picking by remember { mutableStateOf<Int?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SectionLabel(s.splitTitle, Modifier.weight(1f))
        LinkButton(s.backToSimple) { model.edit { it.copy(split = false) } }
    }
    f.lines.forEachIndexed { i, line ->
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = line.account, onValueChange = { v -> model.edit { it.copy(lines = it.lines.mapIndexed { j, l -> if (j == i) l.copy(account = v) else l }) } },
                placeholder = { Mono("expenses:food") }, singleLine = true, textStyle = Ledger.monoStyle.copy(color = c.fg),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                trailingIcon = {
                    IconButton(onClick = { picking = i }) {
                        Icon(Icons.AutoMirrored.Filled.List, contentDescription = s.pickFromAllAccounts, tint = c.fg2)
                    }
                },
                modifier = Modifier.weight(1.6f), shape = RoundedCornerShape(12.dp),
            )
            OutlinedTextField(
                value = if (i == 0) (f.amountValue()?.toPlainString() ?: "") else line.amount,
                onValueChange = { v ->
                    if (i == 0) model.edit { it.copy(amount = v.filter { ch -> ch.isDigit() }) }
                    else model.edit { it.copy(lines = it.lines.mapIndexed { j, l -> if (j == i) l.copy(amount = v) else l }) }
                },
                placeholder = { Text(if (i == f.lines.lastIndex) s.ledgerFills else "0") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                modifier = Modifier.weight(1f), shape = RoundedCornerShape(12.dp),
            )
        }
    }
    LinkButton(s.addAnother) { model.edit { it.copy(lines = it.lines + SplitLine()) } }
    Text(s.splitHint, color = c.fg2, style = MaterialTheme.typography.bodySmall)
    picking?.let { i ->
        val current = f.lines.getOrNull(i)?.account.orEmpty()
        // Any type can go on a split line; the line's current account, if any, starts in view.
        AccountPickerSheet(s.chooseAccount, accounts, usage, current, emptySet(),
            onPick = { a -> picking = null; model.edit { it.copy(lines = it.lines.mapIndexed { j, l -> if (j == i) l.copy(account = a) else l }) } },
            onDismiss = { picking = null })
    }
}

@Composable
private fun ErrorBox(e: AddError, s: Strings) {
    when (e) {
        is AddError.Form -> Notice(s.notSavedTitle, e.problems.joinToString(" ") { s.problem(it) }, tone = Tone.Error)
        is AddError.Ledger -> Notice(s.rejectedTitle, s.rejectedHelp, mono = e.message, tone = Tone.Error)
        is AddError.JournalBroken -> Notice(s.pausedTitle, s.pausedHelp, mono = e.message, tone = Tone.Error)
        is AddError.Other -> Notice(s.notSavedTitle, if (e.message == "changed") s.changedMeanwhile else e.message, tone = Tone.Error)
    }
}

@Composable
private fun SavedView(app: LedgerApp, model: AddModel, done: AddPhase.Done, onSeeList: () -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    val settings by app.settings.collectAsState()
    val commodity = model.form.collectAsState().value.commodity(app.defaultCommodity().first)
    val amount = done.amountLine.toBigDecimalOrNull()?.let { AmountFormat.format(Amount(commodity, it)) } ?: ""
    val line = when (model.form.collectAsState().value.kind) {
        TxnKind.Spending -> s.spent(amount)
        TxnKind.Income -> s.received(amount)
        TxnKind.Transfer -> s.moved(amount)
    }
    val after = when {
        settings.s3 != null && settings.source !is JournalSource.GitRepo -> if (done.outcome.pushed) s.s3UploadedNow else s.s3UploadLater
        settings.source is JournalSource.Folder -> s.syncthingLater
        settings.source == JournalSource.AppStorage -> ""
        done.outcome.pushed -> s.pushedNow
        else -> s.pushLater
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = c.ok, modifier = Modifier.size(48.dp))
        Text(s.saved, style = MaterialTheme.typography.headlineMedium)
        Text("$line ${s.checkedWithJournal} $after", color = c.fg2)
        SectionLabel(s.writtenTo(done.outcome.file))
        Surface(color = c.s2, shape = RoundedCornerShape(12.dp), border = BorderStroke(0.dp, c.s2)) {
            Mono(done.outcome.text.trimEnd(), Modifier.padding(14.dp).horizontalScroll(rememberScrollState()), color = c.fg, size = 12)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PrimaryButton(s.addAnotherEntry, onClick = { model.again() })
            SecondaryButton(s.seeInList, onClick = onSeeList)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DatePick(initial: java.time.LocalDate, onDismiss: () -> Unit, onPicked: (java.time.LocalDate) -> Unit) {
    val s = Ledger.strings
    val state = rememberDatePickerState(initialSelectedDateMillis = initial.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli())
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                state.selectedDateMillis?.let { onPicked(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } ?: onDismiss()
            }) { Text(s.apply) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } },
    ) { DatePicker(state = state) }
}
