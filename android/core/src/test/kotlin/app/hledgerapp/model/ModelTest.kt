package app.hledgerapp.model

import app.hledgerapp.core.AmountStyle
import app.hledgerapp.core.HledgerJson
import app.hledgerapp.core.HledgerText
import app.hledgerapp.core.Recap
import app.hledgerapp.core.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class ModelTest {
    private fun fixture(name: String) = javaClass.getResource("/fixtures/$name")!!.readText()
    private val recap = Recap(
        HledgerJson.compound(fixture("bs.json")).total,
        HledgerJson.compound(fixture("bse-tree.json")),
        HledgerJson.compound(fixture("is-tree.json")),
    )
    private val known = HledgerText.accounts(fixture("accounts-types.txt"))
    private val txns = HledgerJson.transactions(fixture("print.json")).asReversed()

    @Test fun treeShowsSectionsWithHledgersTotals() {
        val heads = AccountTree.sections(recap)
        assertEquals(listOf("Assets", "Liabilities", "Equity", "Revenues", "Expenses"), heads.map { it.label })
        // the single "assets" account is folded into the head
        assertEquals(listOf("bank", "ewallet"), heads[0].children.map { it.label })
        assertEquals(listOf("bca", "jago"), heads[0].children[0].children.map { it.label })
        val rows = AccountTree.flatten(heads, setOf("#Asset", "assets:bank", "assets:bank:jago"))
        assertEquals("main", rows.first { it.account == "assets:bank:jago:main" }.label)
        assertEquals(TreeRow.Kind.Leaf, rows.first { it.account == "assets:bank:jago:main" }.kind)
        assertEquals(BigDecimal("14588000"), rows.first { it.account == "assets:bank:jago:main" }.amount.single().quantity)
        assertEquals(TreeRow.Kind.Head, rows.first { it.label == "Expenses" }.kind)
    }

    @Test fun listLinesFollowTheMockup() {
        val shop = TxnView.summarize(txns.first { it.payee == "Superindo" }, known)
        assertEquals(TxnKind.Spending, shop.kind)
        assertEquals("food:groceries", Accounts.short(shop.lead!!.account))
        assertEquals("jago:main", Accounts.short(shop.other!!.account))
        assertEquals(BigDecimal("412000"), shop.amount.single().quantity)
        val salary = TxnView.summarize(txns.first { it.payee == "Salary" }, known)
        assertEquals(TxnKind.Income, salary.kind)
        assertEquals("assets:bank:bca", salary.lead!!.account)
        assertEquals(BigDecimal("12500000"), salary.amount.single().quantity)
        assertEquals(TxnKind.Transfer, TxnView.summarize(txns.first { it.payee == "Opening balances" }, known).kind)
    }

    private val rp = AmountStyle.of(java.util.Locale.forLanguageTag("id-ID"))

    @Test fun addFormWritesTheSimpleEntry() {
        val f = AddForm(kind = TxnKind.Spending, amount = "45000", category = "expenses:food:eating-out", account = "assets:ewallet:gopay", description = "Kopi Kenangan")
        val today = LocalDate.of(2026, 12, 20)
        assertEquals(emptyList<Any>(), f.problems(today, "IDR", rp))
        assertEquals(
            "2026-12-20 * \"Kopi Kenangan\" \"less sugar\"\n  expenses:food:eating-out  45000 IDR\n  assets:ewallet:gopay\n",
            f.copy(note = "less sugar").preview(today, "IDR", rp),
        )
        val inc = f.copy(kind = TxnKind.Income, category = "revenue:salary", account = "assets:bank:bca", date = DateChoice.Yesterday, status = Status.Cleared)
        assertTrue(inc.copy(status = Status.Pending).preview(today, "IDR", rp).startsWith("2026-12-19 ! \"Kopi Kenangan\" \"\"\n  assets:bank:bca"))
        val split = f.startSplit().copy(lines = listOf(SplitLine("expenses:food:eating-out"), SplitLine("expenses:food:groceries", "5.000"), SplitLine("assets:ewallet:gopay")))
        assertEquals(3, split.draft(today, "IDR", rp).postings.size)
        assertEquals(BigDecimal("5000"), split.draft(today, "IDR", rp).postings[1].amount!!.quantity)
    }

    @Test fun chipsComeFromTheJournal() {
        val cats = AddChoices.ranked(txns, known, AddChoices.categoryTypes(TxnKind.Spending))
        assertTrue(cats.map { it.account }.containsAll(listOf("expenses:food:groceries", "expenses:food:eating-out")))
        assertEquals("Eating out", cats.first { it.account == "expenses:food:eating-out" }.label)
        val payees = AddChoices.payees(txns, known, "")
        val kopi = payees.first { it.payee == "Kopi Kenangan" }
        assertEquals("expenses:food:eating-out", kopi.category)
        assertEquals("assets:ewallet:gopay", kopi.account)
    }

    @Test fun filtersBecomeVisibleQueryTerms() {
        val f = Filters(period = "thismonth", account = "food", status = Status.Pending, description = "kopi kenangan", amountAtLeast = "100000")
        assertEquals("date:thismonth acct:food status:! desc:kopi.kenangan amt:>=100000", f.query())
    }

    @Test fun settingsRoundTrip() {
        val s = AppSettings(source = JournalSource.GitRepo("https://example.invalid/ledger.git", "main", "me"), mainFile = "2026.journal")
        assertEquals(s, AppSettings.fromJson(s.toJson()))
        assertEquals(AppSettings(), AppSettings.fromJson("not json"))
    }
}
