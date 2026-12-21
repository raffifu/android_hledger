package app.hledgerapp.android.plugins

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hledgerapp.model.AddOutcome
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.plugins.PluginHost
import app.hledgerapp.plugins.jago.JagoConfig
import app.hledgerapp.plugins.jago.JagoMapper
import app.hledgerapp.plugins.jago.JagoPlugin
import app.hledgerapp.plugins.jago.JagoPush
import app.hledgerapp.ui.Fmt
import app.hledgerapp.ui.Ledger
import app.hledgerapp.ui.LinkButton
import app.hledgerapp.ui.LocalUiPlatform
import app.hledgerapp.ui.Mono
import app.hledgerapp.ui.Notice
import app.hledgerapp.ui.PrimaryButton
import app.hledgerapp.ui.SecondaryButton
import app.hledgerapp.ui.Tone
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime

/** Settings > Plugins > Jago: pairing, instant alerts through ntfy, the account map, and invites. */
@Composable
fun JagoSettingsScreen(app: LedgerApp, host: PluginHost, onBack: () -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val context = LocalContext.current
    val storage = remember { AndroidPluginStorage(context, JagoPlugin.ID) }
    val plugin = PluginRegistry.jago
    var rev by remember { mutableIntStateOf(0) }
    val cfg: JagoConfig = remember(rev) { plugin.config(storage) }
    val paired = remember(rev) { plugin.paired(storage) }
    val accounts by app.accounts.collectAsState()
    val names = accounts.map { it.name }
    val problems by host.problems.collectAsState()
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(cfg.url.ifBlank { "https://" }) }
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var invite by remember { mutableStateOf<String?>(null) }
    var picking by remember { mutableStateOf<Pair<String, (String) -> Unit>?>(null) }
    val today = LocalDate.now(ui.zone)

    fun work(f: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true; error = null
            try { f() } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName }
            busy = false; rev++
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = s.back) }
            Text("Jago", style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.jagoDescription, color = c.fg2)
            error?.let { Notice(s.couldntSave, it, tone = Tone.Error) }
            problems[JagoPlugin.ID]?.let { if (paired) Notice("Jago", it, tone = Tone.Warning) }

            if (!paired) {
                OutlinedTextField(url, { url = it.trim() }, label = { Text(s.jagoWorkerUrl) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(code, { code = it.uppercase().filter { ch -> ch.isLetterOrDigit() }.take(12) }, label = { Text(s.pairingCode) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(s.pairHelp, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                PrimaryButton(s.pair, {
                    work {
                        plugin.pair(storage, url, code, Build.MODEL ?: "Phone")
                        code = ""
                        // Category buttons come as notifications, so ask now if they're off.
                        ui.requestNotifications { }
                        host.syncAll()
                    }
                }, enabled = url.startsWith("https://") && url.length > 10 && code.length >= 6, busy = busy)
            }
            if (paired) {

            Card {
                Text(s.pairedAs(cfg.role ?: "?"), style = MaterialTheme.typography.titleSmall)
                Mono(cfg.url)
                if (cfg.lastSync > 0) Text(s.pluginLastChecked(Fmt.time(Instant.ofEpochMilli(cfg.lastSync), ui.zone, today, s)), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(s.checkNow) { work { host.syncAll() } }
                }
            }

            // Instant alerts: UnifiedPush through the ntfy app. Without it, the periodic check still runs.
            Card {
                Text(s.instantAlerts, style = MaterialTheme.typography.titleSmall)
                val distributors = remember(rev) { JagoPush.distributors(context) }
                when {
                    cfg.pushEndpoint != null -> Text(s.instantAlertsOn, color = c.fg2)
                    distributors.isEmpty() -> Text(s.noDistributor, color = c.fg2)
                    else -> Text(s.instantAlertsOff, color = c.fg2)
                }
                if (cfg.pushEndpoint == null && distributors.isNotEmpty()) {
                    SecondaryButton(s.turnOnAlerts) {
                        // The endpoint arrives later in JagoPushService, which sends it to the Worker.
                        JagoPush.register(context) { ok -> if (!ok) error = s.noDistributor; rev++ }
                    }
                }
            }

            // The account map: every pocket, category and fixed account, and whether the journal declares it.
            val rows = buildList {
                for (pocket in cfg.knownPockets.ifEmpty { listOf("Main") }) {
                    add(Triple(s.pockets, pocket, JagoMapper.pocketAccount(pocket, cfg, names)) to { a: String -> plugin.update(storage) { it.copy(pockets = it.pockets + (pocket to a)) } })
                }
                for (cat in cfg.knownCategories.filter { !it.archived }.sortedBy { it.sortOrder }) {
                    add(Triple(s.categories, cat.name, JagoMapper.categoryAccount(cat, cfg)) to { a: String -> plugin.update(storage) { it.copy(categories = it.categories + (cat.id to a)) } })
                }
                for (f in cfg.knownFixed) {
                    add(Triple(s.fixedAccounts, f, JagoMapper.fixedAccount(f, cfg)) to { a: String -> plugin.update(storage) { it.copy(fixed = it.fixed + (f to a)) } })
                }
            }
            Card {
                Text(s.accountMap, style = MaterialTheme.typography.titleSmall)
                Text(s.accountMapSub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                var group = ""
                for ((row, set) in rows) {
                    val (title, name, account) = row
                    if (title != group) { group = title; Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp)) }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { picking = Pair<String, (String) -> Unit>(account) { a -> set(a); rev++ } }, verticalAlignment = Alignment.CenterVertically) {
                        Text(name, modifier = Modifier.weight(1f))
                        Column(horizontalAlignment = Alignment.End) {
                            Mono(account, color = c.fg)
                            if (names.isNotEmpty() && account !in names) Text(s.notDeclared, color = c.pending, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                val missing = rows.map { it.first.third }.filter { names.isNotEmpty() && it !in names }.distinct()
                if (missing.isNotEmpty()) {
                    SecondaryButton(s.declareMissing(missing.size)) {
                        work {
                            when (val out = app.declareAccounts(missing)) {
                                is AddOutcome.Saved -> host.syncAll()
                                is AddOutcome.NotSaved -> error = PluginHost.describe(out.result)
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(s.autoWrite, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(cfg.autoWrite, { on -> plugin.update(storage) { it.copy(autoWrite = on, since = null) }; rev++ })
                }
            }

            if (cfg.role == "owner") {
                Card {
                    Text(s.inviteFamily, style = MaterialTheme.typography.titleSmall)
                    invite?.let { Text(it) }
                    SecondaryButton(s.inviteFamily) {
                        work {
                            val inv = plugin.invite(storage, "editor")
                            val until = runCatching { Fmt.time(OffsetDateTime.parse(inv.expiresAt).toInstant(), ui.zone, today, s) }.getOrDefault(inv.expiresAt)
                            invite = s.inviteCode(inv.code, until)
                        }
                    }
                }
            }

            LinkButton(s.unpair) {
                work {
                    runCatching { JagoPush.unregister(context) }
                    plugin.unpair(storage)
                }
            }
            }
        }
    }

    picking?.let { (current, set) ->
        AccountPicker(current, names, onPick = { a -> set(a); picking = null }, onDismiss = { picking = null })
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(color = Ledger.colors.s1, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

/** Any account the journal knows, or a new one typed in (declare it afterwards with the button). */
@Composable
private fun AccountPicker(current: String, accounts: List<String>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val s = Ledger.strings
    var text by remember { mutableStateOf(current) }
    val q = text.trim().lowercase()
    val matches = accounts.filter { q.isEmpty() || it.lowercase().contains(q) }.take(30)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.chooseAccount) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it.trim() }, singleLine = true, modifier = Modifier.fillMaxWidth(), textStyle = Ledger.monoStyle)
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(matches) { a ->
                        Text(a, style = Ledger.monoStyle, modifier = Modifier.fillMaxWidth().clickable { onPick(a) }.padding(vertical = 10.dp))
                    }
                }
            }
        },
        confirmButton = {
            val typed = text.trim()
            if (typed.contains(':') && typed !in accounts) TextButton(onClick = { onPick(typed) }) { Text(s.useTyped(typed)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } },
    )
}
