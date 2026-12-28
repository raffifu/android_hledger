package app.hledgerapp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.core.LedgerError
import app.hledgerapp.core.LocalLedgerEngine
import app.hledgerapp.core.ProcessLedgerRunner
import app.hledgerapp.model.JournalSource
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.UnpushedEntries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class SourceKind { App, Folder, Git }

/** First run: choose where the journal comes from, pick the main file, and let rledger check it once. */
@Composable
fun SetupScreen(app: LedgerApp, onDone: () -> Unit, onCancel: (() -> Unit)?) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val scope = rememberCoroutineScope()
    val current = app.settings.value
    var kind by remember { mutableStateOf(when (current.source) { is JournalSource.GitRepo -> SourceKind.Git; is JournalSource.Folder -> SourceKind.Folder; else -> SourceKind.App }) }
    // Sync across phones, for a journal in the app or a folder: off, or S3 storage. [joined] once S3 sync is set up for that place.
    var s3 by remember { mutableStateOf(current.s3 != null) }
    var joined by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var branch by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf((current.source as? JournalSource.Folder)?.path) }
    var allowed by remember { mutableStateOf(ui.hasAllFilesAccess()) }
    var root by remember { mutableStateOf<File?>(null) }
    var candidates by remember { mutableStateOf<List<String>>(emptyList()) }
    var main by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var checkResult by remember { mutableStateOf<String?>(null) }
    var checkError by remember { mutableStateOf<LedgerError.JournalInvalid?>(null) }
    // Coming back from Android's settings screen counts as a resume; read the permission again then.
    val resumes = LocalResumeCount.current
    LaunchedEffect(resumes) { allowed = ui.hasAllFilesAccess() }

    fun findJournals(r: File) {
        root = r
        candidates = app.journalCandidates(r)
        main = candidates.firstOrNull()
        checkResult = null; checkError = null
    }

    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (onCancel != null) BackHeader(s.source, onBack = onCancel)
        Text(s.setupTitle, style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold), modifier = Modifier.semantics { heading() })
        Text(s.setupIntro, color = c.fg2)

        SectionLabel(s.whereFilesLive)
        listOf(SourceKind.App to (s.useApp to s.useAppSub), SourceKind.Folder to (s.useFolder to s.useFolderSub), SourceKind.Git to (s.useGit to s.useGitSub)).forEach { (k, t) ->
            Surface(
                color = if (kind == k) c.primaryContainer else c.s1, shape = RoundedCornerShape(20.dp),
                border = BorderStroke(if (kind == k) 2.dp else 1.dp, if (kind == k) c.primary else c.outline),
                modifier = Modifier.fillMaxWidth().selectable(kind == k, role = Role.RadioButton) { kind = k; root = null; candidates = emptyList(); problem = null; joined = false },
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.Top) {
                    RadioButton(selected = kind == k, onClick = null)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(t.first, style = MaterialTheme.typography.titleSmall)
                        Text(t.second, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }

        if (kind == SourceKind.Git) {
            OutlinedTextField(url, { url = it.trim() }, label = { Text(s.repoUrl) }, singleLine = true, textStyle = Ledger.monoStyle, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth(),
                placeholder = { Mono("https://github.com/you/ledger.git") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(branch, { branch = it.trim() }, label = { Text(s.branch) }, singleLine = true, textStyle = Ledger.monoStyle, shape = RoundedCornerShape(8.dp), modifier = Modifier.weight(1f))
                OutlinedTextField(user, { user = it.trim() }, label = { Text(s.username) }, singleLine = true, textStyle = Ledger.monoStyle, shape = RoundedCornerShape(8.dp), modifier = Modifier.weight(1f))
            }
            OutlinedTextField(token, { token = it.trim() }, label = { Text(s.token) }, singleLine = true, textStyle = Ledger.monoStyle, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth(),
                visualTransformation = PasswordVisualTransformation(), supportingText = { Text(s.tokenHint) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false))
            PrimaryButton(if (busy) s.cloning else s.clone, busy = busy, modifier = Modifier.fillMaxWidth(), enabled = url.startsWith("https://") || url.startsWith("http://"), onClick = {
                busy = true; problem = null
                scope.launch {
                    try {
                        app.cloneRepo(url, branch, user, token)
                        findJournals(app.gitDir)
                    } catch (e: UnpushedEntries) {
                        problem = s.cloneBlocked
                    } catch (e: Exception) {
                        problem = s.cloneFailed + ": " + (e.message ?: e.javaClass.simpleName)
                    }
                    busy = false
                }
            })
        } else {
            Step(1, s.chooseFolder, folder ?: s.chooseFolderTodo, done = folder != null) {
                SecondaryButton(s.chooseFolder) { ui.pickFolder { p -> folder = p; joined = false; root = null; if (p != null && allowed && !s3) findJournals(File(p)) } }
            }
            Step(2, s.allowAccess, if (allowed) s.allowed else s.allowAccessTodo, done = allowed) {
                if (!allowed) SecondaryButton(s.allowAccess) { ui.requestAllFilesAccess() }
                else if (folder != null && root == null && !s3) SecondaryButton(s.chooseMain) { findJournals(File(folder!!)) }
            }
            if (folder != null && !allowed) Text(s.folderNotReadable, color = c.fg2)
        }

        // Where the files are on this phone, once known: the app's storage, or the chosen folder with access allowed.
        val place: File? = when (kind) {
            SourceKind.App -> app.appJournalDir
            SourceKind.Folder -> folder?.takeIf { allowed }?.let(::File)
            SourceKind.Git -> null
        }
        // S3 sync already set up for this very place (opened from Settings > Change): nothing to set up again.
        val joinedHere = joined || (s3 && place != null && current.s3?.boundRoot == place.absolutePath)
        LaunchedEffect(kind, s3, place?.path) {
            if (root != null || place == null) return@LaunchedEffect
            if (!s3 && kind == SourceKind.App || joinedHere) findJournals(place.apply { mkdirs() })
        }
        if (kind != SourceKind.Git) {
            SectionLabel(s.syncAcross)
            ChipRow {
                Chip(s.syncOff, !s3, { s3 = false; joined = false; place?.let { findJournals(it.apply { mkdirs() }) } })
                Chip(s.s3Storage, s3, { s3 = true; joined = false; root = null; candidates = emptyList() })
            }
            if (s3) {
                Text(s.s3Sub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                if (place != null && !joinedHere) S3SetupForm(app, place.apply { mkdirs() }) { joined = true; findJournals(place) }
                if (joinedHere) Notice(app.sync.value.version?.let { s.s3Synced(it) } ?: s.s3Storage, tone = Tone.Ok)
            }
        }

        problem?.let { Notice(it, tone = Tone.Error) }

        if (root != null) {
            SectionLabel(s.chooseMain)
            if (candidates.isEmpty()) Text(s.noJournals, color = c.fg2)
            candidates.forEach { rel ->
                Row(Modifier.fillMaxWidth().selectable(main == rel, role = Role.RadioButton) { main = rel; checkResult = null; checkError = null }.heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = main == rel, onClick = null)
                    Spacer(Modifier.width(8.dp))
                    Mono(rel, color = c.fg)
                }
            }
            if (main != null) {
                Text(s.checkTodo, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                PrimaryButton(s.runCheck, busy = busy, onClick = {
                    busy = true
                    scope.launch {
                        val r = root!!
                        val file = File(r, main!!)
                        val engine = LocalLedgerEngine(ProcessLedgerRunner(app.platform.rledgerBinary, File(app.platform.filesDir, "hledger").apply { mkdirs() }, { app.platform.zone }), { file })
                        try {
                            val h = withContext(Dispatchers.IO) { engine.health() }
                            checkError = h.error
                            checkResult = if (h.error == null) s.checkOk(h.version, h.files.size) else null
                        } catch (e: Exception) {
                            problem = s.engineMissing + ": " + (e.message ?: "")
                        }
                        busy = false
                    }
                })
                checkError?.let { JournalErrorNotice(it, s, onRetry = {}, onCopy = ui::copy) }
                checkResult?.let { res ->
                    Notice(res, tone = Tone.Ok)
                    PrimaryButton(s.openAccounts, modifier = Modifier.fillMaxWidth(), onClick = {
                        val src = when (kind) {
                            SourceKind.Git -> JournalSource.GitRepo(url, branch, user)
                            SourceKind.Folder -> JournalSource.Folder(folder!!)
                            SourceKind.App -> JournalSource.AppStorage
                        }
                        // Sync off, or a journal somewhere else than the one S3 sync was set up for: stop it.
                        if (app.settings.value.s3 != null && (!s3 || kind == SourceKind.Git)) app.s3Stop()
                        app.updateSettings { it.copy(source = src, mainFile = main!!, appendFile = null) }
                        onDone()
                    })
                }
            }
        }
    }
}

@Composable
private fun Step(n: Int, title: String, sub: String, done: Boolean, action: @Composable () -> Unit) {
    val c = Ledger.colors
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.size(32.dp).background(if (done) c.okContainer else c.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
            Text(if (done) "✓" else n.toString(), color = if (done) c.ok else c.onPrimaryContainer, fontSize = 14.sp)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(sub, color = c.fg2, style = MaterialTheme.typography.bodySmall)
            action()
        }
    }
}
