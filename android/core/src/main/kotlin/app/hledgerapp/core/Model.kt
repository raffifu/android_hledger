package app.hledgerapp.core

import java.time.LocalDate

enum class Status(val mark: String) {
    Unmarked(""), Pending("!"), Cleared("*");

    companion object {
        fun fromJson(s: String?): Status = when (s) {
            "Cleared" -> Cleared
            "Pending" -> Pending
            else -> Unmarked
        }
    }
}

/** hledger's account types: Asset, Liability, Equity, Revenue, Expense, plus Cash and Conversion subtypes. */
enum class AccountType(val code: String) {
    Asset("A"), Liability("L"), Equity("E"), Revenue("R"), Expense("X"), Cash("C"), Conversion("V");

    /** Cash is an asset, Conversion an equity, for grouping. */
    val group: AccountType
        get() = when (this) {
            Cash -> Asset
            Conversion -> Equity
            else -> this
        }

    companion object {
        fun fromCode(code: String): AccountType? = entries.firstOrNull { it.code == code.trim() }
    }
}

data class Posting(
    val account: String,
    val amounts: MixedAmount,
    val status: Status = Status.Unmarked,
    val comment: String = "",
    val tags: List<Pair<String, String>> = emptyList(),
    /** false for (virtual) and [balanced virtual] postings. */
    val real: Boolean = true,
    val balanceAssertion: Amount? = null,
)

data class SourcePos(val file: String, val line: Int)

data class Transaction(
    val index: Int,
    val date: LocalDate,
    val date2: LocalDate?,
    val status: Status,
    val code: String,
    val description: String,
    val comment: String,
    val tags: List<Pair<String, String>>,
    val postings: List<Posting>,
    val start: SourcePos?,
    val end: SourcePos?,
) {
    /** hledger splits a description at the first | into payee and note. */
    val payee: String get() = description.substringBefore('|').trim()
    val note: String get() = if (description.contains('|')) description.substringAfter('|').trim() else ""

    /** Tags as written on the transaction itself, without the ones hledger copies from account declarations. */
    val ownTags: List<Pair<String, String>> get() = tags
}

data class AccountInfo(val name: String, val type: AccountType?) {
    val leaf: String get() = name.substringAfterLast(':')
}

/** A row of a balance report: one account and its balance, both exactly as hledger computed them. */
data class BalanceRow(val account: String, val balance: MixedAmount)

data class Subreport(
    val title: String,
    /** hledger's flag: true when this section adds to the report total (Assets, Revenues). */
    val increasesTotal: Boolean,
    val rows: List<BalanceRow>,
    val total: MixedAmount,
)

/** hledger's compound reports: balancesheet, balancesheetequity, incomestatement. */
data class CompoundReport(
    val title: String,
    val start: LocalDate?,
    val end: LocalDate?,
    val subreports: List<Subreport>,
    val total: MixedAmount,
)

/** One row of `hledger aregister`: a transaction touching the account, the change to it, and the running balance. */
data class RegisterRow(
    val transaction: Transaction,
    val otherAccounts: List<String>,
    val change: MixedAmount,
    val balance: MixedAmount,
)

/** The accounts screen's data: net worth from `bs`, the balance sheet tree from `bse`, revenue and expenses from `is`. */
data class Recap(
    val netWorth: MixedAmount,
    val balanceSheet: CompoundReport,
    val incomeStatement: CompoundReport,
)

sealed interface Period {
    data object ThisMonth : Period
    data object ThisYear : Period
    data object AllTime : Period
    /** start inclusive, end exclusive, as hledger's date:START..END */
    data class Custom(val start: LocalDate, val end: LocalDate) : Period

    /** The period as a BQL condition on a posting's or entry's date. today() is rledger's, in the runner's time zone. */
    fun bql(): String = when (this) {
        ThisMonth -> "year(date) = year(today()) AND month(date) = month(today())"
        ThisYear -> "year(date) = year(today())"
        AllTime -> "TRUE"
        is Custom -> "date >= $start AND date < $end"
    }
}
