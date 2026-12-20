package app.hledgerapp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountFormat
import app.hledgerapp.model.DefaultPeriod
import app.hledgerapp.model.JournalSource
import app.hledgerapp.model.LanguageChoice
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.Load
import app.hledgerapp.model.ThemeChoice
import app.hledgerapp.model.valueOrLast
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 18.dp, bottom = 8.dp).semantics { heading() })
    Surface(color = Ledger.colors.s1, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { content() }
    }
}

@Composable
private fun Line(label: String, sub: String? = null, value: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label)
            if (sub != null) Text(sub, color = Ledger.colors.fg2, style = MaterialTheme.typography.bodySmall)
        }
        value()
    }
}

@Composable
fun SettingsScreen(app: LedgerApp, nav: Navigator) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val settings by app.settings.collectAsState()
    val health by app.health.collectAsState()
    val sync by app.sync.collectAsState()
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var pickAppend by remember { mutableStateOf(false) }
    var editAuthor by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    val h = health.valueOrLast()
    val today = LocalDate.now(ui.zone)

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
        ScreenHeader(s.settings)
        // Sync and check status, as in the mockup
        val err = h?.error
        val problem = sync.problem
        Surface(color = if (err != null) c.errorContainer else if (problem != null) c.pendingContainer else c.okContainer, shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (err == null && problem == null) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null,
                        tint = if (err != null) c.error else if (problem != null) c.pending else c.ok)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            when {
                                checking || sync.busy -> s.checkingJournal
                                err != null -> s.journalError
                                else -> s.upToDate
                            }, style = MaterialTheme.typography.titleSmall,
                        )
                        val line = when {
                            checking -> s.checkedFiles(h?.files?.size ?: 1)
                            err != null -> s.cantRead(err.file?.substringAfterLast('/') ?: "journal", err.line)
                            sync.lastSync != null -> s.syncedAt(Fmt.time(sync.lastSync!!, ui.zone, today, s)) + ". " + s.noErrors
                            (health as? Load.Ready) != null -> s.lastChecked + " " + Fmt.time((health as Load.Ready).at, ui.zone, today, s) + ". " + s.noErrors
                            else -> null
                        }
                        if (line != null) Text(line, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (err != null) Mono(err.message ?: "", color = c.fg)
                if (sync.waiting > 0) Text(s.waitingEntries(sync.waiting))
                if (problem != null) Text(syncProblem(problem, s))
                if (sync.merged.isNotEmpty()) Text(s.mergedNote(sync.merged.joinToString()))
                SecondaryButton(if (settings.source is JournalSource.GitRepo) s.syncNow else s.checkNow) {
                    if (!checking) scope.launch { checking = true; app.refresh(); checking = false }
                }
            }
        }

        Group(s.whereHledgerRuns) {
            Line(s.onThisPhone, s.onThisPhoneSub) { RadioButton(selected = true, onClick = null) }
        }

        Group(s.journal) {
            val src = settings.source
            Line(s.source, when (src) {
                is JournalSource.GitRepo -> s.gitSource(src.url)
                is JournalSource.Folder -> s.folderSource(src.path)
                null -> "-"
            }) { LinkButton(s.change) { nav.push(Route.Setup) } }
            HorizontalDivider(color = c.outline)
            Line(s.mainFile) { Mono(settings.mainFile, color = c.fg) }
            HorizontalDivider(color = c.outline)
            Line(s.newEntriesGo) { LinkButton(settings.appendFile ?: settings.mainFile) { pickAppend = true } }
            if (h != null) {
                HorizontalDivider(color = c.outline)
                Column(Modifier.padding(vertical = 10.dp)) {
                    Text(s.filesRead)
                    h.files.forEach { Mono(it.substringAfterLast('/')) }
                }
            }
            HorizontalDivider(color = c.outline)
            Line(s.strictCheck, s.strictCheckSub) { Text(s.on, color = c.fg2) }
            if (settings.source is JournalSource.GitRepo) {
                HorizontalDivider(color = c.outline)
                Line(s.gitAuthor, settings.gitAuthorName + " <" + settings.gitAuthorEmail + ">") { LinkButton(s.change) { editAuthor = true } }
            }
        }

        Group(s.display) {
            Text(s.theme, modifier = Modifier.padding(top = 10.dp))
            ChipRow {
                listOf(ThemeChoice.System to s.system, ThemeChoice.Light to s.light, ThemeChoice.Dark to s.dark).forEach { (t, l) ->
                    Chip(l, settings.theme == t, { app.updateSettings { it.copy(theme = t) } })
                }
            }
            Spacer(Modifier.size(8.dp))
            Text(s.language)
            ChipRow {
                listOf(LanguageChoice.System to s.system, LanguageChoice.English to "English", LanguageChoice.Indonesian to "Bahasa Indonesia").forEach { (l, label) ->
                    Chip(label, settings.language == l, {
                        app.updateSettings { it.copy(language = l) }
                        ui.setLanguage(when (l) { LanguageChoice.English -> "en"; LanguageChoice.Indonesian -> "id"; LanguageChoice.System -> null })
                    })
                }
            }
            Spacer(Modifier.size(8.dp))
            Text(s.defaultPeriod)
            ChipRow {
                listOf(DefaultPeriod.ThisMonth to s.thisMonth, DefaultPeriod.ThisYear to s.thisYear).forEach { (p, l) ->
                    Chip(l, settings.defaultPeriod == p, { app.updateSettings { it.copy(defaultPeriod = p) } })
                }
            }
            val (commodity, style) = app.defaultCommodity()
            Line(s.numberFormat, s.numberFormatSub) { Text(AmountFormat.format(Amount(commodity, BigDecimal("1234567"), style)), style = Ledger.numberStyle) }
        }

        Group(s.about) {
            Line("hledger", (h?.version ?: "?") + ", " + s.builtIn)
            HorizontalDivider(color = c.outline)
            Line(s.forget, s.forgetSub) { LinkButton(s.clear) { confirmForget = true } }
        }
    }

    if (pickAppend) {
        AlertDialog(
            onDismissRequest = { pickAppend = false },
            title = { Text(s.newEntriesGo) },
            text = {
                val root = app.root()
                Column {
                    (h?.files ?: emptyList()).forEach { path ->
                        val rel = root?.let { r -> runCatching { java.io.File(path).relativeTo(r).path }.getOrNull() } ?: path
                        val on = (settings.appendFile ?: settings.mainFile) == rel
                        Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) {
                            app.updateSettings { it.copy(appendFile = if (rel == it.mainFile) null else rel) }; pickAppend = false
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = on, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Mono(rel, color = c.fg)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { pickAppend = false }) { Text(s.close) } },
        )
    }
    if (editAuthor) {
        var name by remember { mutableStateOf(settings.gitAuthorName) }
        var email by remember { mutableStateOf(settings.gitAuthorEmail) }
        AlertDialog(
            onDismissRequest = { editAuthor = false },
            title = { Text(s.gitAuthor) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(name, { name = it }, singleLine = true)
                    OutlinedTextField(email, { email = it }, singleLine = true)
                }
            },
            confirmButton = { TextButton(onClick = { app.updateSettings { it.copy(gitAuthorName = name.trim(), gitAuthorEmail = email.trim()) }; editAuthor = false }) { Text(s.save) } },
            dismissButton = { TextButton(onClick = { editAuthor = false }) { Text(s.cancel) } },
        )
    }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text(s.forget) },
            text = { Text(s.forgetSub) },
            confirmButton = { TextButton(onClick = { confirmForget = false; app.forgetJournal(); nav.tab(Route.Setup) }) { Text(s.clear) } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text(s.cancel) } },
        )
    }
}

fun syncProblem(p: String, s: Strings): String = when {
    p.startsWith("network:") -> s.syncProblemNetwork
    p.startsWith("conflict:") -> s.syncProblemConflict(p.removePrefix("conflict:"))
    p == "merged-journal-error" -> s.syncProblemMergedError
    p == "push" -> s.syncProblemPush
    else -> p
}
