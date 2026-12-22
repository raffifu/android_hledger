package app.hledgerapp.core

/**
 * Turns the search box text into rledger query arguments without ever running a shell.
 * Quotes work as on the command line ('...' and "..."), and a term may never look like an option,
 * so a query can't become -f /etc/passwd or -o somefile.
 */
object QueryGuard {
    const val MAX_LENGTH = 1000
    const val MAX_TERMS = 30

    sealed interface Result {
        data class Ok(val terms: List<String>) : Result
        data class Invalid(val reason: Reason, val detail: String = "") : Result
    }

    enum class Reason { TooLong, TooManyTerms, UnclosedQuote, LooksLikeOption }

    fun split(query: String): Result {
        if (query.length > MAX_LENGTH) return Result.Invalid(Reason.TooLong)
        val terms = ArrayList<String>()
        val cur = StringBuilder()
        var inTerm = false
        var quote: Char? = null
        var i = 0
        while (i < query.length) {
            val c = query[i]
            when {
                quote != null -> {
                    if (c == quote) quote = null
                    else if (c == '\\' && quote == '"' && i + 1 < query.length && query[i + 1] in "\"\\") {
                        cur.append(query[i + 1]); i++
                    } else cur.append(c)
                }
                c == '\'' || c == '"' -> { quote = c; inTerm = true }
                c == '\\' && i + 1 < query.length -> { cur.append(query[i + 1]); inTerm = true; i++ }
                c.isWhitespace() -> {
                    if (inTerm) { terms.add(cur.toString()); cur.setLength(0); inTerm = false }
                }
                else -> { cur.append(c); inTerm = true }
            }
            i++
        }
        if (quote != null) return Result.Invalid(Reason.UnclosedQuote)
        if (inTerm) terms.add(cur.toString())
        if (terms.size > MAX_TERMS) return Result.Invalid(Reason.TooManyTerms)
        terms.firstOrNull { it.startsWith("-") }?.let { return Result.Invalid(Reason.LooksLikeOption, it) }
        return Result.Ok(terms)
    }

    /** Quotes a term back for the search box when it has spaces or quotes in it. */
    fun quote(term: String): String =
        if (term.isNotEmpty() && term.none { it.isWhitespace() || it == '\'' || it == '"' || it == '\\' }) term
        else "'" + term.replace("'", "'\"'\"'") + "'"

    fun join(terms: List<String>): String = terms.joinToString(" ") { quote(it) }
}

/** Builds rledger query terms from the filter sheet's choices. Every filter stays visible as text in the search box. */
object QueryBuilder {
    /** Regular-expression characters escaped, so an account name matches literally. */
    fun escapeRegex(s: String): String = s.replace(Regex("""[\\.^$|?*+()\[\]{}]""")) { "\\" + it.value }

    fun account(name: String, exact: Boolean = false): String =
        "acct:" + (if (exact) "^" + escapeRegex(name) + "(:|$)" else escapeRegex(name))

    /** A description filter from free text: spaces become regex dots so it stays one term. */
    fun description(text: String): String? =
        text.trim().takeIf { it.isNotEmpty() }?.let { "desc:" + escapeRegex(it).replace(Regex("""\s+"""), ".") }

    fun payee(name: String): String = "payee:^" + escapeRegex(name) + "$"

    fun status(s: Status): String = "status:" + s.mark

    fun tag(name: String): String = "tag:$name"

    /** Entries with a posting of at least [n]; null unless [n] is plain digits. */
    fun amountAtLeast(n: String): String? = n.trim().takeIf { it.matches(Regex("""\d+""")) }?.let { "amt:$it" }

    fun period(p: Period): String? = when (p) {
        Period.ThisMonth -> "date:thismonth"
        Period.ThisYear -> "date:thisyear"
        Period.AllTime -> null
        is Period.Custom -> "date:${p.start}..${p.end}"
    }

}

/**
 * Quotes a value as a BQL string literal. BQL literals have no escapes, so quotes and control characters become
 * regex escapes (`\x27`). Right after an odd run of backslashes that backslash is already there, so only `x27` follows.
 */
object Bql {
    fun literal(s: String): String {
        val sb = StringBuilder("'")
        var run = 0 // backslashes just written
        for (c in s) {
            if (c == '\'' || c < ' ') sb.append((if (run % 2 == 1) "x" else "\\x") + "%02X".format(c.code))
            else sb.append(c)
            run = if (c == '\\') run + 1 else 0
        }
        return sb.append('\'').toString()
    }

    /** A user's pattern as a case-insensitive regex literal, like hledger's searches. */
    fun regex(v: String) = literal("(?i)$v")

    // A term's value is a regex, as with rledger's; literal() is the only thing between it and the query.
    private fun matches(column: String, v: String) = "$column ~ ${regex(v)}"

    /** True when every `)` closes a `(` and none stays open, ignoring quoted text: raw `where` text can't break out of its wrapper. */
    fun balanced(s: String): Boolean {
        var depth = 0
        var quote: Char? = null
        for (c in s) when {
            quote != null -> if (c == quote) quote = null
            c == '\'' || c == '"' -> quote = c
            c == '(' -> depth++
            c == ')' -> if (--depth < 0) return false
        }
        return depth == 0 && quote == null
    }

    private val AMOUNT = Regex("""\d{1,15}(\.\d{1,10})?""")

    /** The number of an `amt:` term: plain digits, so nothing but a number reaches the query. */
    fun amount(v: String): String = v.takeIf { AMOUNT.matches(it) }
        ?: throw LedgerError.QueryInvalid("\"$v\" isn't an amount like 50000")

    // shortcut: BQL has no way to scan meta values, so match the text of str(meta) ("key: value, ..."); upgrade if rledger gains one.
    private val TAG = Regex("""[\w/.-]+""")

    /** One short term as a BQL condition on entries; null when it isn't a short term this guard knows. */
    fun term(t: String): String? {
        val key = t.substringBefore(':')
        val v = t.substringAfter(':', "")
        return when {
            ':' !in t || key == "desc" -> (if (':' in t) v else t).let { "(${matches("payee", it)} OR ${matches("narration", it)})" }
            key == "payee" -> matches("payee", v)
            key == "acct" -> "has_account(${regex(v)})"
            key == "tag" -> v.removePrefix("#").takeIf { TAG.matches(it) }?.let { "(${literal(it)} IN tags OR str(meta) ~ ${literal(": " + QueryBuilder.escapeRegex(it) + "[,}]")})" }
                ?: throw LedgerError.QueryInvalid("\"$v\" isn't a tag name like trip or 2026-bali")
            key == "status" -> when (v) {
                "!" -> "flag = '!'"
                "*" -> "flag = '*'"
                "" -> "TRUE"
                else -> throw LedgerError.QueryInvalid("status: takes ! or *")
            }
            else -> null
        }
    }
}
