package app.hledgerapp.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.hledgerapp.model.JournalSource
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.SetupCurrencies
import app.hledgerapp.model.SetupDraft
import app.hledgerapp.model.SetupProblem
import app.hledgerapp.model.SetupResult
import app.hledgerapp.model.SetupStep
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.Currency

/**
 * The four steps that write a starter journal when the chosen place has none: currency, accounts, opening
 * balances, review. [onDone] gets a push-failure message in git mode (the journal exists; show it as a notice).
 */
@Composable
fun SetupWizardScreen(app: LedgerApp, onDone: (pushNotice: String?) -> Unit) {
    val s = Ledger.strings
    val ui = LocalUiPlatform.current
    val scope = rememberCoroutineScope()
    val settings by app.settings.collectAsState()
    var draft by remember { mutableStateOf(SetupDraft()) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SetupResult?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val today = LocalDate.now(ui.zone)
    val problems = draft.problems(s.locale)
    val step = draft.step

    fun go(d: SetupDraft) { draft = d; result = null; failure = null }

    Column(Modifier.fillMaxSize().imePadding()) {
        ScreenHeader(s.wizardTitle) {
            if (step == SetupStep.Balances) TextButton(onClick = { go(draft.copy(balances = emptyMap()).next()) }) { Text(s.wizardSkip) }
            else Text(s.wizardStep(step.ordinal + 1, SetupStep.entries.size), color = Ledger.colors.fg2, modifier = Modifier.padding(end = 16.dp))
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (step) {
                SetupStep.Currency -> CurrencyStep(draft, s) { draft = it }
                SetupStep.Accounts -> AccountsStep(draft, s) { draft = it }
                SetupStep.Balances -> BalancesStep(draft, today, s) { draft = it }
                SetupStep.Review -> ReviewStep(draft, today, s, settings.source, settings.mainFile)
            }
            val shown = when (step) {
                SetupStep.Accounts -> problems.filter { it is SetupProblem.NoAccounts || it is SetupProblem.BadAccount || it is SetupProblem.DuplicateAccount }
                else -> emptyList()
            }
            if (shown.isNotEmpty()) Notice(s.wizardIncompleteTitle, body = shown.joinToString("\n") { s.wizardProblem(it) }, tone = Tone.Warning)
            when (val r = result) {
                is SetupResult.Incomplete -> Notice(s.wizardIncompleteTitle, body = r.problems.joinToString("\n") { s.wizardProblem(it) }, tone = Tone.Warning)
                SetupResult.NotEmpty -> Notice(s.wizardNotEmptyTitle, body = s.wizardNotEmptyBody, tone = Tone.Warning) { SecondaryButton(s.wizardOpenApp) { onDone(null) } }
                is SetupResult.Rejected -> Notice(s.wizardRejectedTitle, body = s.wizardRejectedBody, mono = r.error.message, tone = Tone.Error)
                else -> {}
            }
            failure?.let { Notice(s.wizardFailedTitle, body = it, tone = Tone.Error) }
        }
        val blocked = when (step) {
            SetupStep.Currency -> problems.any { it is SetupProblem.BadCurrency }
            SetupStep.Accounts -> problems.any { it is SetupProblem.NoAccounts || it is SetupProblem.BadAccount || it is SetupProblem.DuplicateAccount }
            SetupStep.Balances -> problems.any { it is SetupProblem.BadBalance }
            SetupStep.Review -> problems.isNotEmpty()
        }
        Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (step != SetupStep.Currency) SecondaryButton(s.back, Modifier.heightIn(min = 52.dp)) { go(draft.back()) }
            val label = when (step) {
                SetupStep.Currency -> s.wizardNextAccounts
                SetupStep.Accounts -> s.wizardNextBalances
                SetupStep.Balances -> s.wizardNextReview
                SetupStep.Review -> s.wizardCreate
            }
            PrimaryButton(label, onClick = {
                if (step != SetupStep.Review) go(draft.next()) else {
                    busy = true; failure = null
                    scope.launch {
                        try {
                            val r = app.createStarter(draft)
                            if (r is SetupResult.Created) onDone(r.pushError?.let { s.wizardPushFailed(it) }) else result = r
                        } catch (e: Exception) {
                            failure = e.message ?: e.javaClass.simpleName
                        }
                        busy = false
                    }
                }
            }, modifier = Modifier.weight(1f), enabled = !blocked, busy = busy)
        }
    }
}

@Composable
private fun StepTitle(title: String, help: String) {
    Text(title, style = MaterialTheme.typography.headlineSmall)
    Text(help, color = Ledger.colors.fg2)
}

@Composable
private fun CurrencyStep(draft: SetupDraft, s: Strings, set: (SetupDraft) -> Unit) {
    val c = Ledger.colors
    StepTitle(s.wizardCurrencyTitle, s.wizardCurrencyHelp)
    SetupCurrencies.common.forEach { code ->
        val on = draft.currency == code
        Surface(
            color = if (on) c.primaryContainer else c.s1, shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { set(draft.withCurrency(code)) },
        ) {
            Row(Modifier.padding(horizontal = 14.dp).heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = on, onClick = null)
                Spacer(Modifier.width(10.dp))
                Mono(code, color = c.fg, size = 15)
                Spacer(Modifier.width(12.dp))
                Text(Currency.getInstance(code).getDisplayName(s.locale), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                Mono(SetupCurrencies.preview(code, s.locale), color = c.fg2)
            }
        }
    }
    var other by remember { mutableStateOf(if (draft.currency in SetupCurrencies.common) "" else draft.currency) }
    OutlinedTextField(other, { other = it.uppercase().take(3); if (other.isNotEmpty()) set(draft.withCurrency(other)) },
        label = { Text(s.wizardOtherCode) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
    Mono(s.wizardWrittenAs(draft.currency), size = 12)
}

@Composable
private fun AccountsStep(draft: SetupDraft, s: Strings, set: (SetupDraft) -> Unit) {
    val c = Ledger.colors
    // Index of the row being renamed, -1 for a new account; null when no dialog is open.
    var editing by remember { mutableStateOf<Int?>(null) }
    var text by remember { mutableStateOf("") }
    StepTitle(s.wizardAccountsTitle, s.wizardAccountsHelp)
    val groups = draft.accounts.withIndex().groupBy { it.value.root }
    val order = listOf("Assets", "Liabilities", "Expenses", "Income")
    (order.filter { it in groups } + groups.keys.filter { it !in order }).forEach { root ->
        SectionLabel(root.uppercase())
        Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column {
                groups.getValue(root).forEach { (i, a) ->
                    Row(Modifier.heightIn(min = 52.dp).padding(end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(a.enabled, { set(draft.toggled(i)) })
                        TextButton(onClick = { editing = i; text = a.name }, modifier = Modifier.weight(1f)) {
                            Mono(a.name, Modifier.weight(1f), color = if (a.enabled) c.fg else c.fg2, size = 14)
                        }
                    }
                }
            }
        }
    }
    SectionLabel(s.equity.uppercase())
    Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.heightIn(min = 52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Mono(SetupDraft.EQUITY, Modifier.weight(1f), color = c.fg2, size = 14)
            Text(s.wizardAlways, color = c.fg2, style = MaterialTheme.typography.labelMedium)
        }
    }
    SecondaryButton(s.wizardAddAccount) { editing = -1; text = "Expenses:" }

    editing?.let { i ->
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(s.wizardRenameAccount) },
            text = { OutlinedTextField(text, { text = it }, singleLine = true, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false)) },
            confirmButton = { TextButton(onClick = { set(if (i < 0) draft.added(text) else draft.renamed(i, text)); editing = null }) { Text(s.save) } },
            dismissButton = { TextButton(onClick = { editing = null }) { Text(s.cancel) } },
        )
    }
}

@Composable
private fun BalancesStep(draft: SetupDraft, today: LocalDate, s: Strings, set: (SetupDraft) -> Unit) {
    StepTitle(s.wizardBalancesTitle, s.wizardBalancesHelp)
    Text(s.wizardAsOf(Fmt.mediumDate(today, s)), style = MaterialTheme.typography.labelLarge)
    if (draft.balanceAccounts.isEmpty()) Text(s.wizardNoBalanceAccounts, color = Ledger.colors.fg2)
    val bad = draft.problems(s.locale).filterIsInstance<SetupProblem.BadBalance>().map { it.account }.toSet()
    draft.balanceAccounts.forEach { a ->
        val typed = draft.balances[a].orEmpty()
        OutlinedTextField(
            typed, { set(draft.withBalance(a, it)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
            label = { Mono(a, color = Ledger.colors.fg2, size = 12) },
            prefix = { Text(draft.currency + " ") }, isError = a in bad,
            supportingText = { Text(if (a in bad) s.wizardProblem(SetupProblem.BadBalance(a)) else if (typed.isBlank()) s.wizardBalanceEmpty else "") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
    }
    Text(s.wizardBalanceNote, color = Ledger.colors.fg2, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun ReviewStep(draft: SetupDraft, today: LocalDate, s: Strings, source: JournalSource?, mainFile: String) {
    val c = Ledger.colors
    StepTitle(s.wizardReviewTitle, s.wizardReviewHelp(mainFile))
    Surface(color = c.s2, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Mono(draft.text(today, s.locale), Modifier.horizontalScroll(rememberScrollState()).padding(14.dp), color = c.fg, size = 12)
    }
    (source as? JournalSource.GitRepo)?.let { Text(s.wizardGitNote(it.url.substringAfter("://").removeSuffix(".git")), color = c.fg2, style = MaterialTheme.typography.bodySmall) }
}
