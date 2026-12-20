package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.AccountType
import app.hledgerapp.core.MixedAmount
import app.hledgerapp.core.Posting
import app.hledgerapp.core.Recap
import app.hledgerapp.core.Subreport
import app.hledgerapp.core.Transaction

/** One line of the accounts tree. Amounts are hledger's; the tree is only built from account names. */
data class TreeRow(
    val key: String,
    val label: String,
    val amount: MixedAmount,
    val depth: Int,
    val kind: Kind,
    /** The full account name, for opening its register. Null on section heads. */
    val account: String?,
    val expanded: Boolean,
    val section: AccountType,
) {
    enum class Kind { Head, Branch, Leaf }
}

object AccountTree {
    data class Node(val key: String, val label: String, val account: String?, val amount: MixedAmount, val children: List<Node>, val section: AccountType)

    private fun sectionType(title: String, index: Int, isIncome: Boolean): AccountType = when {
        isIncome -> if (index == 0) AccountType.Revenue else AccountType.Expense
        title.startsWith("Liab", ignoreCase = true) -> AccountType.Liability
        title.startsWith("Equity", ignoreCase = true) -> AccountType.Equity
        else -> AccountType.Asset
    }

    private fun section(s: Subreport, type: AccountType): Node {
        val names = s.rows.map { it.account }.toSet()
        fun parentOf(a: String): String? {
            var p = a
            while (p.contains(':')) {
                p = p.substringBeforeLast(':')
                if (p in names) return p
            }
            return null
        }
        val byParent = s.rows.groupBy { parentOf(it.account) }
        fun build(parent: String?): List<Node> = (byParent[parent] ?: emptyList()).map { r ->
            val label = if (parent != null) r.account.removePrefix("$parent:") else r.account
            Node(r.account, label, r.account, r.balance, build(r.account), type)
        }
        var roots = build(null)
        // A single top account ("assets") is the section itself: show its children right under the head.
        if (roots.size == 1 && roots[0].children.isNotEmpty()) roots = roots[0].children
        return Node("#${type.name}", s.title, null, s.total, roots, type)
    }

    fun sections(recap: Recap): List<Node> =
        recap.balanceSheet.subreports.mapIndexed { i, s -> section(s, sectionType(s.title, i, false)) } +
            recap.incomeStatement.subreports.mapIndexed { i, s -> section(s, sectionType(s.title, i, true)) }

    fun flatten(heads: List<Node>, expanded: Set<String>): List<TreeRow> {
        val out = ArrayList<TreeRow>()
        fun walk(n: Node, depth: Int) {
            val open = n.key in expanded
            val kind = when {
                depth == 0 -> TreeRow.Kind.Head
                n.children.isNotEmpty() -> TreeRow.Kind.Branch
                else -> TreeRow.Kind.Leaf
            }
            out += TreeRow(n.key, n.label, n.amount, depth, kind, n.account, open, n.section)
            if (open) n.children.forEach { walk(it, depth + 1) }
        }
        heads.forEach { walk(it, 0) }
        return out
    }

    /** Opens every section head and, under it, branches down to the first level. */
    fun defaultExpanded(heads: List<Node>): Set<String> = heads.map { it.key }.toSet()
}

enum class TxnKind { Spending, Income, Transfer }

/** How the list shows a transaction: which posting leads, which is the other side, and its amount as hledger gave it. */
data class TxnSummary(val kind: TxnKind, val lead: Posting?, val other: Posting?, val amount: MixedAmount)

object TxnView {
    fun postingType(p: Posting, known: List<AccountInfo>): AccountType? =
        p.tags.firstOrNull { it.first == "type" }?.second?.let { AccountType.fromCode(it.take(1))?.group }
            ?: Accounts.typeOf(p.account, known)

    fun summarize(t: Transaction, known: List<AccountInfo>): TxnSummary {
        val ps = t.postings.filter { it.real }.ifEmpty { t.postings }
        fun type(p: Posting) = postingType(p, known)
        fun pos(p: Posting) = p.amounts.any { it.quantity.signum() > 0 }
        fun neg(p: Posting) = p.amounts.any { it.quantity.signum() < 0 }
        val expense = ps.firstOrNull { type(it) == AccountType.Expense && pos(it) }
        if (expense != null) {
            val sources = ps.filter { it !== expense && type(it) != AccountType.Expense && neg(it) }
            val from = sources.firstOrNull()
            // With exactly one source, its amount is the whole spend, even across several expense lines.
            val amt = if (sources.size == 1) from!!.amounts.map { it.abs() } else expense.amounts
            return TxnSummary(TxnKind.Spending, expense, from, amt)
        }
        val revenue = ps.firstOrNull { type(it) == AccountType.Revenue && neg(it) }
        if (revenue != null) {
            val into = ps.firstOrNull { it !== revenue && pos(it) }
            return TxnSummary(TxnKind.Income, into, revenue, into?.amounts ?: revenue.amounts.map { it.abs() })
        }
        val to = ps.firstOrNull { pos(it) }
        val from = ps.firstOrNull { it !== to && neg(it) }
        return TxnSummary(TxnKind.Transfer, to, from, to?.amounts ?: emptyList())
    }
}
