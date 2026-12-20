package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.Transaction

/**
 * A tap on a widget, a launcher shortcut or a reminder: open Add with the kind chosen, or with a payee's accounts from
 * last time. It only fills a form; you still save it yourself, so another app sending these extras can't add anything.
 */
data class LaunchRequest(val kind: TxnKind, val payee: String? = null) {

    /** The form to open. A payee is looked up in the recent entries when you tap, so old accounts are never used. */
    fun form(recent: List<Transaction>, known: List<AccountInfo>): AddForm {
        val p = payee
        if (p != null) {
            val r = AddChoices.payees(recent, known, "", limit = 200).firstOrNull { it.payee.equals(p, ignoreCase = true) }
            if (r != null) return AddForm(kind = r.kind, category = r.category, account = r.account, description = r.payee)
            return AddForm(kind = kind, description = p)
        }
        return AddForm(kind = kind)
    }

    companion object {
        const val ACTION_ADD = "app.hledgerapp.action.ADD"
        const val EXTRA_KIND = "kind"
        const val EXTRA_PAYEE = "payee"
        /** Set on the reminder's Add spending button, so opening Add also clears the reminder. */
        const val EXTRA_FROM_REMINDER = "fromReminder"

        /** Null when the intent isn't an add request. An unknown kind is ignored and Add opens on Spending. */
        fun parse(action: String?, kind: String?, payee: String?): LaunchRequest? {
            if (action != ACTION_ADD) return null
            val k = TxnKind.entries.firstOrNull { it.name.equals(kind?.trim(), ignoreCase = true) } ?: TxnKind.Spending
            val p = payee?.trim()?.take(200)?.ifBlank { null }
            return LaunchRequest(k, p)
        }
    }
}
