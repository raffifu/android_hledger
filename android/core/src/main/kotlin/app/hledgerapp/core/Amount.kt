package app.hledgerapp.core

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * How hledger shows a commodity, read from the `astyle` of hledger's JSON.
 * The app never invents a style: it reuses the one hledger reports for the commodity.
 */
data class AmountStyle(
    val commodityOnLeft: Boolean = true,
    val commoditySpaced: Boolean = false,
    val decimalMark: Char = '.',
    val groupSeparator: Char? = null,
    val groupSizes: List<Int> = emptyList(),
    /** Decimal places hledger would show, or null for "as written". */
    val precision: Int? = null,
) {
    companion object {
        /** Rp1.000 style: decimal comma, dot every three digits. Used only when the journal gives no style. */
        val RUPIAH = AmountStyle(
            commodityOnLeft = true,
            commoditySpaced = false,
            decimalMark = ',',
            groupSeparator = '.',
            groupSizes = listOf(3),
            precision = 0,
        )
    }
}

/** One amount of one commodity, exact. Built from hledger's decimalMantissa and decimalPlaces, never from floatingPoint. */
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

/** A balance can hold several commodities; hledger reports it as a list. */
typealias MixedAmount = List<Amount>

enum class SignMode {
    /** −Rp 412.000 for negatives, Rp 412.000 for positives. */
    Normal,

    /** +Rp 2.750.000 / −Rp 412.000 */
    Always,

    /** Rp 412.000 whatever the sign. */
    None,
}

object AmountFormat {
    /** U+2212 MINUS SIGN, as in the design: easier to read than a hyphen next to digits. */
    const val MINUS = '\u2212'

    /** Formats only the number part, grouped and with the style's decimal mark. */
    fun number(quantity: BigDecimal, style: AmountStyle): String {
        val abs = quantity.abs()
        val stripped = abs.stripTrailingZeros()
        val places = when {
            stripped.scale() <= 0 -> 0
            else -> maxOf(stripped.scale(), style.precision ?: 0)
        }
        val scaled = abs.setScale(places, RoundingMode.HALF_EVEN)
        val plain = scaled.toPlainString()
        val intPart = plain.substringBefore('.')
        val fracPart = if (plain.contains('.')) plain.substringAfter('.') else ""
        val grouped = group(intPart, style)
        return if (fracPart.isEmpty()) grouped else grouped + style.decimalMark + fracPart
    }

    private fun group(digits: String, style: AmountStyle): String {
        val sep = style.groupSeparator ?: return digits
        val sizes = style.groupSizes.ifEmpty { return digits }
        val out = StringBuilder()
        var rest = digits
        var i = 0
        val parts = ArrayList<String>()
        while (rest.isNotEmpty()) {
            val size = sizes[minOf(i, sizes.size - 1)]
            if (size <= 0 || rest.length <= size) {
                parts.add(rest); break
            }
            parts.add(rest.substring(rest.length - size))
            rest = rest.substring(0, rest.length - size)
            i++
        }
        parts.reversed().joinTo(out, separator = sep.toString())
        return out.toString()
    }

    /** Letters-only commodities like Rp or IDR get a space before the number, symbols like $ only if the journal spaces them. */
    private fun spaced(a: Amount): Boolean =
        a.style.commoditySpaced || (a.commodity.isNotEmpty() && a.commodity.all { it.isLetter() })

    fun format(a: Amount, sign: SignMode = SignMode.Normal, withCommodity: Boolean = true): String {
        val num = number(a.quantity, a.style)
        val signText = when (sign) {
            SignMode.None -> ""
            SignMode.Normal -> if (a.isNegative) MINUS.toString() else ""
            SignMode.Always -> if (a.isNegative) MINUS.toString() else if (a.isZero) "" else "+"
        }
        if (!withCommodity || a.commodity.isEmpty()) return signText + num
        val gap = if (spaced(a)) " " else ""
        return if (a.style.commodityOnLeft) signText + a.commodity + gap + num
        else signText + num + gap + a.commodity
    }

    fun format(m: MixedAmount, sign: SignMode = SignMode.Normal, withCommodity: Boolean = true): String =
        if (m.isEmpty()) "0" else m.joinToString(", ") { format(it, sign, withCommodity) }

    /**
     * Journal text for an amount, in the journal's own style: Rp45.000, -Rp1.250,50, 10 USD.
     * Digit groups are written as the journal writes them, so the entry reads like the rest of the file.
     */
    fun journal(a: Amount): String {
        val num = number(a.quantity, a.style.copy(precision = null))
        val sign = if (a.isNegative) "-" else ""
        val c = quoteCommodity(a.commodity)
        if (c.isEmpty()) return sign + num
        val gap = if (a.style.commoditySpaced) " " else ""
        return if (a.style.commodityOnLeft) sign + c + gap + num else sign + num + gap + c
    }

    /** hledger needs quotes around commodity symbols with digits, spaces or signs in them. */
    fun quoteCommodity(c: String): String =
        if (c.isEmpty() || c.all { it.isLetter() || it in "$€£¥₹₩₱₫฿" }) c else "\"$c\""

    /**
     * Reads a number typed by the person, in the journal's style. Both "1.250,5" (Rp style) and plain
     * "1250.5" are accepted when unambiguous. Returns null when the text isn't a number.
     */
    fun parseInput(text: String, style: AmountStyle): BigDecimal? {
        var t = text.trim().replace(" ", "").replace("\u00A0", "").replace(MINUS, '-')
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
