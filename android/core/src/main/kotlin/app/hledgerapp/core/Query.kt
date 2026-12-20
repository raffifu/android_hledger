package app.hledgerapp.core

/**
 * Turns the search box text into hledger query arguments without ever running a shell.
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

/** Builds hledger query terms from the filter sheet's choices. Every filter stays visible as text in the search box. */
object QueryBuilder {
    /** Regular-expression characters escaped, so an account name matches literally. */
    fun escapeRegex(s: String): String = s.replace(Regex("""[\\.^$|?*+()\[\]{}]""")) { "\\" + it.value }

    fun account(name: String, exact: Boolean = false): String =
        "acct:" + (if (exact) "^" + escapeRegex(name) + "(:|$)" else escapeRegex(name))

    /** A description filter from free text: spaces become regex dots so it stays one term. */
    fun description(text: String): String? =
        text.trim().takeIf { it.isNotEmpty() }?.let { "desc:" + escapeRegex(it).replace(Regex("""\s+"""), ".") }

    fun payee(name: String): String = "payee:^" + escapeRegex(name) + "$"

    fun amountAtLeast(n: String): String? = n.trim().takeIf { it.matches(Regex("""\d+""")) }?.let { "amt:>=$it" }

    fun status(s: Status): String = "status:" + s.mark

    fun tag(name: String, value: String? = null): String = if (value.isNullOrEmpty()) "tag:$name" else "tag:$name=$value"

    fun period(p: Period): String? = when (p) {
        Period.ThisMonth -> "date:thismonth"
        Period.ThisYear -> "date:thisyear"
        Period.AllTime -> null
        is Period.Custom -> "date:${p.start}..${p.end}"
    }

    /** "Plain words match account names, as in hledger": offers desc:word for a bare word. */
    fun suggestDescription(terms: List<String>): List<String>? {
        val i = terms.indexOfFirst { !it.contains(':') }
        if (i < 0) return null
        return terms.toMutableList().also { it[i] = "desc:" + it[i] }
    }
}
