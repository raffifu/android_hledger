package app.hledgerapp.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.time.LocalDate

/**
 * Reads hledger's `-O json` output. Only reshapes it: every number is the one hledger printed.
 * Written against hledger 2.0 and tolerant of 1.5x (for example `ptype`, which 2.0 renamed `preal`).
 */
object HledgerJson {
    private val json = Json { ignoreUnknownKeys = true }

    class FormatException(message: String) : Exception(message)

    fun parse(text: String): JsonElement = try {
        json.parseToJsonElement(text)
    } catch (e: Exception) {
        throw FormatException("hledger's output wasn't JSON: ${e.message}")
    }

    // ---- small helpers ----

    private fun JsonElement?.obj(): JsonObject? = this as? JsonObject
    private fun JsonElement?.arr(): JsonArray? = this as? JsonArray
    private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull }?.contentOrNull
    private fun JsonElement?.int(): Int? = (this as? JsonPrimitive)?.intOrNull
    private fun JsonElement?.bool(): Boolean? = (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonObject.req(key: String): JsonElement =
        this[key] ?: throw FormatException("missing \"$key\" in hledger's JSON")

    // ---- amounts ----

    fun style(e: JsonElement?): AmountStyle {
        val o = e.obj() ?: return AmountStyle()
        val groups = o["asdigitgroups"].arr()
        val sep = groups?.getOrNull(0).str()?.firstOrNull()
        val sizes = groups?.getOrNull(1).arr()?.mapNotNull { it.int() } ?: emptyList()
        val precision = when (val p = o["asprecision"]) {
            is JsonPrimitive -> p.intOrNull
            is JsonObject -> p["contents"].int() // {"tag":"Precision","contents":2}
            else -> null
        }
        return AmountStyle(
            commodityOnLeft = o["ascommodityside"].str() != "R",
            commoditySpaced = o["ascommodityspaced"].bool() ?: false,
            decimalMark = o["asdecimalmark"].str()?.firstOrNull() ?: '.',
            groupSeparator = sep,
            groupSizes = sizes,
            precision = precision,
        )
    }

    fun amount(e: JsonElement): Amount {
        val o = e.obj() ?: throw FormatException("amount is not an object")
        val q = o.req("aquantity").obj() ?: throw FormatException("aquantity is not an object")
        val mantissa = q.req("decimalMantissa").jsonPrimitive.content.let {
            it.toBigIntegerOrNull() ?: BigInteger(it.substringBefore('.').substringBefore('e'))
        }
        val places = q.req("decimalPlaces").jsonPrimitive.content.toInt()
        return Amount.fromMantissa(o["acommodity"].str() ?: "", mantissa, places, style(o["astyle"]))
    }

    fun mixed(e: JsonElement?): MixedAmount = e.arr()?.map { amount(it) } ?: emptyList()

    // ---- transactions ----

    private fun tags(e: JsonElement?): List<Pair<String, String>> =
        e.arr()?.mapNotNull { t ->
            val a = t.arr() ?: return@mapNotNull null
            (a.getOrNull(0).str() ?: return@mapNotNull null) to (a.getOrNull(1).str() ?: "")
        } ?: emptyList()

    private fun date(e: JsonElement?): LocalDate? = e.str()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    private fun sourcePos(e: JsonElement?): SourcePos? {
        val o = e.obj() ?: return null
        return SourcePos(o["sourceName"].str() ?: return null, o["sourceLine"].int() ?: 0)
    }

    fun posting(e: JsonElement): Posting {
        val o = e.obj() ?: throw FormatException("posting is not an object")
        // 2.0: "preal": "RealPosting" | "VirtualPosting" | "BalancedVirtualPosting"; 1.5x: "ptype": "RegularPosting" | ...
        val kind = (o["preal"] ?: o["ptype"]).str() ?: "RealPosting"
        val assertion = o["pbalanceassertion"].obj()?.get("baamount")?.let { runCatching { amount(it) }.getOrNull() }
        return Posting(
            account = o.req("paccount").jsonPrimitive.content,
            amounts = mixed(o["pamount"]),
            status = Status.fromJson(o["pstatus"].str()),
            comment = o["pcomment"].str()?.trimEnd() ?: "",
            tags = tags(o["ptags"]),
            real = kind == "RealPosting" || kind == "RegularPosting",
            balanceAssertion = assertion,
        )
    }

    fun transaction(e: JsonElement): Transaction {
        val o = e.obj() ?: throw FormatException("transaction is not an object")
        val pos = o["tsourcepos"].arr()
        return Transaction(
            index = o["tindex"].int() ?: 0,
            date = date(o["tdate"]) ?: throw FormatException("transaction without a date"),
            date2 = date(o["tdate2"]),
            status = Status.fromJson(o["tstatus"].str()),
            code = o["tcode"].str() ?: "",
            description = o["tdescription"].str() ?: "",
            comment = o["tcomment"].str()?.trimEnd() ?: "",
            tags = tags(o["ttags"]),
            postings = o["tpostings"].arr()?.map { posting(it) } ?: emptyList(),
            start = sourcePos(pos?.getOrNull(0)),
            end = sourcePos(pos?.getOrNull(1)),
        )
    }

    /** `hledger print -O json`: a list of transactions, in journal date order. */
    fun transactions(text: String): List<Transaction> =
        (parse(text).arr() ?: throw FormatException("print output is not a list")).map { transaction(it) }

    // ---- reports ----

    /** `hledger aregister ACCT -O json`: [txn, txn, bool, [other accounts], change, balance] per row, oldest first. */
    fun register(text: String): List<RegisterRow> {
        val rows = parse(text).arr() ?: throw FormatException("aregister output is not a list")
        return rows.map { r ->
            val a = r.arr() ?: throw FormatException("aregister row is not a list")
            // The first element is the transaction as reported; later hledger versions may change the middle fields,
            // so the last two are read from the end.
            RegisterRow(
                transaction = transaction(a[0]),
                otherAccounts = a.firstOrNull { it is JsonArray && (it.firstOrNull() is JsonPrimitive || it.isEmpty()) }
                    ?.jsonArray?.mapNotNull { it.str() } ?: emptyList(),
                change = mixed(a[a.size - 2]),
                balance = mixed(a[a.size - 1]),
            )
        }
    }

    private fun periodRow(o: JsonObject): MixedAmount {
        // A one-period report has its value in prrTotal; fall back to the single column.
        val total = o["prrTotal"]
        if (total is JsonArray) return mixed(total)
        return o["prrAmounts"].arr()?.lastOrNull()?.let { mixed(it) } ?: emptyList()
    }

    private fun periodicReport(title: String, increases: Boolean, e: JsonElement): Subreport {
        val o = e.obj() ?: throw FormatException("subreport is not an object")
        val rows = o["prRows"].arr()?.map { r ->
            val ro = r.jsonObject
            BalanceRow(ro.req("prrName").jsonPrimitive.content, periodRow(ro))
        } ?: emptyList()
        val totals = o["prTotals"].obj()?.let { periodRow(it) } ?: emptyList()
        return Subreport(title, increases, rows, totals)
    }

    private fun dateSpan(e: JsonElement?): Pair<LocalDate?, LocalDate?> {
        val first = e.arr()?.firstOrNull().arr() ?: return null to null
        fun d(x: JsonElement?): LocalDate? = x.obj()?.get("contents").str()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
            ?: x.str()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        return d(first.getOrNull(0)) to d(first.getOrNull(1))
    }

    /** `hledger bs|bse|is -O json`: a compound balance report. */
    fun compound(text: String): CompoundReport {
        val o = parse(text).obj() ?: throw FormatException("report output is not an object")
        val (start, end) = dateSpan(o["cbrDates"])
        val subs = o["cbrSubreports"].arr()?.map { s ->
            val a = s.jsonArray
            periodicReport(a[0].jsonPrimitive.content, a.getOrNull(2).bool() ?: true, a[1])
        } ?: emptyList()
        val total = o["cbrTotals"].obj()?.let { periodRow(it) } ?: emptyList()
        return CompoundReport(o["cbrTitle"].str() ?: "", start, end, subs, total)
    }

    /** `hledger bal -O json` (flat or tree): [[ [name, display, indent, amounts], ... ], totals]. */
    fun balance(text: String): List<BalanceRow> {
        val top = parse(text).arr() ?: throw FormatException("balance output is not a list")
        return top.getOrNull(0).arr()?.map { r ->
            val a = r.jsonArray
            BalanceRow(a[0].jsonPrimitive.content, mixed(a.last()))
        } ?: emptyList()
    }
}

/** `hledger accounts --types` prints "name    ; type: A" per line. */
object HledgerText {
    private val typeRe = Regex(""";\s*type:\s*([A-Z])""")

    fun accounts(text: String): List<AccountInfo> = text.lineSequence()
        .map { it.trimEnd() }
        .filter { it.isNotBlank() }
        .map { line ->
            val name = line.substringBefore(';').trim()
            val type = typeRe.find(line)?.groupValues?.get(1)?.let { AccountType.fromCode(it) }
            AccountInfo(name, type)
        }
        .toList()

    fun lines(text: String): List<String> = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

    private val versionRe = Regex("""hledger\s+([0-9][0-9.]*)""")
    fun version(text: String): String = versionRe.find(text)?.groupValues?.get(1) ?: text.trim().lineSequence().firstOrNull().orEmpty()
}
