package app.hledgerapp.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Reads `rledger query -f json` output: `{"columns": [...], "rows": [[...], ...]}`. Only reshapes it: every
 * number is the exact decimal string rledger printed. Columns are found by name, so their order doesn't matter.
 */
object BqlJson {
    private val json = Json { ignoreUnknownKeys = true }

    class FormatException(message: String) : Exception(message)

    /** One result row; [get] looks a column up by its name or alias. */
    class Row(private val columns: Map<String, Int>, private val values: JsonArray) {
        operator fun get(column: String): JsonElement? = columns[column]?.let { values.getOrNull(it) }?.takeIf { it !is JsonNull }
        fun str(column: String): String? = (get(column) as? JsonPrimitive)?.contentOrNull
        fun int(column: String): Int? = (get(column) as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() }
        fun first(): String? = (values.firstOrNull() as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
        fun req(column: String): JsonElement = get(column) ?: throw FormatException("missing \"$column\" in rledger's JSON")
    }

    fun rows(text: String): List<Row> {
        val o = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: Exception) {
            throw FormatException("rledger's output wasn't JSON: ${e.message}")
        } ?: throw FormatException("rledger's output is not an object")
        val columns = (o["columns"] as? JsonArray)?.mapIndexed { i, c -> (c as JsonPrimitive).content to i }?.toMap()
            ?: throw FormatException("missing \"columns\" in rledger's JSON")
        return (o["rows"] as? JsonArray)?.map { Row(columns, it as? JsonArray ?: throw FormatException("row is not a list")) }
            ?: throw FormatException("missing \"rows\" in rledger's JSON")
    }

    // ---- amounts ----

    /** A position `{"cost":..,"units":{"currency":"IDR","number":"-45000"}}`, or bare units. Only the units are read. */
    fun amount(e: JsonElement): Amount {
        val o = e as? JsonObject ?: throw FormatException("amount is not an object")
        val units = o["units"] as? JsonObject ?: o
        val number = (units["number"] as? JsonPrimitive)?.contentOrNull ?: throw FormatException("amount without a number")
        val currency = (units["currency"] as? JsonPrimitive)?.contentOrNull ?: ""
        return Amount(currency, BigDecimal(number))
    }

    /** An inventory `{"positions":[...]}`, as `sum(position)` and `balance` give it. */
    fun inventory(e: JsonElement?): MixedAmount =
        ((e as? JsonObject)?.get("positions") as? JsonArray)?.map { amount(it) } ?: emptyList()

    /** Adds amounts of the same commodity. */
    fun sum(amounts: List<Amount>): MixedAmount =
        amounts.groupBy { it.commodity }.map { (_, same) -> same.reduce { a, b -> a.copy(quantity = a.quantity + b.quantity) } }

    // ---- transactions ----

    private fun status(flag: String?) = when (flag) {
        "*" -> Status.Cleared
        "!" -> Status.Pending
        else -> Status.Unmarked
    }

    /** rledger's description shape, "payee | narration", so payee and note read as before. */
    private fun description(payee: String?, narration: String): String = when {
        payee.isNullOrEmpty() -> narration
        narration.isEmpty() -> payee
        else -> "$payee | $narration"
    }

    private val positionMeta = setOf("filename", "lineno")

    /**
     * Transactions in ledger order from two queries: [entries] from `#entries` (id, date, flag, payee, narration,
     * tags, filename, lineno, meta) and [postings] (id, account, position, lineno). Tags come out as (tag, "") and
     * metadata as (key, value).
     */
    fun transactions(entries: String, postings: String): List<Transaction> {
        val byId = rows(postings).groupBy { it.int("id") }
        return rows(entries).map { e ->
            val id = e.int("id") ?: throw FormatException("entry without an id")
            val ps = byId[id].orEmpty()
            val file = e.str("filename")
            val tags = (e["tags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let { t -> t to "" } }.orEmpty()
            val meta = (e["meta"] as? JsonObject)?.filterKeys { it !in positionMeta }
                ?.map { (k, v) -> k to ((v as? JsonPrimitive)?.contentOrNull ?: v.toString()) }.orEmpty()
            Transaction(
                index = id,
                date = e.str("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: throw FormatException("transaction without a date"),
                date2 = null,
                status = status(e.str("flag")),
                code = "",
                description = description(e.str("payee"), e.str("narration") ?: ""),
                comment = "",
                tags = tags + meta,
                postings = ps.map { Posting(it.str("account") ?: throw FormatException("posting without an account"), listOf(amount(it.req("position")))) },
                start = file?.let { f -> e.int("lineno")?.let { SourcePos(f, it) } },
                // The line after the last posting, like rledger's end position.
                end = file?.let { f -> ps.mapNotNull { it.int("lineno") }.maxOrNull()?.let { SourcePos(f, it + 1) } },
            )
        }
    }

    // ---- reports ----

    /** Register rows from `SELECT id, position, balance` on the account's postings, joined to [txns] by id. Ledger order. */
    fun register(text: String, txns: List<Transaction>, inAccount: (String) -> Boolean): List<RegisterRow> {
        val byId = txns.associateBy { it.index }
        // One transaction can post to several subaccounts: one row per transaction, ending on its last balance.
        return rows(text).groupBy { it.int("id") }.mapNotNull { (id, rs) ->
            val t = byId[id] ?: return@mapNotNull null
            RegisterRow(
                transaction = t,
                otherAccounts = t.postings.map { it.account }.filterNot(inAccount).distinct(),
                change = sum(rs.map { amount(it.req("position")) }),
                balance = inventory(rs.last()["balance"]),
            )
        }
    }

    private data class Section(val root: String, val title: String, val increases: Boolean, val negate: Boolean)

    private val balanceSections = listOf(
        Section("Assets", "Assets", true, false),
        Section("Liabilities", "Liabilities", false, true),
        Section("Equity", "Equity", false, true),
    )
    private val incomeSections = listOf(
        Section("Income", "Revenues", true, true),
        Section("Expenses", "Expenses", false, false),
    )

    /** Every parent of [account], and the account itself: Assets, Assets:Bank, Assets:Bank:BCA. */
    private fun withParents(account: String): List<String> {
        val parts = account.split(':')
        return (1..parts.size).map { parts.take(it).joinToString(":") }
    }

    private fun section(s: Section, totals: Map<String, MixedAmount>): Subreport {
        fun signed(m: MixedAmount) = if (s.negate) m.map { it.negate() } else m
        val leaves = totals.filterKeys { it == s.root || it.startsWith(s.root + ":") }
        // A tree with every parent account, each holding the sum of the accounts under it, in name order.
        val rows = leaves.flatMap { (a, m) -> withParents(a).map { it to m } }
            .groupBy({ it.first }, { it.second })
            .map { (a, ms) -> BalanceRow(a, signed(sum(ms.flatten()))) }
            .sortedWith { x, y -> compareSegments(x.account.split(':'), y.account.split(':')) }
        return Subreport(s.title, s.increases, rows, signed(sum(leaves.values.flatten())))
    }

    private fun compareSegments(a: List<String>, b: List<String>): Int {
        for (i in 0 until minOf(a.size, b.size)) a[i].compareTo(b[i]).let { if (it != 0) return it }
        return a.size - b.size
    }

    /**
     * The accounts screen's recap from `SELECT account, sum(position) AS total ... GROUP BY account`, which holds
     * the balance sheet accounts as of today and the income and expense accounts for the period.
     */
    // shortcut: root names are beancount's defaults (Assets, Liabilities, Equity, Income, Expenses); journals that rename them with name_* options show empty sections.
    fun recap(text: String, start: LocalDate?, end: LocalDate?): Recap {
        val totals = rows(text).associate { (it.str("account") ?: throw FormatException("row without an account")) to inventory(it["total"]) }
        val bs = balanceSections.map { section(it, totals) }
        val inc = incomeSections.map { section(it, totals) }
        // Net worth is assets plus liabilities, with their signs as booked.
        val netWorth = sum(bs[0].total + bs[1].total.map { it.negate() })
        return Recap(
            netWorth = netWorth,
            balanceSheet = CompoundReport("Balance Sheet", null, null, bs, sum(bs[0].total + (bs[1].total + bs[2].total).map { it.negate() })),
            incomeStatement = CompoundReport("Income Statement", start, end, inc, sum(inc[0].total + inc[1].total.map { it.negate() })),
        )
    }

    private val rootTypes = mapOf(
        "Assets" to AccountType.Asset, "Liabilities" to AccountType.Liability, "Equity" to AccountType.Equity,
        "Income" to AccountType.Revenue, "Expenses" to AccountType.Expense,
    )

    /** `SELECT account FROM #accounts`: every opened account, typed by its root. */
    fun accounts(text: String): List<AccountInfo> =
        rows(text).mapNotNull { it.str("account") }.sorted().map { AccountInfo(it, rootTypes[it.substringBefore(':')]) }

    /** `account, n` rows: postings per account. */
    fun usage(text: String): Map<String, Int> =
        rows(text).mapNotNull { r -> r.str("account")?.let { a -> a to (r.int("n") ?: 0) } }.toMap()

    /** The first column of every row, for one-column queries. */
    fun column(text: String): List<String> = rows(text).mapNotNull { it.first() }
}
