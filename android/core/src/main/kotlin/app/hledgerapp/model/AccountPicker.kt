package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.AccountType

/**
 * The account picker on the add and edit screen: every account in the journal as a tree of its colon-separated
 * parts. Siblings at every level come most used first, counting the postings of an account and all its
 * subaccounts, so the accounts people pick most are near the top. Ties go alphabetically.
 */
object AccountPicker {
    /** One part of an account name. [account] is the full name up to this part; [exists] when it is a real account. */
    data class Node(
        val account: String,
        val name: String,
        /** Postings to this account and every account under it. */
        val uses: Int,
        val exists: Boolean,
        val children: List<Node>,
    )

    /** One visible line of the picker. */
    data class Row(
        val account: String,
        val name: String,
        val depth: Int,
        val uses: Int,
        val hasChildren: Boolean,
        val expanded: Boolean,
        /** Only real accounts can be picked; a bare parent like "Expenses" only opens and closes. */
        val pickable: Boolean,
    )

    /** The tree of every declared account and every account with postings, sorted by use. */
    fun tree(known: List<AccountInfo>, usage: Map<String, Int>): List<Node> {
        val names = (known.map { it.name } + usage.keys).filter { it.isNotBlank() }.toSortedSet()
        return build("", names.toList(), names, usage)
    }

    private fun build(prefix: String, names: List<String>, all: Set<String>, usage: Map<String, Int>): List<Node> {
        val depth = if (prefix.isEmpty()) 0 else prefix.count { it == ':' } + 1
        return names.groupBy { it.split(':')[depth] }.map { (part, under) ->
            val account = if (prefix.isEmpty()) part else "$prefix:$part"
            val children = build(account, under.filter { it.length > account.length && it.startsWith("$account:") }, all, usage)
            Node(account, part, (usage[account] ?: 0) + children.sumOf { it.uses }, account in all, children)
        }.sortedWith(order)
    }

    private val order = compareByDescending<Node> { it.uses }.thenBy { it.name.lowercase() }.thenBy { it.name }

    /**
     * The lines to show. Without a search, children show under the accounts in [expanded]. With one, every account
     * whose full name holds all the search's words shows, with the parents that lead to it opened.
     */
    fun rows(tree: List<Node>, expanded: Set<String>, query: String = ""): List<Row> {
        val words = query.trim().lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val out = ArrayList<Row>()
        if (words.isEmpty()) {
            fun walk(nodes: List<Node>, depth: Int) {
                for (n in nodes) {
                    val open = n.account in expanded && n.children.isNotEmpty()
                    out += row(n, depth, open)
                    if (open) walk(n.children, depth + 1)
                }
            }
            walk(tree, 0)
        } else {
            fun matches(n: Node) = n.exists && words.all { n.account.lowercase().contains(it) }
            fun hasMatch(n: Node): Boolean = matches(n) || n.children.any(::hasMatch)
            fun walk(nodes: List<Node>, depth: Int) {
                for (n in nodes) {
                    if (!hasMatch(n)) continue
                    val open = n.children.any(::hasMatch)
                    out += row(n, depth, open)
                    if (open) walk(n.children, depth + 1)
                }
            }
            walk(tree, 0)
        }
        return out
    }

    private fun row(n: Node, depth: Int, open: Boolean) = Row(n.account, n.name, depth, n.uses, n.children.isNotEmpty(), open, n.exists)

    /**
     * What starts open: the top accounts of the row's [types] (Expenses for "Spent on"), and the parents of the
     * account already chosen, so it is in view.
     */
    fun startExpanded(tree: List<Node>, types: Set<AccountType>, known: List<AccountInfo>, selected: String = ""): Set<String> {
        val open = tree.filter { Accounts.typeOf(it.account, known) in types }.map { it.account }.toMutableSet()
        val parts = selected.split(':')
        for (i in 1 until parts.size) open += parts.take(i).joinToString(":")
        return open
    }

    fun toggle(expanded: Set<String>, account: String): Set<String> =
        if (account in expanded) expanded - account else expanded + account

    /** A typed name that isn't an account yet, to offer as a new one; the save's check says if it's not allowed. */
    fun newAccount(tree: List<Node>, query: String): String? {
        val q = query.trim()
        if (q.isEmpty() || q.any { it.isWhitespace() }) return null
        fun exists(nodes: List<Node>): Boolean = nodes.any { (it.exists && it.account == q) || exists(it.children) }
        return if (exists(tree)) null else q
    }
}
