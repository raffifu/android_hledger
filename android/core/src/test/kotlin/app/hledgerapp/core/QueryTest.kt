package app.hledgerapp.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueryTest {
    private fun ok(q: String) = (QueryGuard.split(q) as QueryGuard.Result.Ok).terms

    @Test fun splitsLikeAShellWithoutRunningOne() {
        assertEquals(listOf("desc:grab", "date:thismonth"), ok("desc:grab  date:thismonth"))
        assertEquals(listOf("expr:cash AND expenses"), ok("expr:'cash AND expenses'"))
        assertEquals(listOf("desc:kopi kenangan"), ok("\"desc:kopi kenangan\""))
        assertEquals(listOf("amt:>100000"), ok("amt:'>100000'"))
        assertEquals(listOf("not:desc:transfer", "::bali"), ok("not:desc:transfer ::bali"))
        assertEquals(emptyList<String>(), ok("   "))
    }

    @Test fun refusesAnythingThatLooksLikeAnOption() {
        for (q in listOf("-f /etc/passwd", "desc:x -o out.txt", "--file=/x", "'-f' x")) {
            val r = QueryGuard.split(q)
            assertTrue(q, r is QueryGuard.Result.Invalid && r.reason == QueryGuard.Reason.LooksLikeOption)
        }
        assertTrue(QueryGuard.split("desc:'open") is QueryGuard.Result.Invalid)
        assertTrue(QueryGuard.split("x".repeat(1001)) is QueryGuard.Result.Invalid)
        assertTrue(QueryGuard.split((1..31).joinToString(" ") { "t$it" }) is QueryGuard.Result.Invalid)
    }

    @Test fun quotesBackForTheSearchBox() {
        val terms = listOf("desc:kopi kenangan", "acct:food", "it's")
        assertEquals(terms, ok(QueryGuard.join(terms)))
    }

    @Test fun buildsTermsFromFilters() {
        assertEquals("acct:^assets:bank:jago\\.x(:|$)", QueryBuilder.account("assets:bank:jago.x", exact = true))
        assertEquals("desc:kopi.kenangan", QueryBuilder.description(" kopi  kenangan "))
        assertEquals("amt:>=100000", QueryBuilder.amountAtLeast("100000"))
        assertEquals(null, QueryBuilder.amountAtLeast("10k"))
        assertEquals("status:!", QueryBuilder.status(Status.Pending))
        assertEquals("status:", QueryBuilder.status(Status.Unmarked))
        assertEquals(listOf("desc:grab", "date:thismonth"), QueryBuilder.suggestDescription(listOf("grab", "date:thismonth")))
    }
}
