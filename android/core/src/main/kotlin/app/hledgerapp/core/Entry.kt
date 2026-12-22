package app.hledgerapp.core

import java.time.LocalDate

/** One line of a new entry. A null amount is left blank for rledger to infer; at most one may be blank. */
data class DraftPosting(val account: String, val amount: Amount?)

/** What the add form stands for. The app writes it as beancount text; rledger decides whether it's valid. */
data class EntryDraft(
    val date: LocalDate,
    val status: Status = Status.Unmarked,
    val payee: String = "",
    val narration: String = "",
    /** Written as `#tag` on the first line. */
    val tags: List<String> = emptyList(),
    /** Written as `key: "value"` lines under the first line (the plugin's `jago: "<id>"`). */
    val meta: List<Pair<String, String>> = emptyList(),
    val postings: List<DraftPosting>,
)

/** Problems the form can name before rledger runs. Anything else is rledger's to judge. */
enum class DraftProblem { NoAmount, MissingAccount, SameAccount, TooFewPostings, TooManyBlanks, BadAccountName }

object JournalWriter {
    /** Each segment starts with a capital, as beancount needs: `expenses:food` is written `Expenses:Food`. */
    fun account(name: String): String = name.trim().split(":").joinToString(":") { it.replaceFirstChar(Char::uppercaseChar) }

    private val badAccount = Regex("""\s|[;"]""")

    /** A name that can't be written as an account: whitespace, `;` or `"`. One rule for postings and for declare. */
    fun badAccountName(name: String): Boolean = badAccount.containsMatchIn(name.trim())

    /** Metadata keys as beancount reads them (lower case start); any other key is left out of the entry. */
    val META_KEY = Regex("[a-z][A-Za-z0-9_-]*")

    fun problems(d: EntryDraft): List<DraftProblem> {
        val out = ArrayList<DraftProblem>()
        val ps = d.postings.filter { it.account.isNotBlank() || it.amount != null }
        if (ps.size < 2) out += DraftProblem.TooFewPostings
        if (ps.any { it.account.isBlank() }) out += DraftProblem.MissingAccount
        if (ps.any { it.account.isNotBlank() && badAccountName(it.account) }) out += DraftProblem.BadAccountName
        if (ps.none { it.amount != null && !it.amount.isZero }) out += DraftProblem.NoAmount
        if (ps.count { it.amount == null } > 1) out += DraftProblem.TooManyBlanks
        if (ps.size == 2 && ps[0].account.trim() == ps[1].account.trim() && ps[0].account.isNotBlank()) out += DraftProblem.SameAccount
        return out
    }

    /** A beancount string literal on one line, with quotes and backslashes escaped. */
    fun string(s: String): String =
        "\"" + s.replace(Regex("""\s+"""), " ").trim().replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /**
     * Beancount text: `2026-12-21 * "Payee" "Narration" #tag`, then postings indented by two spaces with the
     * amounts lined up. Unmarked entries get `*`, as beancount needs a flag.
     */
    fun render(d: EntryDraft): String {
        val head = buildString {
            append(d.date).append(if (d.status == Status.Pending) " !" else " *")
            append(' ').append(string(d.payee)).append(' ').append(string(d.narration))
            for (t in d.tags) {
                val tag = t.trim().replace(Regex("""[^A-Za-z0-9_/.-]+"""), "-")
                if (tag.isNotEmpty()) append(" #").append(tag)
            }
        }
        val ps = d.postings.filter { it.account.isNotBlank() }.map { it.copy(account = account(it.account)) }
        val width = (ps.maxOfOrNull { it.account.length } ?: 0) + 2
        val meta = d.meta.filter { (k, _) -> META_KEY.matches(k) }.map { (k, v) -> "  $k: ${string(v)}" }
        val lines = ps.map { p ->
            val acct = p.account
            if (p.amount == null) "  $acct" else "  " + acct.padEnd(width) + AmountFormat.journal(p.amount)
        }
        return (listOf(head) + meta + lines).joinToString("\n") + "\n"
    }

    /** Text to append to an existing file: one blank line between the file's last entry and the new one. */
    fun appendText(existing: String, entry: String): String {
        val sep = when {
            existing.isEmpty() -> ""
            existing.endsWith("\n\n") -> ""
            existing.endsWith("\n") -> "\n"
            else -> "\n\n"
        }
        return sep + entry
    }

    /** The line the new entry starts on, 1-based, once [appendText] is added to [existing]. */
    fun startLine(existing: String, entry: String): Int {
        val prefix = existing + appendText(existing, entry).removeSuffix(entry)
        return prefix.count { it == '\n' } + 1
    }
}
