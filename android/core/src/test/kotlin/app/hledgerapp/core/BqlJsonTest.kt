package app.hledgerapp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/** Parses `rledger query -f json` output recorded on fixtures/sample.beancount. */
class BqlJsonTest {
    private fun q(m: MixedAmount) = m.single().quantity

    @Test fun readsTransactionsExactly() {
        val txns = Recorded.transactions
        assertEquals(4, txns.size)
        val shop = txns.first { it.payee == "Superindo" }
        assertEquals("weekly shop", shop.note)
        assertEquals(listOf("shop" to "weekly"), shop.tags)
        assertEquals(BigDecimal("-412000"), q(shop.postings[1].amounts))
        assertEquals(SourcePos("/journal/main.beancount", 25), shop.start)
        val kopi = txns.first { it.payee == "Kopi Kenangan" }
        assertEquals("", kopi.note)
        assertEquals(Status.Pending, kopi.status)
        // No payee: the narration is the whole description, as rledger read it.
        assertEquals("Salary", txns.first { it.description == "Salary" }.payee)
    }

    @Test fun keepsEveryDecimalAndCommodity() {
        val text = """{"columns":["account","total"],"row_count":1,"rows":[["Assets:Cash",{"positions":[
            {"cost":null,"units":{"currency":"IDR","number":"-45000.50"}},{"cost":null,"units":{"currency":"USD","number":"3.10"}}]}]]}"""
        val r = BqlJson.recap(text, null, null)
        assertEquals(listOf("IDR" to BigDecimal("-45000.50"), "USD" to BigDecimal("3.10")), r.netWorth.map { it.commodity to it.quantity })
    }

    @Test fun buildsTheBalanceSheetTree() {
        val r = Recorded.recap
        val assets = r.balanceSheet.subreports[0]
        assertTrue(assets.increasesTotal)
        assertEquals(listOf("Assets", "Assets:Bank", "Assets:Bank:BCA", "Assets:Bank:Jago", "Assets:Bank:Jago:Main", "Assets:Ewallet", "Assets:Ewallet:Gopay"), assets.rows.map { it.account })
        assertEquals(BigDecimal("47550000"), q(assets.total))
        assertFalse(r.balanceSheet.subreports[2].increasesTotal)
        assertEquals(BigDecimal("35500000"), q(r.balanceSheet.subreports[2].total))
        assertEquals(BigDecimal("47550000"), q(r.netWorth))
        assertEquals(BigDecimal("12500000"), q(r.incomeStatement.subreports[0].total))
        assertEquals(BigDecimal("450000"), q(r.incomeStatement.subreports[1].total))
    }

    @Test fun readsAccountTypes() {
        val accts = Recorded.accounts
        assertEquals(AccountType.Asset, accts.first { it.name == "Assets:Bank:Jago:Main" }.type)
        assertEquals(AccountType.Equity, accts.first { it.name == "Equity:Opening-Balances" }.type)
        assertEquals("Groceries", accts.first { it.name == "Expenses:Food:Groceries" }.leaf)
    }

    @Test fun readsAccountUsage() {
        val text = """{"columns": ["account", "n"], "row_count": 2, "rows": [["Expenses:Food:Snacks", 3], ["Assets:Cash", 1]]}"""
        assertEquals(mapOf("Expenses:Food:Snacks" to 3, "Assets:Cash" to 1), BqlJson.usage(text))
    }
}
