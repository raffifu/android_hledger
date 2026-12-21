package app.hledgerapp.model

import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountFormat
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.core.DraftPosting
import app.hledgerapp.core.EntryDraft
import app.hledgerapp.core.GitSync
import app.hledgerapp.core.JournalWriter
import app.hledgerapp.core.LedgerEngine
import app.hledgerapp.core.LedgerError
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import java.util.Currency
import java.util.Locale

enum class SetupStep { Currency, Accounts, Balances, Review }

/** One row of the accounts step. [name] is renamable; unticked rows are kept in the list but not written. */
data class SetupAccount(val name: String, val enabled: Boolean = true) {
    /** Only the first part decides the group on screen and whether the account can have an opening balance. */
    val root: String get() = name.substringBefore(':')
}

sealed interface SetupProblem {
    data object BadCurrency : SetupProblem
    data object NoAccounts : SetupProblem
    data class BadAccount(val name: String) : SetupProblem
    data class DuplicateAccount(val name: String) : SetupProblem
    data class BadBalance(val account: String) : SetupProblem
}

/** Currencies to pick from: the common ones first, then every ISO code java.util.Currency knows. */
object SetupCurrencies {
    val common = listOf("IDR", "USD", "EUR", "SGD", "MYR", "JPY", "GBP", "AUD")
    fun all(): List<String> = (common + Currency.getAvailableCurrencies().map { it.currencyCode }.sorted()).distinct()
    /** Matches the code or the currency's name in [locale]; blank query lists everything. */
    fun search(q: String, locale: Locale = Locale.getDefault()): List<String> {
        val t = q.trim()
        return all().filter { t.isEmpty() || it.contains(t, true) || Currency.getInstance(it).getDisplayName(locale).contains(t, true) }
    }
    /** How 45000 reads in [code], for the preview under each currency. */
    fun preview(code: String, locale: Locale = Locale.getDefault()): String =
        AmountFormat.format(Amount(code, BigDecimal("45000")), locale = locale)
}

/**
 * Everything the setup wizard collects, as a plain value: screens edit it with the `with`/`next` functions and
 * show [text] on the review step. Nothing here touches disk; [SetupWriter] does that.
 */
data class SetupDraft(
    val currency: String = "IDR",
    val accounts: List<SetupAccount> = presets,
    /** What was typed per account name, in the phone's number style. Blank means none. */
    val balances: Map<String, String> = emptyMap(),
    val step: SetupStep = SetupStep.Currency,
) {
    companion object {
        const val EQUITY = "Equity:Opening-Balances"
        val presets = listOf(
            SetupAccount("Assets:Cash"), SetupAccount("Assets:Bank"),
            SetupAccount("Expenses:Food"), SetupAccount("Expenses:Transport"),
            SetupAccount("Expenses:Shopping", enabled = false), SetupAccount("Expenses:Bills"),
            SetupAccount("Income:Salary"),
        )
        private val currencyCode = Regex("[A-Z]{3}")
        private val accountName = Regex("(Assets|Liabilities|Income|Expenses)(:[A-Z0-9][A-Za-z0-9-]*)+")
    }

    fun withCurrency(code: String) = copy(currency = code.trim().uppercase())
    fun toggled(i: Int) = copy(accounts = accounts.mapIndexed { j, a -> if (i == j) a.copy(enabled = !a.enabled) else a })
    fun renamed(i: Int, name: String) = copy(accounts = accounts.mapIndexed { j, a -> if (i == j) a.copy(name = name.trim()) else a })
    fun added(name: String) = copy(accounts = accounts + SetupAccount(name.trim()))
    fun withBalance(account: String, typed: String) = copy(balances = balances + (account to typed))
    fun next() = copy(step = SetupStep.entries.getOrElse(step.ordinal + 1) { step })
    fun back() = copy(step = SetupStep.entries.getOrElse(step.ordinal - 1) { step })

    /** The accounts that will be written, without Equity:Opening-Balances (always written, last). */
    val chosen: List<String> get() = accounts.filter { it.enabled }.map { it.name }.filter { it != EQUITY }
    /** Opening balances are asked for asset accounts only. */
    val balanceAccounts: List<String> get() = chosen.filter { it.startsWith("Assets:") }

    /** Problems with the current answers; empty means the draft can be written. The engine still has the last word. */
    fun problems(locale: Locale = Locale.getDefault()): List<SetupProblem> {
        val out = ArrayList<SetupProblem>()
        if (!currencyCode.matches(currency)) out += SetupProblem.BadCurrency
        if (chosen.isEmpty()) out += SetupProblem.NoAccounts
        chosen.filterNot { accountName.matches(it) }.forEach { out += SetupProblem.BadAccount(it) }
        chosen.groupingBy { it }.eachCount().filter { it.value > 1 }.keys.forEach { out += SetupProblem.DuplicateAccount(it) }
        balanceAccounts.filter { balance(it, locale) == null && balances[it].orEmpty().isNotBlank() }.forEach { out += SetupProblem.BadBalance(it) }
        return out
    }

    private fun balance(account: String, locale: Locale): BigDecimal? =
        balances[account]?.takeIf { it.isNotBlank() }?.let { AmountFormat.parseInput(it, AmountStyle.of(locale)) }

    /** The exact starter file: option, open lines, and one opening-balances entry dated [today] when any balance was typed. */
    fun text(today: LocalDate, locale: Locale = Locale.getDefault()): String {
        val b = StringBuilder("option \"operating_currency\" \"$currency\"\n\n")
        for (a in chosen + EQUITY) b.append("2000-01-01 open ").append(a).append('\n')
        val postings = balanceAccounts.mapNotNull { a -> balance(a, locale)?.takeIf { it.signum() != 0 }?.let { DraftPosting(a, Amount(currency, it)) } }
        if (postings.isNotEmpty()) {
            b.append('\n').append(JournalWriter.render(EntryDraft(today, payee = "", narration = "Opening balances", postings = postings + DraftPosting(EQUITY, null))))
        }
        return b.toString()
    }
}

sealed interface SetupResult {
    /** [pushed] is null outside git; false with [pushError] when the commit failed or is local only. */
    data class Created(val text: String, val pushed: Boolean? = null, val pushError: String? = null) : SetupResult
    /** The file already has content: the wizard never overwrites it. */
    data object NotEmpty : SetupResult
    data class Incomplete(val problems: List<SetupProblem>) : SetupResult
    /** rledger refused the starter text; nothing was written. */
    data class Rejected(val error: LedgerError.JournalInvalid) : SetupResult
}

object SetupWriter {
    /** True when there is no main file or it holds only whitespace: the only time the wizard may run. */
    fun needed(main: File): Boolean = !main.exists() || main.readText().isBlank()

    /**
     * Writes the starter journal at [main] (under [root]) after rledger has checked it. In git mode ([git] not null)
     * also writes .gitattributes, commits "Start journal" and pushes; a failed push leaves the commit for the next sync.
     */
    suspend fun create(
        draft: SetupDraft, today: LocalDate, root: File, mainFile: String, engine: LedgerEngine, git: GitSync? = null,
        locale: Locale = Locale.getDefault(),
    ): SetupResult {
        val main = File(root, mainFile)
        if (!needed(main)) return SetupResult.NotEmpty
        val problems = draft.problems(locale)
        if (problems.isNotEmpty()) return SetupResult.Incomplete(problems)
        val text = draft.text(today, locale)
        main.absoluteFile.parentFile.mkdirs()
        val candidate = File(main.parentFile, main.name + ".new")
        try {
            candidate.writeText(text)
            engine.check(candidate)?.let { return SetupResult.Rejected(it) }
            Files.move(candidate.toPath(), main.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            candidate.delete()
        }
        engine.invalidate()
        if (git == null) return SetupResult.Created(text)
        val attrs = File(root, ".gitattributes")
        // The same extensions GitSync treats as journals.
        val old = if (attrs.exists()) attrs.readText() else ""
        val missing = listOf("*.beancount merge=union", "*.bean merge=union").filter { it !in old.lines() }
        if (missing.isNotEmpty()) attrs.writeText(old + (if (old.isEmpty() || old.endsWith("\n")) "" else "\n") + missing.joinToString("") { it + "\n" })
        // The journal stays written when the commit fails; say so, and the normal sync can commit it later.
        val commit = runCatching { git.commit(listOf(mainFile, ".gitattributes"), "Start journal") }
        if (commit.getOrNull() != true) {
            return SetupResult.Created(text, false, "couldn't commit the journal: " + (commit.exceptionOrNull()?.message ?: "nothing to commit"))
        }
        // shortcut: a push error is reported, not retried; the commit is ahead and the normal sync pushes it later.
        val push = runCatching { git.push() }
        val pushed = push.getOrNull()?.let { it is GitSync.PushResult.Pushed }
        return SetupResult.Created(text, pushed == true, if (pushed == true) null else (push.exceptionOrNull()?.message ?: push.getOrNull().toString()))
    }
}
