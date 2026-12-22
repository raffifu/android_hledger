package app.hledgerapp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal
import java.util.Locale

class AmountTest {
    private val id = Locale.forLanguageTag("id-ID")
    private val en = Locale.forLanguageTag("en-US")
    private fun idr(v: String) = Amount("IDR", BigDecimal(v))

    @Test fun showsRupiahForTheIndonesianLanguage() {
        assertEquals("Rp12.420.000", AmountFormat.format(idr("12420000"), locale = id))
        assertEquals("−Rp412.000", AmountFormat.format(idr("-412000"), locale = id))
        assertEquals("+Rp2.750.000", AmountFormat.format(idr("2750000"), SignMode.Always, locale = id))
        assertEquals("412.000", AmountFormat.format(idr("-412000"), SignMode.None, withCommodity = false, locale = id))
        assertEquals("Rp0", AmountFormat.format(idr("0"), locale = id))
    }

    @Test fun wholeAmountsDropTheFraction() {
        assertEquals("Rp45.000", AmountFormat.format(idr("45000.00"), locale = id))
        assertEquals("Rp1.234,50", AmountFormat.format(idr("1234.5"), locale = id))
        assertEquals("$45", AmountFormat.format(Amount("USD", BigDecimal("45")), locale = en))
        assertEquals("$45.50", AmountFormat.format(Amount("USD", BigDecimal("45.5")), locale = en))
        assertEquals("$0.125", AmountFormat.format(Amount("USD", BigDecimal("0.125")), locale = en))
    }

    @Test fun otherCommoditiesAreShownAsTheyAre() {
        assertEquals("1.500 BBCA", AmountFormat.format(Amount("BBCA", BigDecimal("1500")), locale = id))
        assertEquals("Rp45.000, US$3", AmountFormat.format(listOf(idr("45000"), Amount("USD", BigDecimal(3))), locale = id))
    }

    @Test fun writesPlainDecimalsForTheJournal() {
        assertEquals("45000 IDR", AmountFormat.journal(idr("45000")))
        assertEquals("-1250.5 IDR", AmountFormat.journal(idr("-1250.5")))
        assertEquals("1234.56 USD", AmountFormat.journal(Amount("USD", BigDecimal("1234.56"))))
        assertEquals("1000000 IDR", AmountFormat.journal(Amount("IDR", BigDecimal("1E+6"))))
    }

    @Test fun readsTypedNumbersInTheLanguagesStyle() {
        val rp = AmountStyle.of(id)
        assertEquals(BigDecimal("125000"), AmountFormat.parseInput("125.000", rp))
        assertEquals(BigDecimal("1250.5"), AmountFormat.parseInput("1.250,5", rp))
        assertEquals(BigDecimal("-38000"), AmountFormat.parseInput("−38.000", rp))
        assertEquals(BigDecimal("38000"), AmountFormat.parseInput("38000", rp))
        assertEquals(BigDecimal("1250.5"), AmountFormat.parseInput("1,250.5", AmountStyle.of(en)))
        assertNull(AmountFormat.parseInput("12,3,4", rp))
        assertNull(AmountFormat.parseInput("abc", rp))
        assertNull(AmountFormat.parseInput("", rp))
    }
}
