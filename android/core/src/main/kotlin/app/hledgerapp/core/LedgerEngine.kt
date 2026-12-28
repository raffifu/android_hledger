package app.hledgerapp.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

/** What went wrong, in terms the screens can act on. rledger's own message is kept word for word. */
sealed class LedgerError(message: String) : Exception(message) {
    /** The search box text: rledger couldn't read it, or the guard refused it. */
    class QueryInvalid(message: String, val reason: QueryGuard.Reason? = null) : LedgerError(message)

    /** The journal itself doesn't read cleanly (parse error, unbalanced entry, undeclared account, failed balance assertion). */
    class JournalInvalid(message: String, val file: String?, val line: Int?) : LedgerError(message)

    class Timeout(message: String) : LedgerError(message)

    /** rledger couldn't be started at all, for example a missing or blocked binary. */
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

/** The six read operations of the spec, plus the check that guards every save. */
interface LedgerEngine {
    suspend fun health(): Health
    suspend fun recap(period: Period): Recap
    suspend fun transactions(query: String): List<Transaction>
    suspend fun register(account: String, query: String): List<RegisterRow>
    suspend fun accounts(): List<AccountInfo>
    suspend fun payees(): List<String>
    /** How many postings each account has in the whole journal, for sorting the account picker. */
    suspend fun accountUsage(): Map<String, Int> = emptyMap()
    /** Transactions carrying metadata [key] (a plugin's id), with the metadata in their tags. */
    suspend fun withMeta(key: String): List<Transaction>
    /** Runs `rledger check` on [journal] (which may be a candidate file) and returns the error, if any. Beancount is always strict. */
    suspend fun check(journal: File): LedgerError.JournalInvalid?
    /** Forget cached answers, for example after a sync. */
    fun invalidate()
}

object LedgerErrors {
    /** The engine's message without an "Error:" prefix and without trailing blank lines. */
    fun clean(stderr: String): String =
        stderr.trim()
            .removePrefix("rledger: Error:").removePrefix("rledger:").removePrefix("error:").removePrefix("Error:")
            .trim()
}

/** Reads `rledger check -f json` output. */
object RledgerJson {
    private val json = Json { ignoreUnknownKeys = true }

    /** The first error's file and line, with every error message; null when there is no error. */
    fun checkError(stdout: String): LedgerError.JournalInvalid? {
        val errors = json.parseToJsonElement(stdout).jsonObject["diagnostics"]!!.jsonArray
            .map { it.jsonObject }
            .filter { it["severity"]?.jsonPrimitive?.contentOrNull == "error" }
        val first = errors.firstOrNull() ?: return null
        return LedgerError.JournalInvalid(
            errors.joinToString("\n") { it["message"]!!.jsonPrimitive.content },
            first["file"]?.jsonPrimitive?.contentOrNull,
            first["line"]?.jsonPrimitive?.intOrNull,
        )
    }
}

/**
 * Runs rledger on this phone. Every answer is rledger's: this class only builds argument lists and
 * reshapes JSON. Results are cached until any journal file changes.
 */
class LocalLedgerEngine(
    private val runner: LedgerRunner,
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
    /** The binary never changes while the app runs, so `--version` runs once. */
    private var cachedVersion: String? = null

    /** Runs a BQL query on [file] with JSON output. `-q` keeps validation errors out of stderr; check reports them. */
    private fun queryArgs(bql: String, file: File = journal()) = listOf("query", "-q", "-f", "json", file.absolutePath, bql)

    /** Change times and sizes of every file rledger reads; any change clears the cache. */
    private fun stamp(): String {
        val files = knownFiles.ifEmpty { listOf(journal()) }
        return files.joinToString("|") { "${it.absolutePath}:${it.lastModified()}:${it.length()}" } + "|" + journal().absolutePath
    }

    override fun invalidate() {
        cacheKey = null
        cache.clear()
        healthCache = null
    }

    /**
     * Runs rledger off the main thread. With [interruptible], cancelling the caller (a screen starting a newer
     * load) stops the rledger process too, so it doesn't keep one of the [gate]'s permits busy. Checks and
     * saves are never interrupted.
     */
    private suspend fun exec(args: List<String>, interruptible: Boolean = false): ProcessResult = gate.withPermit {
        val block = {
            try {
                runner.run(args, timeoutMillis)
            } catch (e: TimeoutException) {
                throw LedgerError.Timeout(e.message ?: "rledger timed out")
            } catch (e: java.io.IOException) {
                throw LedgerError.EngineUnavailable("couldn't start rledger: ${e.message}", e)
            }
        }
        if (interruptible) runInterruptible(Dispatchers.IO) { block() } else withContext(Dispatchers.IO) { block() }
    }

    /** rledger's JSON can be the whole journal; reading it on the main thread would freeze the screen. */
    private suspend fun <T> parse(f: () -> T): T = withContext(Dispatchers.Default) { f() }

    /** Runs a BQL query, from the cache when nothing changed. Errors are sorted into journal or query problems. */
    private suspend fun read(bql: String, queryCommand: Boolean = true): String {
        val key = stamp()
        val args = queryArgs(bql)
        cacheLock.withLock {
            if (cacheKey != key) { cache.clear(); cacheKey = key }
            cache[args]?.let { return it }
        }
        val r = exec(args, interruptible = true)
        if (r.exitCode != 0) {
            val h = health()
            h.error?.let { throw it }
            val msg = LedgerErrors.clean(r.stderr).ifEmpty { "rledger exited with code ${r.exitCode}" }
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
        // Nothing changed since the last check: no rledger run at all. A changed include line changes the
        // main file, so the stamp also catches a new or removed file.
        healthCache?.let { (k, h) -> if (k == stamp()) return h }
        // files first: it tells us which files to watch.
        // shortcut: an included file with no entries (only options or comments) is not listed; fine for change watching.
        val filesRun = exec(listOf("query", "-q", "-f", "json", journal().absolutePath, "SELECT DISTINCT filename FROM #entries"))
        val files = (listOf(journal().absolutePath) + if (filesRun.exitCode == 0) BqlJson.column(filesRun.stdout) else emptyList()).distinct()
        knownFiles = files.map { File(it) }
        val key = stamp()
        healthCache?.let { (k, h) -> if (k == key) return h }
        // rledger --version prints "rledger 0.25.0".
        val version = cachedVersion ?: exec(listOf("--version")).stdout.trim().removePrefix("rledger").trim().also { cachedVersion = it }
        val error = check(journal())
        val h = Health(version, files, error)
        healthCache = key to h
        return h
    }

    override suspend fun check(journal: File): LedgerError.JournalInvalid? {
        val r = exec(listOf("check", "-f", "json", journal.absolutePath))
        if (r.exitCode == 0) return null
        // Exit 2 (file not found) prints plain text, not JSON.
        val parsed = runCatching { RledgerJson.checkError(r.stdout) }.getOrNull()
        return parsed ?: LedgerError.JournalInvalid(
            LedgerErrors.clean(r.stderr.ifBlank { r.stdout }).ifEmpty { "rledger check failed with code ${r.exitCode}" },
            journal.absolutePath, null,
        )
    }

    /** The search as a BQL condition on entries, or null for everything. */
    private suspend fun condition(query: String): String? {
        val raw = query.trim()
        // `where ...` is raw BQL on purpose: it can only filter, since rledger query never writes.
        if (raw.startsWith("where ", ignoreCase = true)) {
            if (raw.length > QueryGuard.MAX_LENGTH) throw LedgerError.QueryInvalid("the search is longer than ${QueryGuard.MAX_LENGTH} characters", QueryGuard.Reason.TooLong)
            val body = raw.substring(6).trim()
            if (!Bql.balanced(body)) throw LedgerError.QueryInvalid("the parentheses in the where search don't match")
            return body.ifEmpty { null }
        }
        return terms(query).map { t ->
            dateCondition(t) ?: amountCondition(t) ?: Bql.term(t)
                ?: throw LedgerError.QueryInvalid("\"${t.substringBefore(':')}:\" isn't a search term: use desc:, payee:, acct:, tag:, date:, amt: or status:, or start with where")
        }.joinToString(" AND ").ifEmpty { null }
    }

    /** `amt:N`: entries with a posting of at least N (either sign). BQL can't filter entries by posting amounts, so the matching ids are looked up first.
     *  shortcut: the ids go into the query text, fine for a personal journal, not for a huge match. */
    private suspend fun amountCondition(term: String): String? {
        if (!term.startsWith("amt:")) return null
        val n = Bql.amount(term.removePrefix("amt:"))
        val ids = BqlJson.column(read("SELECT DISTINCT id FROM #postings WHERE abs(number(position)) >= $n", false))
        return if (ids.isEmpty()) "id = -1" else "id IN (${ids.joinToString(",")})"
    }

    private fun dateCondition(term: String): String? {
        if (!term.startsWith("date:")) return null
        val v = term.removePrefix("date:")
        fun d(s: String) = runCatching { java.time.LocalDate.parse(s) }.getOrNull()
            ?: throw LedgerError.QueryInvalid("\"$s\" in \"$term\" isn't a date like 2026-12-21")
        return when {
            v == "today" -> "date = today()"
            v == "thismonth" -> Period.ThisMonth.bql()
            v == "thisyear" -> Period.ThisYear.bql()
            ".." in v -> {
                val (from, to) = v.split("..", limit = 2)
                listOfNotNull(from.ifEmpty { null }?.let { "date >= ${d(it)}" }, to.ifEmpty { null }?.let { "date < ${d(it)}" })
                    .joinToString(" AND ").ifEmpty { "TRUE" }
            }
            else -> "date = ${d(v)}"
        }
    }

    private fun entriesBql(cond: String?) =
        "SELECT id, date, flag, payee, narration, tags, filename, lineno, meta FROM #entries WHERE type = 'transaction'" +
            (cond?.let { " AND ($it)" } ?: "")

    private fun postingsBql(cond: String?) = "SELECT id, account, position, lineno" + (cond?.let { " FROM $it" } ?: "")

    /** Whole transactions matching [cond], in ledger order: headers and postings in two queries run side by side. */
    private suspend fun transactionsWhere(cond: String?): List<Transaction> = coroutineScope {
        val entries = async { read(entriesBql(cond)) }
        val postings = async { read(postingsBql(cond)) }
        val (e, p) = entries.await() to postings.await()
        parse { BqlJson.transactions(e, p) }
    }

    override suspend fun recap(period: Period): Recap {
        // Balance sheet accounts as of today; income and expenses for the period. One query for both.
        val bql = "SELECT account, sum(position) AS total WHERE " +
            "(account ~ '^(Assets|Liabilities|Equity)(:|$)' AND date <= today()) OR " +
            "(account ~ '^(Income|Expenses)(:|$)' AND (${period.bql()})) GROUP BY account"
        val custom = period as? Period.Custom
        return read(bql, false).let { parse { BqlJson.recap(it, custom?.start, custom?.end) } }
    }

    override suspend fun transactions(query: String): List<Transaction> = transactionsWhere(condition(query)).asReversed()

    override suspend fun register(account: String, query: String): List<RegisterRow> {
        // The account and its subaccounts, like an account register.
        val re = "^" + QueryBuilder.escapeRegex(account) + "(:|$)"
        val cond = condition(query)
        val txns = transactionsWhere(listOfNotNull(cond?.let { "($it)" }, "has_account(${Bql.literal(re)})").joinToString(" AND "))
        // shortcut: with a date filter the running balance starts at zero on the first row shown, not at the account's earlier balance.
        val bql = "SELECT id, position, balance" + (cond?.let { " FROM $it" } ?: "") + " WHERE account ~ ${Bql.literal(re)}"
        val rx = Regex(re)
        return read(bql).let { parse { BqlJson.register(it, txns) { a -> rx.containsMatchIn(a) } }.asReversed() }
    }

    override suspend fun withMeta(key: String): List<Transaction> {
        require(JournalWriter.META_KEY.matches(key)) { "bad metadata key $key" }
        return transactionsWhere("entry_meta('$key') IS NOT NULL").asReversed()
    }

    override suspend fun accounts(): List<AccountInfo> =
        read("SELECT account FROM #accounts", false).let { parse { BqlJson.accounts(it) } }

    override suspend fun accountUsage(): Map<String, Int> =
        read("SELECT account, count(*) AS n FROM #postings GROUP BY account", false).let { parse { BqlJson.usage(it) } }

    override suspend fun payees(): List<String> =
        BqlJson.column(read("SELECT DISTINCT payee FROM #transactions WHERE payee IS NOT NULL ORDER BY payee", false))
}
