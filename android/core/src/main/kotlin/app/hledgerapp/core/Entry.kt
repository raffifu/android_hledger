package app.hledgerapp.core

import java.math.BigDecimal
import java.time.LocalDate

/** One line of a new entry. A null amount is left blank for hledger to infer; at most one may be blank. */
data class DraftPosting(val account: String, val amount: Amount?)

/** What the add form stands for. The app writes it as journal text; hledger decides whether it's valid. */
data class EntryDraft(
    val date: LocalDate,
    val status: Status = Status.Unmarked,
    val code: String = "",
    val description: String = "",
    /** Free text after ";" on the first line; "trip: bandung" makes a tag. */
    val comment: String = "",
    val postings: List<DraftPosting>,
)

/** Problems the form can name before hledger runs. Anything else is hledger's to judge. */
enum class DraftProblem { NoAmount, MissingAccount, SameAccount, TooFewPostings, TooManyBlanks, BadAccountName }

object JournalWriter {
    private val badAccount = Regex("""\s{2,}|\t|[;\n\r]""")

    fun problems(d: EntryDraft): List<DraftProblem> {
        val out = ArrayList<DraftProblem>()
        val ps = d.postings.filter { it.account.isNotBlank() || it.amount != null }
        if (ps.size < 2) out += DraftProblem.TooFewPostings
        if (ps.any { it.account.isBlank() }) out += DraftProblem.MissingAccount
        if (ps.any { it.account.isNotBlank() && badAccount.containsMatchIn(it.account.trim()) }) out += DraftProblem.BadAccountName
        if (ps.none { it.amount != null && !it.amount.isZero }) out += DraftProblem.NoAmount
        if (ps.count { it.amount == null } > 1) out += DraftProblem.TooManyBlanks
        if (ps.size == 2 && ps[0].account.trim() == ps[1].account.trim() && ps[0].account.isNotBlank()) out += DraftProblem.SameAccount
        return out
    }

    private fun oneLine(s: String) = s.replace(Regex("""[\r\n\t]+"""), " ").trim()

    /**
     * Journal text in the usual hledger layout: four spaces of indent, at least two spaces before each
     * amount, amounts lined up. The description can't hold ";" (hledger would read the rest as a comment),
     * so it is moved into the comment.
     */
    fun render(d: EntryDraft): String {
        val desc = oneLine(d.description)
        val (descText, descComment) = if (desc.contains(';')) desc.substringBefore(';').trim() to desc.substringAfter(';').trim() else desc to ""
        val comment = listOf(descComment, oneLine(d.comment)).filter { it.isNotEmpty() }.joinToString(", ")
        val head = buildString {
            append(d.date.toString())
            if (d.status != Status.Unmarked) append(' ').append(d.status.mark)
            if (d.code.isNotBlank()) append(" (").append(oneLine(d.code).replace(")", "")).append(')')
            if (descText.isNotEmpty()) append(' ').append(descText)
            if (comment.isNotEmpty()) append("  ; ").append(comment)
        }
        val ps = d.postings.filter { it.account.isNotBlank() }
        val width = maxOf(28, (ps.maxOfOrNull { it.account.trim().length } ?: 0) + 2)
        val lines = ps.map { p ->
            val acct = p.account.trim()
            if (p.amount == null) "    $acct" else "    " + acct.padEnd(width) + AmountFormat.journal(p.amount)
        }
        return (listOf(head) + lines).joinToString("\n") + "\n"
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

    /** True when hledger read back the amounts we meant to write, in the same order. */
    fun sameAmounts(draft: EntryDraft, read: Transaction): Boolean {
        val wanted = draft.postings.filter { it.account.isNotBlank() }
        if (wanted.size != read.postings.size) return false
        return wanted.zip(read.postings).all { (w, r) ->
            w.account.trim() == r.account &&
                (w.amount == null || (r.amounts.size == 1 && r.amounts[0].commodity == w.amount.commodity &&
                    r.amounts[0].quantity.compareTo(w.amount.quantity) == 0))
        }
    }

    fun amount(commodity: String, quantity: BigDecimal, style: AmountStyle) = Amount(commodity, quantity, style)
}
