package app.hledgerapp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

/** Parses output recorded from hledger 2.0 on fixtures/sample.journal. */
class HledgerJsonTest {
    private fun fixture(name: String) = javaClass.getResource("/fixtures/$name")!!.readText()
    private fun q(m: MixedAmount) = m.single().quantity

    @Test fun readsTransactionsExactly() {
        val txns = HledgerJson.transactions(fixture("print.json"))
        assertEquals(4, txns.size)
        val shop = txns.first { it.payee == "Superindo" }
        assertEquals("weekly shop", shop.note)
        assertEquals(Status.Cleared, shop.status)
        assertEquals(LocalDate.of(2026, 12, 19), shop.date)
        assertEquals(listOf("shop" to "weekly"), shop.tags)
        assertEquals(BigDecimal("412000"), q(shop.postings[0].amounts))
        // hledger fills in the amount left blank in the journal.
        assertEquals(BigDecimal("-412000"), q(shop.postings[1].amounts))
        assertTrue(shop.postings.all { it.real })
        assertEquals(31, shop.start!!.line)
        assertTrue(shop.start!!.file.endsWith("sample.journal"))
        val style = shop.postings[0].amounts[0].style
        assertEquals(',', style.decimalMark)
        assertEquals('.', style.groupSeparator)
        val kopi = txns.first { it.payee == "Kopi Kenangan" }
        assertEquals(Status.Pending, kopi.status)
        assertEquals(BigDecimal("462000"), kopi.postings[1].balanceAssertion!!.quantity)
    }

    @Test fun readsTheBalanceSheetTree() {
        val bse = HledgerJson.compound(fixture("bse-tree.json"))
        assertEquals(listOf("Assets", "Liabilities", "Equity"), bse.subreports.map { it.title })
        val assets = bse.subreports[0]
        assertTrue(assets.increasesTotal)
        assertEquals(BigDecimal("47550000"), q(assets.total))
        assertEquals("assets:bank:jago", assets.rows[3].account)
        assertEquals(BigDecimal("14588000"), q(assets.rows[3].balance))
        assertFalse(bse.subreports[2].increasesTotal)
        // hledger shows equity with its normal sign, positive.
        assertEquals(BigDecimal("35500000"), q(bse.subreports[2].total))
    }

    @Test fun readsNetWorthAndIncome() {
        val bs = HledgerJson.compound(fixture("bs.json"))
        assertEquals(BigDecimal("47550000"), q(bs.total))
        val inc = HledgerJson.compound(fixture("is-tree.json"))
        assertEquals(listOf("Revenues", "Expenses"), inc.subreports.map { it.title })
        assertEquals(LocalDate.of(2026, 12, 1), inc.start)
        assertEquals(LocalDate.of(2027, 1, 1), inc.end)
        assertEquals(BigDecimal("12500000"), q(inc.subreports[0].total))
        assertEquals(BigDecimal("450000"), q(inc.subreports[1].total))
    }

    @Test fun readsTheRegister() {
        val rows = HledgerJson.register(fixture("aregister.json"))
        assertEquals(2, rows.size)
        assertEquals(listOf("expenses:food:groceries"), rows[1].otherAccounts)
        assertEquals(BigDecimal("-412000"), q(rows[1].change))
        assertEquals(BigDecimal("14588000"), q(rows[1].balance))
    }

    @Test fun readsAccountTypes() {
        val accts = HledgerText.accounts(fixture("accounts-types.txt"))
        assertEquals(AccountType.Asset, accts.first { it.name == "assets:bank:jago:main" }.type)
        assertEquals(AccountType.Expense, accts.first { it.name == "expenses:food:groceries" }.type)
        assertEquals("groceries", accts.first { it.name == "expenses:food:groceries" }.leaf)
    }

    @Test fun readsFlatBalances() {
        val rows = HledgerJson.balance(fixture("bal.json"))
        assertTrue(rows.any { it.account == "assets:bank:bca" && q(it.balance) == BigDecimal("32500000") })
    }

    @Test fun findsFileAndLineInErrors() {
        val (file, line) = HledgerErrors.location("hledger: Error: /sdcard/Ledger/2026.journal:214:5:\n  | ...")
        assertEquals("/sdcard/Ledger/2026.journal", file)
        assertEquals(214, line)
    }
}
