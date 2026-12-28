package app.hledgerapp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import app.hledgerapp.core.ConflictChoice
import app.hledgerapp.core.FirstSync
import app.hledgerapp.core.FirstSyncChoice
import app.hledgerapp.core.ProbeResult
import app.hledgerapp.core.S3Exception
import app.hledgerapp.core.VersionInfo
import app.hledgerapp.model.JournalSource
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.S3Config
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalDate

/**
 * The bucket, the key and Test connection, then the first sync. Used by setup (a new phone) and by Settings (a
 * journal already in the app or in a folder). [root] is where the journal lives on this phone; it stays there.
 */
@Composable
fun S3SetupForm(app: LedgerApp, root: File, onJoined: () -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    val scope = rememberCoroutineScope()
    val old = app.settings.collectAsState().value.s3
    var endpoint by remember { mutableStateOf(old?.endpoint ?: "") }
    var bucket by remember { mutableStateOf(old?.bucket ?: "") }
    var prefix by remember { mutableStateOf(old?.prefix ?: "ledger/") }
    var keyId by remember { mutableStateOf(old?.accessKeyId ?: "") }
    var secret by remember { mutableStateOf("") }
    var region by remember { mutableStateOf(old?.region ?: "auto") }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var probe by remember { mutableStateOf<ProbeResult?>(null) }
    var first by remember { mutableStateOf<FirstSync?>(null) }
    var choice by remember { mutableStateOf(FirstSyncChoice.Upload) }

    fun cfg() = S3Config(endpoint.trim(), bucket.trim(), prefix.trim(), keyId.trim(), region.trim().ifBlank { "auto" })
    fun edited() { probe = null; first = null; problem = null }
    val field = Modifier.fillMaxWidth()
    val ready = endpoint.startsWith("https://") || endpoint.startsWith("http://")

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(endpoint, { endpoint = it.trim(); edited() }, label = { Text(s.s3Endpoint) }, singleLine = true, textStyle = Ledger.monoStyle,
            shape = RoundedCornerShape(8.dp), modifier = field, supportingText = { Text(s.s3EndpointHint) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(bucket, { bucket = it.trim(); edited() }, label = { Text(s.s3Bucket) }, singleLine = true, textStyle = Ledger.monoStyle,
                shape = RoundedCornerShape(8.dp), modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
            OutlinedTextField(prefix, { prefix = it.trim(); edited() }, label = { Text(s.s3Prefix) }, singleLine = true, textStyle = Ledger.monoStyle,
                shape = RoundedCornerShape(8.dp), modifier = Modifier.weight(1f), keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
        }
        OutlinedTextField(keyId, { keyId = it.trim(); edited() }, label = { Text(s.s3KeyId) }, singleLine = true, textStyle = Ledger.monoStyle,
            shape = RoundedCornerShape(8.dp), modifier = field, keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))
        OutlinedTextField(secret, { secret = it.trim(); edited() }, label = { Text(s.s3Secret) }, singleLine = true, textStyle = Ledger.monoStyle,
            shape = RoundedCornerShape(8.dp), modifier = field, visualTransformation = PasswordVisualTransformation(), supportingText = { Text(s.s3KeyHint) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
        OutlinedTextField(region, { region = it.trim(); edited() }, label = { Text(s.s3Region) }, singleLine = true, textStyle = Ledger.monoStyle,
            shape = RoundedCornerShape(8.dp), modifier = field, supportingText = { Text(s.s3RegionHint) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false))

        SecondaryButton(if (busy && probe == null) s.testing else s.testConnection, modifier = Modifier.fillMaxWidth()) {
            if (busy || !ready || bucket.isBlank() || keyId.isBlank() || secret.isBlank()) return@SecondaryButton
            busy = true; edited()
            scope.launch {
                try {
                    val p = app.s3Probe(cfg(), secret, root)
                    val f = app.s3FirstSync(cfg(), secret, root)
                    probe = p; first = f
                    if (f is FirstSync.Both) choice = if (f.diff.onlyLocal == 0 && f.diff.onlyRemote > 0) FirstSyncChoice.Download else FirstSyncChoice.Upload
                    if (f is FirstSync.LocalEmpty) choice = FirstSyncChoice.Download
                } catch (e: S3Exception) {
                    problem = if (e.status == 401 || e.status == 403) s.s3AuthFailed else s.s3TestFailed + ": " + (e.message ?: "")
                } catch (e: Exception) {
                    problem = s.s3TestFailed + ": " + (e.message ?: e.javaClass.simpleName)
                }
                busy = false
            }
        }
        problem?.let { Notice(it, tone = Tone.Error) }

        val p = probe
        val f = first
        if (p != null && f != null) {
            Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Check(true, s.s3CanWrite)
                    Check(p.conditionalWrites, if (p.conditionalWrites) s.s3SafeTwo else s.s3NotSafe)
                    Check(true, when (f) {
                        FirstSync.RemoteEmpty -> s.s3Empty
                        is FirstSync.LocalEmpty -> s.s3Found(f.remote.version, f.remote.device)
                        is FirstSync.Same -> s.s3Found(f.remote.version, f.remote.device) + ". " + s.s3Same
                        is FirstSync.Both -> s.s3Found(f.remote.version, f.remote.device)
                    })
                }
            }
            if (f is FirstSync.Both) {
                Text(s.firstSyncBoth, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
                Text(s.firstSyncBothSub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                Choice(choice == FirstSyncChoice.Upload, s.uploadThis, s.uploadThisSub(f.diff.localEntries, f.remote.version),
                    badge = if (f.diff.onlyRemote == 0) s.hasEverything else null) { choice = FirstSyncChoice.Upload }
                Choice(choice == FirstSyncChoice.Download, s.useBucket, s.useBucketSub(f.diff.remoteEntries, f.remote.version, f.remote.device),
                    badge = if (f.diff.onlyLocal == 0) s.hasEverything else null) { choice = FirstSyncChoice.Download }
                Text(s.diffLine(f.diff.onlyLocal, f.diff.onlyRemote), color = c.fg2, style = MaterialTheme.typography.bodySmall)
            }
            Text(s.s3SyncthingWarn, color = c.fg2, style = MaterialTheme.typography.bodySmall)
            PrimaryButton(s.startSyncing, busy = busy, modifier = Modifier.fillMaxWidth(), onClick = {
                busy = true; problem = null
                scope.launch {
                    try {
                        app.s3Join(cfg(), secret, root, if (f is FirstSync.RemoteEmpty) FirstSyncChoice.Upload else choice)
                        onJoined()
                    } catch (e: Exception) {
                        problem = s.s3TestFailed + ": " + (e.message ?: e.javaClass.simpleName)
                    }
                    busy = false
                }
            })
        }
    }
}

@Composable
private fun Check(ok: Boolean, text: String) {
    val c = Ledger.colors
    Row(verticalAlignment = Alignment.Top) {
        Icon(if (ok) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null, tint = if (ok) c.ok else c.pending, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun Choice(selected: Boolean, title: String, sub: String, badge: String? = null, onClick: () -> Unit) {
    val c = Ledger.colors
    Surface(
        color = if (selected) c.primaryContainer else c.s1, shape = RoundedCornerShape(20.dp),
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) c.primary else c.outline),
        modifier = Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.Top) {
            RadioButton(selected = selected, onClick = null)
            Spacer(Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (badge != null) Text(badge, style = MaterialTheme.typography.labelMedium, color = c.primary)
                Text(sub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

/** Settings > Sync across phones: set S3 sync up for the journal as it is, or see its status, history and conflicts. */
@Composable
fun S3SyncScreen(app: LedgerApp, nav: Navigator) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val settings by app.settings.collectAsState()
    val sync by app.sync.collectAsState()
    val scope = rememberCoroutineScope()
    val root = app.root(settings)
    var on by remember { mutableStateOf(app.s3() != null) }
    var history by remember { mutableStateOf<List<VersionInfo>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var restoreAsk by remember { mutableStateOf<Int?>(null) }
    var stopAsk by remember { mutableStateOf(false) }
    val today = LocalDate.now(ui.zone)

    LaunchedEffect(on, sync.version) { if (on) history = runCatching { app.s3History() }.getOrNull() }

    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        BackHeader(if (on) s.syncAcross else s.setUpS3, onBack = { nav.pop() })
        val src = settings.source
        if (root == null || src is JournalSource.GitRepo || src == null) {
            Text(s.useGitSub, color = c.fg2)
            return@Column
        }
        Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Text(s.whereFilesLive, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                Text(if (src is JournalSource.Folder) s.useFolder + " · " + src.path else s.useApp, style = MaterialTheme.typography.titleSmall)
            }
        }
        if (!on) {
            Text(s.s3Sub, color = c.fg2)
            S3SetupForm(app, root) { on = true; scope.launch { app.refresh(force = true) } }
            return@Column
        }

        sync.conflict?.let { conflict ->
            Notice(s.needsYou, body = s.needsYouSub, mono = conflict.error, tone = Tone.Warning)
            listOf(
                Triple(ConflictChoice.FixHere, s.fixHere, s.fixHereSub),
                Triple(ConflictChoice.KeepMine, s.keepMine, s.keepMineSub),
                Triple(ConflictChoice.TakeTheirs, s.takeTheirs, s.takeTheirsSub),
            ).forEach { (choice, title, sub) ->
                Surface(color = c.s1, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, c.outline),
                    modifier = Modifier.fillMaxWidth().clickable(enabled = !busy, role = Role.Button) {
                        busy = true
                        scope.launch { runCatching { app.s3Resolve(choice) }; busy = false }
                    }) {
                    Column(Modifier.padding(14.dp)) {
                        Text(title, style = MaterialTheme.typography.titleSmall, color = c.primary)
                        Text(sub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        val problem = sync.problem?.takeIf { it != "s3-conflict" }
        Surface(color = if (problem != null) c.pendingContainer else c.okContainer, shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (problem == null) Icons.Filled.CheckCircle else Icons.Filled.Warning, contentDescription = null, tint = if (problem == null) c.ok else c.pending)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(if (sync.busy) s.syncing else sync.version?.let { s.s3Synced(it) } ?: s.notSynced, style = MaterialTheme.typography.titleSmall)
                        sync.lastSync?.let { Text(s.syncedAt(Fmt.time(it, ui.zone, today, s)), color = c.fg2, style = MaterialTheme.typography.bodySmall) }
                    }
                }
                if (sync.waiting > 0) Text(s.s3Waiting(sync.waiting))
                if (problem != null) Text(syncProblem(problem, s))
                SecondaryButton(s.syncNow) { if (!sync.busy) scope.launch { app.refresh(force = true) } }
            }
        }

        settings.s3?.let { cfg ->
            Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(s.s3Storage.uppercase(), style = MaterialTheme.typography.labelMedium, color = c.primary, modifier = Modifier.semantics { heading() })
                    Mono(cfg.endpoint.substringAfter("://"))
                    Mono(cfg.bucket + " / " + cfg.prefix, color = c.fg)
                    Text(s.thisPhone + ": " + app.platform.deviceName + (sync.version?.let { " · " + s.onVersion(it) } ?: ""), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(s.history.uppercase(), style = MaterialTheme.typography.labelMedium, color = c.primary, modifier = Modifier.semantics { heading() })
                val h = history
                if (h != null && h.isEmpty()) Text(s.historyEmpty, color = c.fg2)
                h?.forEachIndexed { i, v ->
                    if (i > 0) HorizontalDivider(color = c.outline)
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = i > 0, role = Role.Button) { restoreAsk = v.version }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Mono(v.version.toString(), color = c.primary, modifier = Modifier.width(44.dp))
                        Column(Modifier.weight(1f)) {
                            Text(v.message.ifBlank { "-" }, style = MaterialTheme.typography.bodyMedium)
                            Text(listOfNotNull(v.device.ifBlank { null }, v.at?.let { Fmt.time(it, ui.zone, today, s) }).joinToString(" · "), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Text(s.historySub, color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 6.dp))
            }
        }

        SecondaryButton(s.stopSyncing, modifier = Modifier.fillMaxWidth()) { stopAsk = true }
        Text(s.stopSyncingSub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
    }

    restoreAsk?.let { v ->
        AlertDialog(
            onDismissRequest = { restoreAsk = null },
            title = { Text(s.restoreQ(v)) },
            text = { Text(s.restoreBody) },
            confirmButton = { TextButton(onClick = { restoreAsk = null; scope.launch { app.s3Restore(v) } }) { Text(s.restore) } },
            dismissButton = { TextButton(onClick = { restoreAsk = null }) { Text(s.cancel) } },
        )
    }
    if (stopAsk) {
        AlertDialog(
            onDismissRequest = { stopAsk = false },
            title = { Text(s.stopQ) },
            text = { Text(s.stopSyncingSub) },
            confirmButton = { TextButton(onClick = { stopAsk = false; app.s3Stop(); on = false }) { Text(s.stopSyncing) } },
            dismissButton = { TextButton(onClick = { stopAsk = false }) { Text(s.cancel) } },
        )
    }
}
