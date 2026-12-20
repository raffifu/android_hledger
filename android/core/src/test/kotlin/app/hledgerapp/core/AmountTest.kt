package app.hledgerapp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigDecimal

class AmountTest {
    private val rp = AmountStyle.RUPIAH
    private fun rp(v: String) = Amount("Rp", BigDecimal(v), rp)

    @Test fun groupsRupiahLikeTheDesign() {
        assertEquals("Rp 12.420.000", AmountFormat.format(rp("12420000")))
        assertEquals("\u2212Rp 412.000", AmountFormat.format(rp("-412000")))
        assertEquals("+Rp 2.750.000", AmountFormat.format(rp("2750000"), SignMode.Always))
        assertEquals("412.000", AmountFormat.format(rp("-412000"), SignMode.None, withCommodity = false))
        assertEquals("Rp 999", AmountFormat.format(rp("999")))
        assertEquals("Rp 0", AmountFormat.format(rp("0")))
    }

    @Test fun showsDecimalsOnlyWhenThereAreSome() {
        val s = rp.copy(precision = 2)
        assertEquals("Rp 1.234,50", AmountFormat.format(Amount("Rp", BigDecimal("1234.5"), s)))
        assertEquals("Rp 1.234", AmountFormat.format(Amount("Rp", BigDecimal("1234.00"), s)))
    }

    @Test fun writesJournalTextInTheJournalsStyle() {
        assertEquals("Rp45.000", AmountFormat.journal(rp("45000")))
        assertEquals("-Rp1.250,5", AmountFormat.journal(rp("-1250.5")))
        val usd = AmountStyle(commodityOnLeft = false, commoditySpaced = true, decimalMark = '.', groupSeparator = ',', groupSizes = listOf(3))
        assertEquals("1,234.56 USD", AmountFormat.journal(Amount("USD", BigDecimal("1234.56"), usd)))
        assertEquals("\"AAPL 2\"", AmountFormat.quoteCommodity("AAPL 2"))
    }

    @Test fun groupsWithIrregularSizes() {
        val inr = AmountStyle(decimalMark = '.', groupSeparator = ',', groupSizes = listOf(3, 2))
        assertEquals("12,34,56,789", AmountFormat.number(BigDecimal("123456789"), inr))
    }

    @Test fun readsTypedNumbers() {
        assertEquals(BigDecimal("125000"), AmountFormat.parseInput("125.000", rp))
        assertEquals(BigDecimal("1250.5"), AmountFormat.parseInput("1.250,5", rp))
        assertEquals(BigDecimal("-38000"), AmountFormat.parseInput("\u221238.000", rp))
        assertEquals(BigDecimal("38000"), AmountFormat.parseInput("38000", rp))
        assertNull(AmountFormat.parseInput("12,3,4", rp))
        assertNull(AmountFormat.parseInput("abc", rp))
        assertNull(AmountFormat.parseInput("", rp))
    }
}
