package app.hledgerapp.android.plugins

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.model.AddOutcome
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.plugins.PluginHost
import app.hledgerapp.plugins.jago.JagoConfig
import app.hledgerapp.plugins.jago.JagoDevice
import app.hledgerapp.plugins.jago.JagoMapper
import app.hledgerapp.plugins.jago.JagoPlugin
import app.hledgerapp.plugins.jago.JagoPush
import app.hledgerapp.ui.BackHeader
import app.hledgerapp.ui.Fmt
import app.hledgerapp.ui.Ledger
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

/** Settings > Plugins > Jago: Google sign-in, your phones, instant alerts through ntfy, and the account map. */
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
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var devices by remember { mutableStateOf<List<JagoDevice>>(emptyList()) }
    val signIn by JagoAuth.state.collectAsState()
    var picking by remember { mutableStateOf<Pair<String, (String) -> Unit>?>(null) }
    var naming by remember { mutableStateOf<String?>(null) }
    val today = LocalDate.now(ui.zone)

    fun work(f: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true; error = null
            try { f() } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName }
            busy = false; rev++
        }
    }

    // The browser came back: show the outcome, and on success ask for notifications (category buttons come as them).
    LaunchedEffect(signIn) {
        when (val st = signIn) {
            is JagoAuth.State.Done -> { rev++; ui.requestNotifications { }; JagoAuth.clear() }
            is JagoAuth.State.Failed -> { error = st.message; rev++; JagoAuth.clear() }
            else -> {}
        }
    }
    LaunchedEffect(paired, rev) {
        devices = if (paired) runCatching { plugin.devices(storage) }.getOrDefault(devices) else emptyList()
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackHeader("Jago", onBack = onBack)
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(s.jagoDescription, color = c.fg2)
            error?.let { Notice(s.couldntSave, it, tone = Tone.Error) }
            problems[JagoPlugin.ID]?.let { if (paired) Notice("Jago", it, tone = Tone.Warning) }

            if (!paired) {
                OutlinedTextField(url, { url = it.trim() }, label = { Text(s.jagoWorkerUrl) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text(s.signInHelp, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                if (signIn == JagoAuth.State.Working) Text(s.signingIn, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                PrimaryButton(s.signInWithGoogle, {
                    error = null
                    // The browser comes back through JagoAuthActivity; the outcome arrives in JagoAuth.state.
                    try { JagoAuth.start(context, url) } catch (e: Exception) { error = e.message ?: e.javaClass.simpleName }
                }, enabled = url.startsWith("https://") && url.length > 10, busy = busy || signIn == JagoAuth.State.Working)
            }
            if (paired) {

            Card {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Box(Modifier.size(40.dp).background(c.pendingContainer, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                        Text("JG", color = c.fg, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(cfg.email?.let { s.signedInAs(it) } ?: s.signedIn, style = MaterialTheme.typography.titleSmall)
                        Mono(cfg.url, size = 12)
                        if (cfg.lastSync > 0) Text(s.pluginLastChecked(Fmt.time(Instant.ofEpochMilli(cfg.lastSync), ui.zone, today, s)), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    SecondaryButton(s.signOut) {
                        work {
                            runCatching { JagoPush.unregister(context) }
                            plugin.unpair(storage)
                        }
                    }
                    TonalButton(s.checkNow) { work { host.syncAll() } }
                }
            }

            // Your phones: every phone signed in with this Google account; Remove signs one out at once.
            if (devices.size > 1) {
                Card {
                    Text(s.yourPhones, style = MaterialTheme.typography.titleSmall)
                    for (d in devices) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(if (d.current) s.thisPhone else (d.name ?: "?"), style = MaterialTheme.typography.bodyMedium)
                                val since = runCatching { Fmt.time(OffsetDateTime.parse(d.createdAt).toInstant(), ui.zone, today, s) }.getOrDefault(d.createdAt)
                                Text(s.signedInSince(since), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                            }
                            if (!d.current) TextButton(onClick = { work { plugin.removeDevice(storage, d.id) } }) { Text(s.removePhone) }
                        }
                    }
                }
            }

            // Instant alerts: UnifiedPush through the ntfy app. Without it, the periodic check still runs.
            Card {
                Text(s.instantAlerts, style = MaterialTheme.typography.titleSmall)
                val distributors = remember(rev) { JagoPush.distributors(context) }
                when {
                    cfg.pushEndpoint != null -> Text(s.instantAlertsOn, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    distributors.isEmpty() -> Text(s.noDistributor, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    else -> Text(s.instantAlertsOff, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                }
                if (cfg.pushEndpoint == null && distributors.isNotEmpty()) {
                    TonalButton(s.turnOnAlerts) {
                        // The endpoint arrives later in JagoPushService, which sends it to the Worker.
                        JagoPush.register(context) { ok -> if (!ok) error = s.noDistributor; rev++ }
                    }
                }
            }

            // Pocket names: Jago's newer QRIS mails show only the pocket number, so each number gets a readable name here.
            if (cfg.knownPocketNumbers.isNotEmpty()) {
                Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text(s.pocketNames.uppercase(s.locale), color = c.primary, style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.5.sp),
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).semantics { heading() })
                        Text(s.pocketNamesSub, color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 6.dp))
                        for (number in cfg.knownPocketNumbers) {
                            val named = JagoMapper.numberName(number, cfg)
                            HorizontalDivider(color = c.s2)
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable { naming = number }.padding(horizontal = 16.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(named ?: s.noPocketName, color = if (named == null) c.pending else c.fg, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
                                    Mono(number, color = c.fg2, size = 12)
                                }
                                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = c.fg2)
                            }
                        }
                    }
                }
            }

            // The account map: every pocket, category and fixed account, and whether the journal declares it.
            val rows = buildList {
                for (pocket in JagoMapper.pocketList(cfg)) {
                    add(Triple(s.pockets, pocket, JagoMapper.pocketAccount(pocket, cfg, names)) to { a: String -> plugin.update(storage) { it.copy(pockets = it.pockets + (pocket to a)) } })
                }
                for (cat in cfg.knownCategories.filter { !it.archived }.sortedBy { it.sortOrder }) {
                    add(Triple(s.categories, cat.name, JagoMapper.categoryAccount(cat, cfg)) to { a: String -> plugin.update(storage) { it.copy(categories = it.categories + (cat.id to a)) } })
                }
                for (f in cfg.knownFixed) {
                    add(Triple(s.fixedAccounts, f, JagoMapper.fixedAccount(f, cfg)) to { a: String -> plugin.update(storage) { it.copy(fixed = it.fixed + (f to a)) } })
                }
            }
            Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(vertical = 4.dp)) {
                    Text(s.accountMap.uppercase(s.locale), color = c.primary, style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.5.sp),
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).semantics { heading() })
                    Text(s.accountMapSub, color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 6.dp))
                    var group = ""
                    for ((row, set) in rows) {
                        val (title, name, account) = row
                        if (title != group) { group = title; Text(title, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)) }
                        HorizontalDivider(color = c.s2)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable { picking = Pair<String, (String) -> Unit>(account) { a -> set(a); rev++; scope.launch { runCatching { host.refresh() } } } }
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(name, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium))
                                Mono(account, color = c.fg, size = 12)
                                if (names.isNotEmpty() && names.none { it.equals(account, true) }) Text(s.notDeclared, color = c.pending, style = MaterialTheme.typography.bodySmall)
                            }
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = c.fg2)
                        }
                    }
                    val missing = rows.map { it.first.third }.filter { names.isNotEmpty() && names.none { n -> n.equals(it, true) } }.distinct()
                    if (missing.isNotEmpty()) {
                        Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp)) {
                            TonalButton(s.declareMissing(missing.size)) {
                                work {
                                    when (val out = app.declareAccounts(missing)) {
                                        is AddOutcome.Saved -> host.syncAll()
                                        is AddOutcome.NotSaved -> error = PluginHost.describe(out.result)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(s.autoWrite, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Switch(cfg.autoWrite, { on -> plugin.update(storage) { it.copy(autoWrite = on, since = null) }; rev++ })
                }
            }

            }
        }
    }

    picking?.let { (current, set) ->
        AccountPicker(current, names, onPick = { a -> set(a); picking = null }, onDismiss = { picking = null })
    }
    naming?.let { number ->
        PocketNameDialog(number, cfg.pocketAliases[number] ?: cfg.seenPocketNames[number] ?: "", onSave = { name ->
            plugin.update(storage) { it.copy(pocketAliases = if (name.isBlank()) it.pocketAliases - number else it.pocketAliases + (number to name.trim())) }
            naming = null; rev++
            // Entries still in the inbox take the new name now, then the check brings anything new.
            scope.launch { runCatching { host.refresh() } }
            work { host.syncAll() }
        }, onDismiss = { naming = null })
    }
}

/** Names one pocket number. An empty name goes back to the name Jago prints, or the bare number. */
@Composable
private fun PocketNameDialog(number: String, current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    val s = Ledger.strings
    var text by remember { mutableStateOf(current) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.namePocket) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Mono(number, size = 13)
                OutlinedTextField(text, { text = it.take(40) }, label = { Text(s.pocketName) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text(s.save) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(s.cancel) } },
    )
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(color = Ledger.colors.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun TonalButton(text: String, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, shape = RoundedCornerShape(20.dp)) { Text(text, style = MaterialTheme.typography.labelLarge) }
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
