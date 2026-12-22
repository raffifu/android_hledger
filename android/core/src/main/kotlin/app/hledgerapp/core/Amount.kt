package app.hledgerapp.core

import java.math.BigDecimal
import java.math.BigInteger
import java.text.DecimalFormatSymbols
import java.text.NumberFormat
import java.util.Currency
import java.util.Locale
import java.util.Optional

/**
 * How numbers are typed: the decimal mark and digit grouping. Screens format amounts with
 * java.util.Currency instead, and the journal always gets plain decimals.
 */
data class AmountStyle(
    val commodityOnLeft: Boolean = true,
    val commoditySpaced: Boolean = false,
    val decimalMark: Char = '.',
    val groupSeparator: Char? = null,
    val groupSizes: List<Int> = emptyList(),
    /** Decimal places rledger would show, or null for "as written". */
    val precision: Int? = null,
) {
    companion object {
        /** How numbers are typed in [locale]: 45.000 in Indonesian, 45,000 in English. */
        fun of(locale: Locale): AmountStyle = DecimalFormatSymbols.getInstance(locale).let {
            AmountStyle(decimalMark = it.decimalSeparator, groupSeparator = it.groupingSeparator, groupSizes = listOf(3))
        }
    }
}

/** One amount of one commodity, exact. */
data class Amount(
    val commodity: String,
    val quantity: BigDecimal,
    val style: AmountStyle = AmountStyle(),
) {
    val isNegative: Boolean get() = quantity.signum() < 0
    val isZero: Boolean get() = quantity.signum() == 0

    fun negate(): Amount = copy(quantity = quantity.negate())
    fun abs(): Amount = copy(quantity = quantity.abs())

    companion object {
        fun fromMantissa(commodity: String, mantissa: BigInteger, places: Int, style: AmountStyle): Amount =
            Amount(commodity, BigDecimal(mantissa, places), style)
    }
}

/** A balance can hold several commodities; the engine reports it as a list. */
typealias MixedAmount = List<Amount>

enum class SignMode {
    /** −Rp412.000 for negatives, Rp412.000 for positives. */
    Normal,

    /** +Rp2.750.000 / −Rp412.000 */
    Always,

    /** Rp412.000 whatever the sign. */
    None,
}

object AmountFormat {
    /** U+2212 MINUS SIGN, as in the design: easier to read than a hyphen next to digits. */
    const val MINUS = '−'

    private val currencies = java.util.concurrent.ConcurrentHashMap<String, Optional<Currency>>()
    private val formats = ThreadLocal.withInitial { HashMap<List<Any>, NumberFormat>() }

    /**
     * Screen text for an amount: an ISO currency is formatted with java.util.Currency in [locale]'s style
     * (Rp45.000, $45.50), anything else as the number followed by the commodity. Whole amounts drop the fraction.
     */
    fun format(a: Amount, sign: SignMode = SignMode.Normal, withCommodity: Boolean = true, locale: Locale = Locale.getDefault()): String {
        val currency = currencies.getOrPut(a.commodity) { Optional.ofNullable(runCatching { Currency.getInstance(a.commodity) }.getOrNull()) }.orElse(null)
        val scale = a.quantity.stripTrailingZeros().scale().coerceAtLeast(0)
        val places = if (scale == 0) 0 else maxOf(scale, currency?.defaultFractionDigits ?: 0)
        // NumberFormat is not thread-safe, so each thread keeps its own.
        val nf = formats.get().getOrPut(listOf(locale, a.commodity, withCommodity, places)) {
            val f = if (withCommodity && currency != null) NumberFormat.getCurrencyInstance(locale).also { it.currency = currency }
            else NumberFormat.getNumberInstance(locale)
            f.minimumFractionDigits = places
            f.maximumFractionDigits = places
            f
        }
        var num = nf.format(a.quantity.abs())
        if (withCommodity && currency == null && a.commodity.isNotEmpty()) num += " " + a.commodity
        val signText = when (sign) {
            SignMode.None -> ""
            SignMode.Normal -> if (a.isNegative) MINUS.toString() else ""
            SignMode.Always -> if (a.isNegative) MINUS.toString() else if (a.isZero) "" else "+"
        }
        return signText + num
    }

    fun format(m: MixedAmount, sign: SignMode = SignMode.Normal, withCommodity: Boolean = true, locale: Locale = Locale.getDefault()): String =
        if (m.isEmpty()) "0" else m.joinToString(", ") { format(it, sign, withCommodity, locale) }

    /** Journal text: a plain decimal with "." and no grouping, then the commodity (45000 IDR), so it has one reading. */
    fun journal(a: Amount): String = (a.quantity.toPlainString() + " " + a.commodity).trim()

    /**
     * Reads a number typed by the person, in the given style. Both "1.250,5" (Indonesian) and plain
     * "1250.5" are accepted when unambiguous. Returns null when the text isn't a number.
     */
    fun parseInput(text: String, style: AmountStyle): BigDecimal? {
        var t = text.trim().replace(" ", "").replace(" ", "").replace(MINUS, '-')
        if (t.isEmpty()) return null
        var negative = false
        if (t.startsWith("-")) { negative = true; t = t.substring(1) }
        if (t.startsWith("+")) t = t.substring(1)
        if (t.isEmpty() || !t.all { it.isDigit() || it == '.' || it == ',' }) return null
        val mark = style.decimalMark
        val group = style.groupSeparator ?: if (mark == ',') '.' else ','
        val normalized = when {
            t.count { it == mark } > 1 -> return null
            else -> t.replace(group.toString(), "").replace(mark, '.')
        }
        if (normalized.count { it == '.' } > 1 || normalized.startsWith('.') || normalized.endsWith('.')) return null
        return try {
            val v = BigDecimal(normalized)
            if (negative) v.negate() else v
        } catch (_: NumberFormatException) {
            null
        }
    }
}
