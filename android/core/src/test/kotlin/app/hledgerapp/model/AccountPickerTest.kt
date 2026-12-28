package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.AccountType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountPickerTest {
    private val known = listOf(
        "Assets:Bank:Alpha", "Assets:Bank:Beta", "Assets:Cash", "Assets:Wallet:Zeta",
        "Expenses:Food:Snacks", "Expenses:Food:Dinner", "Expenses:Fun", "Expenses:Home:Rent", "Expenses:Home",
        "Income:Pay",
    ).map { AccountInfo(it, null) }

    private val usage = mapOf(
        "Assets:Bank:Alpha" to 3, "Assets:Bank:Beta" to 9, "Assets:Cash" to 4,
        "Expenses:Food:Snacks" to 2, "Expenses:Food:Dinner" to 2, "Expenses:Fun" to 5, "Expenses:Home:Rent" to 1,
        "Income:Pay" to 1,
    )

    private val tree = AccountPicker.tree(known, usage)

    @Test fun treeHasEveryAccountUnderItsParents() {
        assertEquals(listOf("Assets", "Expenses", "Income"), tree.map { it.name })
        val assets = tree.first { it.name == "Assets" }
        assertEquals(setOf("Bank", "Cash", "Wallet"), assets.children.map { it.name }.toSet())
        val bank = assets.children.first { it.name == "Bank" }
        assertEquals("Assets:Bank", bank.account)
        assertFalse("a bare parent is not an account", bank.exists)
        assertTrue(bank.children.all { it.exists })
    }

    @Test fun siblingsAreMostUsedFirstCountingSubaccounts() {
        // Assets 16, Expenses 10, Income 1
        assertEquals(listOf(16, 10, 1), tree.map { it.uses })
        val assets = tree[0]
        // Bank 12 (9 + 3), Cash 4, Wallet 0
        assertEquals(listOf("Bank", "Cash", "Wallet"), assets.children.map { it.name })
        assertEquals(listOf("Beta", "Alpha"), assets.children[0].children.map { it.name })
        // Fun 5 beats Food 4 (2 + 2), then Home 1
        assertEquals(listOf("Fun", "Food", "Home"), tree[1].children.map { it.name })
    }

    @Test fun tiesGoAlphabetically() {
        val food = tree[1].children.first { it.name == "Food" }
        assertEquals(listOf("Dinner", "Snacks"), food.children.map { it.name })
        val t = AccountPicker.tree(listOf("Expenses:b", "Expenses:A", "Expenses:c").map { AccountInfo(it, null) }, emptyMap())
        assertEquals(listOf("A", "b", "c"), t[0].children.map { it.name })
    }

    @Test fun accountsWithPostingsButNoOpenStillShow() {
        val t = AccountPicker.tree(emptyList(), mapOf("Expenses:Gifts" to 2))
        assertEquals("Expenses:Gifts", t[0].children.single().account)
        assertTrue(t[0].children.single().exists)
    }

    @Test fun rowsShowChildrenOnlyUnderOpenedAccounts() {
        val closed = AccountPicker.rows(tree, emptySet())
        assertEquals(listOf("Assets", "Expenses", "Income"), closed.map { it.account })
        assertTrue(closed.all { it.depth == 0 && !it.expanded })
        assertFalse(closed[0].pickable)

        val rows = AccountPicker.rows(tree, setOf("Expenses", "Expenses:Home"))
        assertEquals(
            listOf("Assets", "Expenses", "Expenses:Fun", "Expenses:Food", "Expenses:Home", "Expenses:Home:Rent", "Income"),
            rows.map { it.account },
        )
        val home = rows.first { it.account == "Expenses:Home" }
        assertEquals(1, home.depth)
        assertTrue(home.expanded && home.hasChildren && home.pickable)
        assertEquals(2, rows.first { it.account == "Expenses:Home:Rent" }.depth)
    }

    @Test fun searchShowsMatchesWithTheirParentsOpened() {
        val rows = AccountPicker.rows(tree, emptySet(), "bank")
        assertEquals(listOf("Assets", "Assets:Bank", "Assets:Bank:Beta", "Assets:Bank:Alpha"), rows.map { it.account })
        assertTrue(rows.take(2).all { it.expanded })

        val two = AccountPicker.rows(tree, emptySet(), "  FOOD  sn ")
        assertEquals(listOf("Expenses", "Expenses:Food", "Expenses:Food:Snacks"), two.map { it.account })

        assertTrue(AccountPicker.rows(tree, emptySet(), "nothing-like-this").isEmpty())
    }

    @Test fun startsWithTheRowsTypeOpenAndTheChosenAccountInView() {
        val open = AccountPicker.startExpanded(tree, setOf(AccountType.Expense), known, selected = "Assets:Bank:Beta")
        assertEquals(setOf("Expenses", "Assets", "Assets:Bank"), open)
        val rows = AccountPicker.rows(tree, open)
        assertTrue(rows.any { it.account == "Assets:Bank:Beta" })
        assertTrue(rows.any { it.account == "Expenses:Fun" })
        assertFalse(rows.any { it.account == "Income:Pay" })
    }

    @Test fun toggleOpensAndCloses() {
        val once = AccountPicker.toggle(emptySet(), "Assets")
        assertEquals(setOf("Assets"), once)
        assertEquals(emptySet<String>(), AccountPicker.toggle(once, "Assets"))
    }

    @Test fun typedNameIsOfferedOnlyWhenNew() {
        assertEquals("Expenses:Gifts", AccountPicker.newAccount(tree, " Expenses:Gifts "))
        assertNull(AccountPicker.newAccount(tree, "Expenses:Fun"))
        assertNull(AccountPicker.newAccount(tree, ""))
        assertNull(AccountPicker.newAccount(tree, "two words"))
        // a bare parent isn't an account yet, so it can be offered
        assertEquals("Assets:Bank", AccountPicker.newAccount(tree, "Assets:Bank"))
    }
}
