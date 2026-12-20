package app.hledgerapp.model

import app.hledgerapp.core.HledgerJson
import app.hledgerapp.core.HledgerText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LaunchRequestTest {
    private fun fixture(name: String) = javaClass.getResource("/fixtures/$name")!!.readText()
    private val recent get() = HledgerJson.transactions(fixture("print.json")).asReversed()
    private val known get() = HledgerText.accounts(fixture("accounts-types.txt"))

    @Test fun onlyTheAddActionCounts() {
        assertNull(LaunchRequest.parse("android.intent.action.MAIN", "Spending", null))
        assertNull(LaunchRequest.parse(null, null, null))
        assertEquals(LaunchRequest(TxnKind.Transfer), LaunchRequest.parse(LaunchRequest.ACTION_ADD, "transfer", null))
    }

    @Test fun anUnknownKindOpensSpending() {
        assertEquals(TxnKind.Spending, LaunchRequest.parse(LaunchRequest.ACTION_ADD, "Lottery", null)!!.kind)
        assertEquals(TxnKind.Spending, LaunchRequest.parse(LaunchRequest.ACTION_ADD, null, "  ")!!.kind)
        assertNull(LaunchRequest.parse(LaunchRequest.ACTION_ADD, null, "  ")!!.payee)
    }

    @Test fun aKnownPayeeFillsLastTimesAccountsButNotTheAmount() {
        val f = LaunchRequest(TxnKind.Spending, "superindo").form(recent, known)
        assertEquals(TxnKind.Spending, f.kind)
        assertEquals("expenses:food:groceries", f.category)
        assertEquals("assets:bank:jago:main", f.account)
        assertEquals("Superindo", f.description)
        assertEquals("", f.amount)
    }

    @Test fun aPayeeNoLongerRecentFillsOnlyTheDescription() {
        val f = LaunchRequest(TxnKind.Income, "Warung Bu Sri").form(recent, known)
        assertEquals(TxnKind.Income, f.kind)
        assertEquals("", f.category)
        assertEquals("Warung Bu Sri", f.description)
    }
}
