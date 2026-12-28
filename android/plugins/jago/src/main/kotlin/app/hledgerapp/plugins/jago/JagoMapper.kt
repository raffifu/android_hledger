package app.hledgerapp.plugins.jago

import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.Flow
import app.hledgerapp.plugin.Proposal
import app.hledgerapp.plugin.Tag
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.OffsetDateTime
import java.time.ZoneId

/** A call to the Worker that failed and is tried again on the next sync. */
@Serializable
data class PendingWritten(val id: String, val skipped: Boolean, val categoryId: String? = null, val version: Int = 0)

/** The plugin's settings, kept as JSON in its own storage. The phone token is kept apart, encrypted. */
@Serializable
data class JagoConfig(
    val url: String = "",
    /** Left from code pairing; unused since Google sign-in. */
    val role: String? = null,
    /** The Google account this phone is signed in with. Its own ledger is the only one it sees. */
    val email: String? = null,
    /** The Worker's `now` from the last queue read, passed back as `since`. */
    val since: String? = null,
    val lastFullSync: Long = 0,
    val lastSync: Long = 0,
    /** Pocket name (an alias below, or as Jago prints it) to the journal's asset account. */
    val pockets: Map<String, String> = emptyMap(),
    /** Pocket number to the name the owner gave it. Wins over the name Jago printed. */
    val pocketAliases: Map<String, String> = emptyMap(),
    /** Pocket number to the name Jago printed beside it in some mail ("SDC • 5056..."), learnt on sync. */
    val seenPocketNames: Map<String, String> = emptyMap(),
    /** Every pocket number the Worker has sent, so each can be named in settings. */
    val knownPocketNumbers: List<String> = emptyList(),
    /** Worker category id to the journal's account, when it differs from the category's own. */
    val categories: Map<String, String> = emptyMap(),
    /** The Worker's fixed accounts (assets:cash, expenses:fees, income:transfers...) to the journal's. */
    val fixed: Map<String, String> = emptyMap(),
    /** Write fees, Sadaqah, top-ups, own transfers, money in and cash withdrawals without asking. */
    val autoWrite: Boolean = true,
    val knownCategories: List<JagoCategory> = emptyList(),
    val knownPockets: List<String> = emptyList(),
    val knownFixed: List<String> = emptyList(),
    val pushEndpoint: String? = null,
    val pending: List<PendingWritten> = emptyList(),
    /** Inbox items carry the Worker's transaction since this was set, so they follow later changes to the maps. */
    val inboxSources: Boolean = false,
)

/** Turns the Worker's transactions into proposals in the journal's own accounts. Pure, so it's tested on the JVM. */
object JagoMapper {
    val ZONE: ZoneId = ZoneId.of("Asia/Jakarta")

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The transaction as it rides in [Proposal.source], so the proposal can be built again with newer settings. */
    fun encodeSource(t: JagoTxn): String = json.encodeToString(JagoTxn.serializer(), t)

    fun decodeSource(s: String?): JagoTxn? = s?.let { runCatching { json.decodeFromString(JagoTxn.serializer(), it) }.getOrNull() }

    fun slug(s: String): String = s.lowercase().map { if (it.isLetterOrDigit()) it else '-' }.joinToString("").trim('-').replace(Regex("-+"), "-").ifEmpty { "main" }

    /**
     * The readable pocket a transaction used: the owner's alias for its number, else the name Jago printed in this
     * mail, else the name Jago printed beside the same number in another mail, else the bare number, else Main.
     * Newer QRIS mails show only the number, so without this they'd all land in Main.
     */
    fun pocketName(t: JagoTxn, cfg: JagoConfig): String {
        val number = t.sourceAccount?.takeIf { it.isNotBlank() }
        number?.let { n -> cfg.pocketAliases[n]?.takeIf { it.isNotBlank() }?.let { return it } }
        t.pocket?.takeIf { it.isNotBlank() }?.let { return it }
        number?.let { n -> cfg.seenPocketNames[n]?.let { return it }; return n }
        return "Main"
    }

    /** The name a pocket number goes by: the owner's alias, else the name Jago printed beside it, else null. */
    fun numberName(number: String, cfg: JagoConfig): String? =
        cfg.pocketAliases[number]?.takeIf { it.isNotBlank() } ?: cfg.seenPocketNames[number]

    /** The pockets for the account map: bare numbers that have a name since show as that name. */
    fun pocketList(cfg: JagoConfig): List<String> =
        cfg.knownPockets.map { k -> if (k in cfg.knownPocketNumbers) numberName(k, cfg) ?: k else k }
            .plus(cfg.pocketAliases.values.filter { it.isNotBlank() })
            .distinct().sorted().ifEmpty { listOf("Main") }

    /** Pocket numbers with the name Jago printed beside them, from transactions that show both. */
    fun learnPocketNames(items: List<JagoTxn>, cfg: JagoConfig): Map<String, String> =
        cfg.seenPocketNames + items.mapNotNull { t ->
            val n = t.sourceAccount?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val p = t.pocket?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            n to p
        }

    /** The pocket's account: the map, else a journal account ending in jago:<pocket>, else assets:jago:<pocket>. */
    fun pocketAccount(pocket: String?, cfg: JagoConfig, accounts: List<String>): String {
        val name = pocket?.takeIf { it.isNotBlank() } ?: "Main"
        cfg.pockets[name]?.let { return it }
        val leaf = "jago:" + slug(name)
        return accounts.firstOrNull { it.startsWith("assets", true) && (it.endsWith(":$leaf", true) || it.equals(leaf, true)) } ?: "assets:jago:${slug(name)}"
    }

    fun categoryAccount(c: JagoCategory, cfg: JagoConfig): String = cfg.categories[c.id] ?: c.account

    fun fixedAccount(a: String, cfg: JagoConfig): String = cfg.fixed[a] ?: a

    fun methodLabel(t: JagoTxn): String = when (t.method) {
        "qris" -> "QRIS"
        "transfer" -> "Transfer"
        "partner" -> "Partner"
        "card" -> "Debit card"
        "topup" -> "Top-up"
        "cashout" -> "Cash withdrawal"
        "fee" -> "Fee"
        "incoming" -> "Money in"
        "sadaqah" -> "Sadaqah"
        else -> t.method
    }

    fun localDate(iso: String): String =
        runCatching { OffsetDateTime.parse(iso.replace(" ", "T")).atZoneSameInstant(ZONE).toLocalDate().toString() }
            .getOrElse { iso.take(10) }

    /** Null means the item is handled (written or ignored) and should leave the inbox. */
    fun proposal(t: JagoTxn, cfg: JagoConfig, categories: List<JagoCategory>, accounts: List<String>): Proposal? {
        if (t.writtenAt != null || t.status == "ignored") return null
        val money = pocketAccount(pocketName(t, cfg), cfg, accounts)
        val picked = t.categoryId?.let { id -> categories.firstOrNull { it.id == id } }
        val choices = categories.filter { !it.archived }.sortedBy { it.sortOrder }.map { Choice(it.name, categoryAccount(it, cfg), it.id) }
        val (flow, target, auto) = when {
            t.direction == "in" -> Triple(Flow.Income, fixedAccount(t.fixedAccount ?: "income:transfers", cfg), cfg.autoWrite)
            t.fixedAccount != null -> {
                val acct = fixedAccount(t.fixedAccount, cfg)
                val move = acct.startsWith("assets") || acct.startsWith("liabilities")
                Triple(if (move) Flow.Transfer else Flow.Spending, acct, cfg.autoWrite)
            }
            // Picked on a phone or by a remembered rule: written straight away.
            picked != null -> Triple(Flow.Spending, categoryAccount(picked, cfg), true)
            else -> Triple(Flow.Spending, null, false)
        }
        val noMerchant = t.method == "card" || (t.method == "partner" && t.name.equals(t.counterpartyBank ?: "", ignoreCase = true))
        return Proposal(
            pluginId = JagoPlugin.ID,
            id = t.id,
            date = localDate(t.occurredAt),
            amount = t.amount,
            payee = t.name.trim().ifEmpty { methodLabel(t) },
            flow = flow,
            account = money,
            target = target,
            choices = if (target == null) choices else emptyList(),
            tags = listOf(Tag("method", t.method)),
            detail = methodLabel(t),
            askNote = noMerchant,
            auto = auto,
            revision = t.version,
            source = encodeSource(t),
        )
    }
}
