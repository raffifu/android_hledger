package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.AccountType
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountFormat
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.core.DraftPosting
import app.hledgerapp.core.DraftProblem
import app.hledgerapp.core.EntryDraft
import app.hledgerapp.core.JournalWriter
import app.hledgerapp.core.Status
import app.hledgerapp.core.Transaction
import java.math.BigDecimal
import java.time.LocalDate

/** Plugin entries (Jago) are always Rupiah, whatever the journal's main currency. */
const val PLUGIN_COMMODITY = "IDR"

enum class DateChoice { Today, Yesterday, Pick }

data class SplitLine(val account: String = "", val amount: String = "")

/** Chip choices for the simple form, from the journal's own accounts, most used first. */
data class Chip(val label: String, val account: String)

/**
 * The add screen as data, following the mockup: kind, amount, two chip rows, an optional description,
 * date chips, and More options (status, note, split, journal text).
 */
data class AddForm(
    val kind: TxnKind = TxnKind.Spending,
    /** Digits only, as typed: "45000". */
    val amount: String = "",
    /** Spent on / Received for / Moved to */
    val category: String = "",
    /** Paid from / Into / From */
    val account: String = "",
    val otherOpen: Boolean = false,
    val otherText: String = "",
    val description: String = "",
    val date: DateChoice = DateChoice.Today,
    val customDate: LocalDate? = null,
    val status: Status = Status.Unmarked,
    val note: String = "",
    val moreOpen: Boolean = false,
    val split: Boolean = false,
    val lines: List<SplitLine> = emptyList(),
    /** Metadata lines kept from a plugin proposal, so a save from the Add screen is still recognised. */
    val meta: List<Pair<String, String>> = emptyList(),
) {
    fun date(today: LocalDate): LocalDate = when (date) {
        DateChoice.Today -> today
        DateChoice.Yesterday -> today.minusDays(1)
        DateChoice.Pick -> customDate ?: today
    }

    /** The commodity this form writes: a form carrying plugin metadata is a plugin entry. */
    fun commodity(main: String): String = if (meta.isEmpty()) main else PLUGIN_COMMODITY

    fun amountValue(): BigDecimal? = amount.filter { it.isDigit() }.trimStart('0').ifEmpty { null }?.let { BigDecimal(it) }

    /** The postings this form stands for. In the simple form the second line is left for rledger to fill. */
    fun draft(today: LocalDate, commodity: String, style: AmountStyle): EntryDraft {
        val amt = amountValue()?.let { Amount(commodity, it, style) }
        val postings = if (split) {
            lines.mapIndexed { i, l ->
                val a = if (i == 0) amt else AmountFormat.parseInput(l.amount, style)?.let { Amount(commodity, it, style) }
                DraftPosting(l.account.trim(), a)
            }
        } else when (kind) {
            TxnKind.Income -> listOf(DraftPosting(account, amt), DraftPosting(category, null))
            else -> listOf(DraftPosting(category, amt), DraftPosting(account, null))
        }
        return EntryDraft(date(today), status, description.trim(), note.trim(), meta = meta, postings = postings)
    }

    fun problems(today: LocalDate, commodity: String, style: AmountStyle): List<DraftProblem> {
        if (amountValue() == null) return listOf(DraftProblem.NoAmount)
        val d = draft(today, commodity, style)
        return JournalWriter.problems(d)
    }

    fun preview(today: LocalDate, commodity: String, style: AmountStyle): String = JournalWriter.render(draft(today, commodity, style))

    fun startSplit(): AddForm = copy(
        split = true,
        lines = when (kind) {
            TxnKind.Income -> listOf(SplitLine(account), SplitLine(category))
            else -> listOf(SplitLine(category), SplitLine(account))
        },
    )
}

object AddChoices {
    /** Accounts used most in recent transactions, by type, with a label for the chip. */
    fun ranked(recent: List<Transaction>, known: List<AccountInfo>, types: Set<AccountType>, limit: Int = 6): List<Chip> {
        val counts = LinkedHashMap<String, Int>()
        for (t in recent) for (p in t.postings) {
            val ty = TxnView.postingType(p, known) ?: continue
            if (ty in types) counts[p.account] = (counts[p.account] ?: 0) + 1
        }
        val used = counts.entries.sortedByDescending { it.value }.map { it.key }
        val declared = known.filter { a -> (a.type?.group ?: Accounts.typeOf(a.name, known)) in types }
            .map { it.name }
            // only leaves: an account that is a parent of another isn't usually posted to
            .let { names -> names.filter { n -> names.none { it.startsWith("$n:") } } }
        val names = (used + declared).distinct().take(limit)
        return label(names)
    }

    /** Leaf names, or the last two parts where two leaves share a name ("bca" and "bca"). */
    fun label(names: List<String>): List<Chip> {
        val leafCount = names.groupingBy { it.substringAfterLast(':') }.eachCount()
        return names.map { n ->
            val leaf = n.substringAfterLast(':')
            val text = if ((leafCount[leaf] ?: 0) > 1) Accounts.short(n).replace(':', ' ') else leaf
            Chip(text.replace('-', ' ').replace('_', ' ').replaceFirstChar { it.titlecase() }, n)
        }
    }

    fun categoryTypes(kind: TxnKind): Set<AccountType> = when (kind) {
        TxnKind.Spending -> setOf(AccountType.Expense)
        TxnKind.Income -> setOf(AccountType.Revenue)
        TxnKind.Transfer -> setOf(AccountType.Asset, AccountType.Liability)
    }

    val moneyTypes = setOf(AccountType.Asset, AccountType.Liability)

    /** "Other" search: every declared account of the kind's type containing the text. */
    fun search(known: List<AccountInfo>, kind: TxnKind, text: String, limit: Int = 6): List<String> {
        val types = categoryTypes(kind)
        val q = text.trim().lowercase()
        return known.map { it.name }
            .filter { (Accounts.typeOf(it, known)) in types }
            .filter { q.isEmpty() || it.lowercase().contains(q) }
            .take(limit)
    }

    /** Recent payees with what was used last time, newest first; picking one fills kind and accounts. */
    data class Remembered(val payee: String, val kind: TxnKind, val category: String, val account: String)

    fun payees(recent: List<Transaction>, known: List<AccountInfo>, typed: String, limit: Int = 4): List<Remembered> {
        val q = typed.trim().lowercase()
        val seen = HashSet<String>()
        val out = ArrayList<Remembered>()
        for (t in recent) {
            val p = t.payee
            if (p.isBlank() || !seen.add(p.lowercase())) continue
            if (q.isNotEmpty() && (!p.lowercase().contains(q) || p.lowercase() == q)) continue
            val s = TxnView.summarize(t, known)
            val lead = s.lead?.account ?: continue
            val other = s.other?.account ?: continue
            out += when (s.kind) {
                TxnKind.Income -> Remembered(p, s.kind, other, lead)
                else -> Remembered(p, s.kind, lead, other)
            }
            if (out.size >= limit) break
        }
        return out
    }
}
