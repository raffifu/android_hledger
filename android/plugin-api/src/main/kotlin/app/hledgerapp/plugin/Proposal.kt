package app.hledgerapp.plugin

import kotlinx.serialization.Serializable

/** Which way the money went, as the Add screen's three kinds. */
@Serializable
enum class Flow { Spending, Income, Transfer }

/** One button on the notification and the inbox: a label and the account it books to. [key] is the plugin's own id for it. */
@Serializable
data class Choice(val label: String, val account: String, val key: String? = null)

@Serializable
data class Tag(val name: String, val value: String)

/**
 * A ready entry from a plugin, in the journal's own terms except the amount style, which the core takes from the journal.
 *
 * Spending: [target] (the category) gets [amount], [account] gives it. Income: [account] gets it from [target].
 * Transfer: [target] gets it from [account].
 */
@Serializable
data class Proposal(
    val pluginId: String,
    /** Unique within the plugin, and the value of the plugin's tag on the entry: `jago:<id>`. */
    val id: String,
    /** Local date, yyyy-mm-dd. */
    val date: String,
    /** Whole units of the journal's main commodity (Rupiah). Always positive. */
    val amount: Long,
    val payee: String,
    val flow: Flow,
    /** The money account: the Jago pocket it left or arrived in. */
    val account: String,
    /** The other side when it's known (a picked category, a fixed account); null while it waits for a pick. */
    val target: String? = null,
    /** Buttons, likeliest first. The notification shows the first two and Other. */
    val choices: List<Choice> = emptyList(),
    /** Tags besides the plugin's own id tag, for example method:qris. */
    val tags: List<Tag> = emptyList(),
    /** Short text after the amount on the notification: "QRIS". */
    val detail: String = "",
    /** Opens the Add screen with the note field showing (card and partner spends that name no merchant). */
    val askNote: Boolean = false,
    /** True: write it without asking once [target] is known. */
    val auto: Boolean = false,
    /** The plugin's own revision of the item, handed back in [Plugin.onResolved]. */
    val revision: Int = 0,
) {
    val key: String get() = "$pluginId:$id"

    /** The entry's comment: `jago:01JFX7Q2, method:qris`, which hledger reads as tags. */
    fun comment(): String = (listOf(Tag(pluginId, id)) + tags).joinToString(", ") { "${it.name}:${clean(it.value)}" }

    private fun clean(v: String) = v.replace(Regex("""[,;\r\n\t]"""), " ").trim()
}
