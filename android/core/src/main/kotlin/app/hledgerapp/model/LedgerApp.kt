package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.AccountType
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.core.AppendResult
import app.hledgerapp.core.EntryDraft
import app.hledgerapp.core.GitAuth
import app.hledgerapp.core.GitAuthor
import app.hledgerapp.core.GitSync
import app.hledgerapp.core.Health
import app.hledgerapp.core.JournalAppender
import app.hledgerapp.core.LedgerEngine
import app.hledgerapp.core.LedgerError
import app.hledgerapp.core.LocalLedgerEngine
import app.hledgerapp.core.Period
import app.hledgerapp.core.ProcessLedgerRunner
import app.hledgerapp.core.PullResult
import app.hledgerapp.core.Transaction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** What the app needs from the phone. The Android side fills it in; tests use folders on the computer. */
interface Platform {
    /** librledger.so in the app's native library folder. */
    val rledgerBinary: File
    /** The app's private storage: the git clone, backups, scratch space for rledger. */
    val filesDir: File
    val zone: ZoneId
    /** True when the app may read and write a shared folder directly (All files access). */
    fun hasAllFilesAccess(): Boolean
}

sealed interface Load<out T> {
    data object Idle : Load<Nothing>
    data object Loading : Load<Nothing>
    data class Ready<T>(val value: T, val at: Instant = Instant.now()) : Load<T>
    /** [last] is the last good value, shown greyed with its time. */
    data class Failed<T>(val error: Throwable, val last: Ready<T>? = null) : Load<T>
}

fun <T> Load<T>.valueOrLast(): T? = when (this) {
    is Load.Ready -> value
    is Load.Failed -> last?.value
    else -> null
}

data class SyncStatus(
    val kind: Kind = Kind.None,
    val busy: Boolean = false,
    /** Commits on the phone not yet on the remote (git), shown as "entries waiting". */
    val waiting: Int = 0,
    val lastSync: Instant? = null,
    /** The last network or merge problem, in plain words. */
    val problem: String? = null,
    /** Syncthing conflict copies found next to the journal (folder mode). */
    val conflictCopies: List<String> = emptyList(),
    /** Journal files whose lines were combined on the last pull. */
    val merged: List<String> = emptyList(),
) {
    enum class Kind { None, Git, Folder }
}

/** The current clone has entries the remote doesn't have yet; replacing it would lose them. */
class UnpushedEntries : Exception("unpushed entries")

sealed interface AddOutcome {
    data class Saved(val text: String, val file: String, val pushed: Boolean, val pushProblem: String?) : AddOutcome
    data class NotSaved(val result: AppendResult) : AddOutcome
}

/**
 * The app's one source of state: settings, the engine for the current journal, sync, and the strict
 * check that guards every save. Screens read from here and never compute amounts themselves.
 */
class LedgerApp(
    val platform: Platform,
    private val store: SettingsStore,
    private val scope: CoroutineScope,
) {
    private val _settings = MutableStateFlow(store.load())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private val _health = MutableStateFlow<Load<Health>>(Load.Idle)
    val health: StateFlow<Load<Health>> = _health.asStateFlow()

    private val _sync = MutableStateFlow(SyncStatus())
    val sync: StateFlow<SyncStatus> = _sync.asStateFlow()

    private val _accounts = MutableStateFlow<List<AccountInfo>>(emptyList())
    val accounts: StateFlow<List<AccountInfo>> = _accounts.asStateFlow()

    /** Postings per account over the whole journal, so the account picker can put the most used first. */
    private val _usage = MutableStateFlow<Map<String, Int>>(emptyMap())
    val usage: StateFlow<Map<String, Int>> = _usage.asStateFlow()

    /** Recent transactions, newest first, for the add form's suggestions. */
    private val _recent = MutableStateFlow<List<Transaction>>(emptyList())
    val recent: StateFlow<List<Transaction>> = _recent.asStateFlow()

    /** Bumped after every change to the journal so screens reload. */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    /** The date of each entry saved on this phone, as it's saved; a reminder for today clears when one is dated today. */
    private val _saved = MutableSharedFlow<LocalDate>(extraBufferCapacity = 16)
    val saved: SharedFlow<LocalDate> = _saved.asSharedFlow()

    private val writeLock = Mutex()
    private var engineFor: Pair<String, LedgerEngine>? = null

    val gitDir: File get() = File(platform.filesDir, "repo")
    private val workDir: File get() = File(platform.filesDir, "hledger").apply { mkdirs() }
    private val backupDir: File get() = File(platform.filesDir, "backups")

    fun updateSettings(f: (AppSettings) -> AppSettings) {
        val n = f(_settings.value)
        store.save(n)
        _settings.value = n
    }

    fun token(): String? = store.token()
    fun setToken(t: String?) = store.setToken(t)

    /** The folder the journal files are in: the git clone, or the synced folder. */
    fun root(s: AppSettings = settings.value): File? = when (val src = s.source) {
        is JournalSource.GitRepo -> gitDir
        is JournalSource.Folder -> File(src.path)
        null -> null
    }

    fun mainJournal(s: AppSettings = settings.value): File? = root(s)?.let { File(it, s.mainFile) }
    fun appendJournal(s: AppSettings = settings.value): File? = root(s)?.let { File(it, s.appendFile ?: s.mainFile) }

    fun engine(): LedgerEngine {
        val main = mainJournal() ?: throw LedgerError.Failed("no journal chosen yet")
        val key = main.absolutePath
        engineFor?.let { (k, e) -> if (k == key) return e }
        val e = LocalLedgerEngine(ProcessLedgerRunner(platform.rledgerBinary, workDir, { platform.zone }), { main })
        engineFor = key to e
        return e
    }

    private fun git(): GitSync? {
        val src = settings.value.source as? JournalSource.GitRepo ?: return null
        return GitSync(
            gitDir,
            author = { GitAuthor(settings.value.gitAuthorName, settings.value.gitAuthorEmail) },
            auth = { store.token()?.takeIf { it.isNotBlank() }?.let { GitAuth(src.username, it) } },
        )
    }

    /** Clones the repository during setup. Throws with git's message on failure. */
    suspend fun cloneRepo(url: String, branch: String, username: String, token: String) = withContext(Dispatchers.IO) {
        if (File(gitDir, ".git").isDirectory) {
            // Never throw away entries that only exist on this phone.
            val old = GitSync(gitDir, { GitAuthor("", "") }, { null })
            val unsafe = runCatching { old.state().ahead > 0 || old.hasUncommitted() }.getOrDefault(false)
            if (unsafe) throw UnpushedEntries()
        }
        if (gitDir.exists()) gitDir.deleteRecursively()
        store.setToken(token.ifBlank { null })
        val g = GitSync(gitDir, { GitAuthor(settings.value.gitAuthorName, settings.value.gitAuthorEmail) },
            { token.takeIf { it.isNotBlank() }?.let { GitAuth(username, it) } })
        g.cloneFrom(url.trim(), branch.trim().ifBlank { null })
    }

    /** True when the chosen place has no main journal yet, or an empty one: the setup wizard may run. */
    fun setupNeeded(): Boolean = mainJournal()?.let(SetupWriter::needed) ?: false

    /** Writes the starter journal from the wizard (see [SetupWriter.create]); in git mode also commits and pushes. */
    suspend fun createStarter(draft: SetupDraft): SetupResult = withContext(Dispatchers.IO) {
        writeLock.withLock {
            val s = settings.value
            SetupWriter.create(draft, LocalDate.now(platform.zone), root(s) ?: throw LedgerError.Failed("no journal chosen yet"), s.mainFile, engine(), git())
        }.also { if (it is SetupResult.Created) refresh(pull = false, force = true) }
    }

    /** Journal-looking files in the chosen place, for picking the main file during setup. With none, creates an empty main.beancount. */
    fun journalCandidates(root: File): List<String> =
        findJournals(root).ifEmpty { runCatching { File(root, "main.beancount").createNewFile() }; findJournals(root) }

    private fun findJournals(root: File): List<String> =
        root.walkTopDown().maxDepth(3).onEnter { it.name != ".git" }
            .filter { it.isFile && (it.extension in setOf("beancount", "bean")) && !it.name.startsWith(".") }
            .map { it.relativeTo(root).path }
            .sortedWith(compareBy({ it != "main.beancount" }, { it.count { c -> c == '/' } }, { it }))
            .toList()

    /**
     * Pulls when online (git), then has rledger read and check the journal. rledger's answers stay cached
     * while no journal file changed, so coming back to the app runs rledger only when something did.
     * [force] reads everything again anyway, for the Check now and Retry buttons.
     */
    suspend fun refresh(pull: Boolean = true, force: Boolean = false) {
        if (!settings.value.configured) return
        if (pull) syncNow()
        if (force) engineFor?.second?.invalidate()
        _health.update { prev -> if (prev is Load.Ready) prev else Load.Loading }
        val h = runCatching { engine().health() }
        _health.value = h.fold({ Load.Ready(it) }, { Load.Failed(it, (_health.value as? Load.Ready)) })
        if (h.getOrNull()?.error == null) loadLists()
        _revision.update { it + 1 }
    }

    private suspend fun loadLists() {
        runCatching { engine().accounts() }.onSuccess { _accounts.value = it }
        runCatching { engine().accountUsage() }.onSuccess { _usage.value = it }
        runCatching {
            engine().transactions("date:${LocalDate.now(platform.zone).minusDays(120)}..")
        }.onSuccess { _recent.value = it }
    }

    /** git: fetch, union-merge, push what's waiting. Folder: look for Syncthing conflict copies. */
    suspend fun syncNow() = withContext(Dispatchers.IO) {
        when (settings.value.source) {
            is JournalSource.GitRepo -> {
                val g = git() ?: return@withContext
                _sync.update { it.copy(kind = SyncStatus.Kind.Git, busy = true) }
                var problem: String? = null
                var merged: List<String> = emptyList()
                writeLock.withLock {
                    try {
                        when (val r = g.pull()) {
                            is PullResult.Merged -> merged = r.unioned
                            is PullResult.Conflict -> problem = "conflict:" + r.paths.joinToString()
                            else -> {}
                        }
                        if (problem == null && g.state().ahead > 0) {
                            if (g.push() is GitSync.PushResult.Failed) problem = "push"
                        }
                    } catch (e: Exception) {
                        problem = "network:" + (e.message ?: e.javaClass.simpleName)
                    }
                }
                val st = runCatching { g.state() }.getOrNull()
                _sync.update {
                    it.copy(busy = false, waiting = st?.ahead ?: it.waiting, problem = problem, merged = merged,
                        lastSync = if (problem == null) Instant.now() else it.lastSync)
                }
            }
            is JournalSource.Folder -> {
                val root = root() ?: return@withContext
                val copies = root.walkTopDown().maxDepth(3).filter { it.isFile && it.name.contains(".sync-conflict-") }
                    .map { it.relativeTo(root).path }.toList()
                _sync.value = SyncStatus(SyncStatus.Kind.Folder, conflictCopies = copies,
                    lastSync = mainJournal()?.lastModified()?.let { Instant.ofEpochMilli(it) })
            }
            null -> {}
        }
    }

    /**
     * The main currency, from `option "operating_currency"` in the main file (IDR when there is none), and how
     * numbers are typed in the app's language, for the add form's amount.
     */
    // shortcut: only the main file is read for the option, not its includes; fine while the wizard writes it there.
    fun defaultCommodity(): Pair<String, AmountStyle> {
        val text = mainJournal()?.let { runCatching { it.readText() }.getOrNull() }.orEmpty()
        val code = Regex("""^option\s+"operating_currency"\s+"([^"]+)"""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
        return (code ?: "IDR") to AmountStyle.of(java.util.Locale.getDefault())
    }

    fun typeOf(account: String): AccountType? = Accounts.typeOf(account, accounts.value)

    /**
     * Saves a new entry: pull first when possible, then append with rledger's strict check, then commit and
     * push (git). The entry is never written when rledger refuses it.
     */
    suspend fun add(draft: EntryDraft): AddOutcome = withContext(Dispatchers.IO) {
        val s = settings.value
        val target = appendJournal(s) ?: return@withContext AddOutcome.NotSaved(AppendResult.NotWritable("no journal"))
        val g = git()
        if (g != null) runCatching { writeLock.withLock { g.pull() } }
        val appender = JournalAppender(engine(), { mainJournal(s)!! }, backupDir)
        var result = writeLock.withLock { appender.append(draft, target) }
        if (result is AppendResult.ChangedMeanwhile) result = writeLock.withLock { appender.append(draft, target) }
        if (result !is AppendResult.Saved) return@withContext AddOutcome.NotSaved(result)
        val (pushed, pushProblem) = commitAndPush(g, target, "Add ${draft.date} ${draft.payee.ifBlank { draft.narration.ifBlank { "entry" } }}".trim())
        _saved.tryEmit(draft.date)
        scope.launch { refresh(pull = false) }
        AddOutcome.Saved(result.text, target.name, pushed, pushProblem)
    }

    /** git: commit [target] and push, pulling with the union merge and checking again if the remote moved on. */
    private suspend fun commitAndPush(g: GitSync?, target: File, message: String): Pair<Boolean, String?> {
        if (g == null) return false to null
        val s = settings.value
        var pushed = false
        var pushProblem: String? = null
        val rel = target.relativeTo(gitDir).path
        writeLock.withLock {
            g.commit(listOf(rel), message)
            try {
                var p = g.push()
                if (p is GitSync.PushResult.Rejected) {
                    val pr = g.pull()
                    if (pr is PullResult.Conflict) pushProblem = "conflict:" + pr.paths.joinToString()
                    else if (engine().check(mainJournal(s)!!) == null) p = g.push()
                    else pushProblem = "merged-journal-error"
                }
                pushed = p is GitSync.PushResult.Pushed
                if (p is GitSync.PushResult.Failed) pushProblem = p.message
            } catch (e: Exception) {
                pushProblem = "network:" + (e.message ?: e.javaClass.simpleName)
            }
        }
        val st = runCatching { g.state() }.getOrNull()
        _sync.update { it.copy(kind = SyncStatus.Kind.Git, waiting = st?.ahead ?: it.waiting, problem = pushProblem,
            lastSync = if (pushed) Instant.now() else it.lastSync) }
        return pushed to pushProblem
    }

    /**
     * Adds `account` lines for accounts the journal doesn't declare yet, where new entries go, through rledger's
     * strict check, then commits and pushes like an entry. For plugins whose account map names a new account.
     */
    suspend fun declareAccounts(names: List<String>): AddOutcome = withContext(Dispatchers.IO) {
        val s = settings.value
        val target = appendJournal(s) ?: return@withContext AddOutcome.NotSaved(AppendResult.NotWritable("no journal"))
        val g = git()
        if (g != null) runCatching { writeLock.withLock { g.pull() } }
        val appender = JournalAppender(engine(), { mainJournal(s)!! }, backupDir)
        var result = writeLock.withLock { appender.declare(names, target) }
        if (result is AppendResult.ChangedMeanwhile) result = writeLock.withLock { appender.declare(names, target) }
        if (result !is AppendResult.Saved) return@withContext AddOutcome.NotSaved(result)
        val (pushed, pushProblem) = commitAndPush(g, target, "Declare ${names.size} account" + (if (names.size == 1) "" else "s"))
        refresh(pull = false)
        AddOutcome.Saved(result.text, target.name, pushed, pushProblem)
    }

    /** How many entries rledger finds dated today on the journal as it is on the phone. The date is written out, not
     *  date:today, so a cached answer from yesterday can never be reused. */
    suspend fun todayCount(): Int = engine().transactions("date:" + LocalDate.now(platform.zone)).size

    /** What the home screen widgets show, from what the app last read. rledger gives the month's spending. */
    suspend fun snapshot(now: ZonedDateTime = ZonedDateTime.now(platform.zone)): WidgetSnapshot {
        if (!settings.value.configured) return WidgetSnapshot.notSetUp(now)
        val broken = health.value.valueOrLast()?.error != null
        val recap = if (broken) null else runCatching { engine().recap(Period.ThisMonth) }.getOrNull()
        return WidgetSnapshot.build(recap, recent.value, accounts.value, sync.value.waiting, broken, now)
    }

    fun forgetJournal() {
        if (gitDir.exists()) gitDir.deleteRecursively()
        store.setToken(null)
        updateSettings { it.copy(source = null, appendFile = null) }
        engineFor = null
        _health.value = Load.Idle
        _accounts.value = emptyList()
        _usage.value = emptyMap()
        _recent.value = emptyList()
        _sync.value = SyncStatus()
    }

    /** Reads the entry's own lines from its file, for the detail screen's "In the journal". */
    fun journalText(t: Transaction): String? {
        val start = t.start ?: return null
        val end = t.end
        return runCatching {
            val lines = File(start.file).readLines()
            val from = (start.line - 1).coerceIn(0, lines.size)
            val to = (if (end != null && end.file == start.file) end.line - 1 else from + t.postings.size + 1).coerceIn(from, lines.size)
            lines.subList(from, to).joinToString("\n").trimEnd()
        }.getOrNull()
    }
}

object Accounts {
    private val prefixTypes = mapOf(
        "assets" to AccountType.Asset, "asset" to AccountType.Asset,
        "liabilities" to AccountType.Liability, "liability" to AccountType.Liability, "debts" to AccountType.Liability,
        "equity" to AccountType.Equity,
        "revenue" to AccountType.Revenue, "revenues" to AccountType.Revenue, "income" to AccountType.Revenue,
        "expenses" to AccountType.Expense, "expense" to AccountType.Expense,
    )

    /** rledger's declared type when we have it, else the usual top-level names. */
    fun typeOf(account: String, known: List<AccountInfo>): AccountType? {
        known.firstOrNull { it.name == account }?.type?.let { return it.group }
        var a = account
        while (a.contains(':')) {
            a = a.substringBeforeLast(':')
            known.firstOrNull { it.name == a }?.type?.let { return it.group }
        }
        return prefixTypes[account.substringBefore(':').lowercase()]
    }

    /** "eating-out" -> "Eating out", for chips. */
    fun label(account: String): String {
        val leaf = account.substringAfterLast(':').replace('-', ' ').replace('_', ' ')
        return leaf.replaceFirstChar { it.titlecase() }
    }

    /** The last two parts, as the list shows them: food:eating-out. */
    fun short(account: String): String = account.split(':').takeLast(2).joinToString(":")
}

fun Amount.isPositive() = quantity.signum() > 0
