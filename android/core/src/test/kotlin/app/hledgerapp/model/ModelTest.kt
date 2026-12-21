package app.hledgerapp.model

import app.hledgerapp.core.AmountStyle
import app.hledgerapp.core.Recorded
import app.hledgerapp.core.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal
import java.time.LocalDate

class ModelTest {
    private val recap = Recorded.recap
    private val known = Recorded.accounts
    private val txns = Recorded.transactions

    @Test fun treeShowsSectionsWithHledgersTotals() {
        val heads = AccountTree.sections(recap)
        assertEquals(listOf("Assets", "Liabilities", "Equity", "Revenues", "Expenses"), heads.map { it.label })
        // the single "Assets" account is folded into the head
        assertEquals(listOf("Bank", "Ewallet"), heads[0].children.map { it.label })
        assertEquals(listOf("BCA", "Jago"), heads[0].children[0].children.map { it.label })
        val rows = AccountTree.flatten(heads, setOf("#Asset", "Assets:Bank", "Assets:Bank:Jago"))
        assertEquals("Main", rows.first { it.account == "Assets:Bank:Jago:Main" }.label)
        assertEquals(TreeRow.Kind.Leaf, rows.first { it.account == "Assets:Bank:Jago:Main" }.kind)
        assertEquals(BigDecimal("14588000"), rows.first { it.account == "Assets:Bank:Jago:Main" }.amount.single().quantity)
        assertEquals(TreeRow.Kind.Head, rows.first { it.label == "Expenses" }.kind)
    }

    @Test fun listLinesFollowTheMockup() {
        val shop = TxnView.summarize(txns.first { it.payee == "Superindo" }, known)
        assertEquals(TxnKind.Spending, shop.kind)
        assertEquals("Food:Groceries", Accounts.short(shop.lead!!.account))
        assertEquals("Jago:Main", Accounts.short(shop.other!!.account))
        assertEquals(BigDecimal("412000"), shop.amount.single().quantity)
        val salary = TxnView.summarize(txns.first { it.payee == "Salary" }, known)
        assertEquals(TxnKind.Income, salary.kind)
        assertEquals("Assets:Bank:BCA", salary.lead!!.account)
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
        assertTrue(cats.map { it.account }.containsAll(listOf("Expenses:Food:Groceries", "Expenses:Food:Eating-Out")))
        assertEquals("Eating Out", cats.first { it.account == "Expenses:Food:Eating-Out" }.label)
        val payees = AddChoices.payees(txns, known, "")
        val kopi = payees.first { it.payee == "Kopi Kenangan" }
        assertEquals("Expenses:Food:Eating-Out", kopi.category)
        assertEquals("Assets:Ewallet:Gopay", kopi.account)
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
