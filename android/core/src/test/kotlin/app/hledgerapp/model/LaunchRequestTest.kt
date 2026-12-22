package app.hledgerapp.model

import app.hledgerapp.core.Recorded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LaunchRequestTest {
    private val recent get() = Recorded.transactions
    private val known get() = Recorded.accounts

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
        assertEquals("Expenses:Food:Groceries", f.category)
        assertEquals("Assets:Bank:Jago:Main", f.account)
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
