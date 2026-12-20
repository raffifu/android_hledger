package app.hledgerapp.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** What went wrong, in terms the screens can act on. hledger's own message is kept word for word. */
sealed class LedgerError(message: String) : Exception(message) {
    /** The search box text: hledger couldn't read it, or the guard refused it. */
    class QueryInvalid(message: String, val reason: QueryGuard.Reason? = null) : LedgerError(message)

    /** The journal itself doesn't read cleanly (parse error, failed balance assertion, strict check). */
    class JournalInvalid(message: String, val file: String?, val line: Int?) : LedgerError(message)

    class Timeout(message: String) : LedgerError(message)

    /** hledger couldn't be started at all, for example a missing or blocked binary. */
    class EngineUnavailable(message: String, cause: Throwable? = null) : LedgerError(message) {
        init { if (cause != null) initCause(cause) }
    }

    class Failed(message: String) : LedgerError(message)
}

data class Health(
    val version: String,
    val files: List<String>,
    /** null when the journal reads cleanly. */
    val error: LedgerError.JournalInvalid?,
)

/** The six read operations of the spec, plus the strict check that guards every save. */
interface LedgerEngine {
    suspend fun health(): Health
    suspend fun recap(period: Period): Recap
    suspend fun transactions(query: String): List<Transaction>
    suspend fun register(account: String, query: String): List<RegisterRow>
    suspend fun accounts(): List<AccountInfo>
    suspend fun payees(): List<String>
    /** Runs `hledger -s check` on [journal] (which may be a candidate file) and returns the error, if any. */
    suspend fun check(journal: File, strict: Boolean = true): LedgerError.JournalInvalid?
    /** Reads [journal] with `print`, for verifying a candidate after writing it. */
    suspend fun printFile(journal: File, query: List<String> = emptyList()): List<Transaction>
    /** Forget cached answers, for example after a sync. */
    fun invalidate()
}

object HledgerErrors {
    // hledger: Error: /path/to/2026.journal:214:5:
    private val locRe = Regex("""(?:^|\s)((?:/|\./)?[^\s:]+\.(?:journal|j|hledger|ledger|timeclock|timedot|csv|prices?)):(\d+)(?::(\d+))?""")

    fun location(stderr: String): Pair<String?, Int?> {
        val m = locRe.find(stderr) ?: return null to null
        return m.groupValues[1] to m.groupValues[2].toIntOrNull()
    }

    /** hledger's message without the "hledger: Error:" prefix and without trailing blank lines. */
    fun clean(stderr: String): String =
        stderr.trim()
            .removePrefix("hledger: Error:").removePrefix("hledger:").removePrefix("Error:")
            .trim()
}

/**
 * Runs hledger on this phone. Every answer is hledger's: this class only builds argument lists and
 * reshapes JSON. Results are cached until any journal file changes.
 */
class LocalLedgerEngine(
    private val runner: HledgerRunner,
    private val journal: () -> File,
    private val timeoutMillis: Long = 20_000,
    maxParallel: Int = 2,
) : LedgerEngine {

    private val gate = Semaphore(maxParallel)
    private val cacheLock = Mutex()
    private var cacheKey: String? = null
    private val cache = HashMap<List<String>, String>()
    private var knownFiles: List<File> = emptyList()
    private var healthCache: Pair<String, Health>? = null

    private fun base(file: File = journal()) = listOf("--no-conf", "-f", file.absolutePath)

    /** Change times and sizes of every file hledger reads; any change clears the cache. */
    private fun stamp(): String {
        val files = knownFiles.ifEmpty { listOf(journal()) }
        return files.joinToString("|") { "${it.absolutePath}:${it.lastModified()}:${it.length()}" } + "|" + journal().absolutePath
    }

    override fun invalidate() {
        cacheKey = null
        cache.clear()
        healthCache = null
    }

    private suspend fun exec(args: List<String>): ProcessResult = gate.withPermit {
        withContext(Dispatchers.IO) {
            try {
                runner.run(args, timeoutMillis)
            } catch (e: TimeoutException) {
                throw LedgerError.Timeout(e.message ?: "hledger timed out")
            } catch (e: java.io.IOException) {
                throw LedgerError.EngineUnavailable("couldn't start hledger: ${e.message}", e)
            }
        }
    }

    /** Runs a read command, from the cache when nothing changed. Errors are sorted into journal or query problems. */
    private suspend fun read(args: List<String>, queryCommand: Boolean = true): String {
        val key = stamp()
        cacheLock.withLock {
            if (cacheKey != key) { cache.clear(); cacheKey = key }
            cache[args]?.let { return it }
        }
        val r = exec(base() + args)
        if (r.exitCode != 0) {
            val h = health()
            h.error?.let { throw it }
            val msg = HledgerErrors.clean(r.stderr).ifEmpty { "hledger exited with code ${r.exitCode}" }
            throw if (queryCommand) LedgerError.QueryInvalid(msg) else LedgerError.Failed(msg)
        }
        cacheLock.withLock { if (cacheKey == key) cache[args] = r.stdout }
        return r.stdout
    }

    private fun terms(query: String): List<String> = when (val q = QueryGuard.split(query)) {
        is QueryGuard.Result.Ok -> q.terms
        is QueryGuard.Result.Invalid -> throw LedgerError.QueryInvalid(
            when (q.reason) {
                QueryGuard.Reason.TooLong -> "the search is longer than ${QueryGuard.MAX_LENGTH} characters"
                QueryGuard.Reason.TooManyTerms -> "the search has more than ${QueryGuard.MAX_TERMS} terms"
                QueryGuard.Reason.UnclosedQuote -> "a quote in the search isn't closed"
                QueryGuard.Reason.LooksLikeOption -> "a search term can't start with -: ${q.detail}"
            },
            q.reason,
        )
    }

    override suspend fun health(): Health {
        // files first: it tells us which files to watch.
        val filesRun = exec(base() + listOf("files"))
        if (filesRun.exitCode == 0) {
            knownFiles = HledgerText.lines(filesRun.stdout).map { File(it) }
        }
        val key = stamp()
        healthCache?.let { (k, h) -> if (k == key) return h }
        val version = exec(listOf("--version")).let { HledgerText.version(it.stdout) }
        val error = check(journal(), strict = true)
        val files = if (filesRun.exitCode == 0) HledgerText.lines(filesRun.stdout) else listOf(journal().absolutePath)
        val h = Health(version, files, error)
        healthCache = key to h
        return h
    }

    override suspend fun check(journal: File, strict: Boolean): LedgerError.JournalInvalid? {
        val args = base(journal) + (if (strict) listOf("-s") else emptyList()) + listOf("check")
        val r = exec(args)
        if (r.exitCode == 0) return null
        val (file, line) = HledgerErrors.location(r.stderr)
        return LedgerError.JournalInvalid(HledgerErrors.clean(r.stderr).ifEmpty { "hledger check failed" }, file, line)
    }

    override suspend fun recap(period: Period): Recap = coroutineScope {
        // Balances as of today: postings dated after today are left out.
        val asOfToday = listOf("-e", "tomorrow")
        val tree = listOf("--tree", "--no-elide", "-O", "json")
        val bs = async { HledgerJson.compound(read(listOf("bs") + asOfToday + listOf("-O", "json"), false)) }
        val bse = async { HledgerJson.compound(read(listOf("bse") + asOfToday + tree, false)) }
        val inc = async { HledgerJson.compound(read(listOf("is") + period.args() + tree, false)) }
        Recap(netWorth = bs.await().total, balanceSheet = bse.await(), incomeStatement = inc.await())
    }

    override suspend fun transactions(query: String): List<Transaction> =
        HledgerJson.transactions(read(listOf("print", "-O", "json") + terms(query))).asReversed()

    override suspend fun register(account: String, query: String): List<RegisterRow> {
        // aregister takes the first account matching the pattern, and includes its subaccounts.
        val acct = "^" + QueryBuilder.escapeRegex(account) + "$"
        return HledgerJson.register(read(listOf("aregister", acct, "-O", "json") + terms(query))).asReversed()
    }

    override suspend fun accounts(): List<AccountInfo> =
        HledgerText.accounts(read(listOf("accounts", "--types"), false))

    override suspend fun payees(): List<String> = HledgerText.lines(read(listOf("payees"), false))

    override suspend fun printFile(journal: File, query: List<String>): List<Transaction> {
        val r = exec(base(journal) + listOf("print", "-O", "json") + query)
        if (r.exitCode != 0) throw LedgerError.Failed(HledgerErrors.clean(r.stderr))
        return HledgerJson.transactions(r.stdout)
    }
}
