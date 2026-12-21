package app.hledgerapp.plugin

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
enum class ItemState {
    /** Waiting for a pick. */
    Waiting,
    /** The core tried to save it and rledger, or the journal, said no. [InboxItem.message] says why. */
    Failed,
    /** An entry typed by hand looks like the same one: Skip or Add anyway. */
    LooksAdded,
}

@Serializable
data class InboxItem(
    val proposal: Proposal,
    val state: ItemState = ItemState.Waiting,
    /** rledger's message for [ItemState.Failed], or the similar entry for [ItemState.LooksAdded]. */
    val message: String? = null,
    /** The person pressed Add anyway: don't look for doubles again. */
    val addAnyway: Boolean = false,
    val addedAt: Long = 0,
)

/** Every proposal waiting for a decision, from any plugin, as one small JSON file in the app's private storage. */
class InboxStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val serializer = ListSerializer(InboxItem.serializer())

    @Synchronized
    fun all(): List<InboxItem> =
        if (!file.isFile) emptyList() else runCatching { json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())

    @Synchronized
    fun get(key: String): InboxItem? = all().firstOrNull { it.proposal.key == key }

    @Synchronized
    fun update(f: (List<InboxItem>) -> List<InboxItem>): List<InboxItem> {
        val next = f(all())
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(json.encodeToString(serializer, next))
        try {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        return next
    }

    fun upsert(item: InboxItem) = update { list -> list.filterNot { it.proposal.key == item.proposal.key } + item }
    fun remove(key: String) = update { list -> list.filterNot { it.proposal.key == key } }
}

/** An entry already in the journal, reduced to what the doubles check looks at. */
data class JournalEntry(
    val date: String,
    val description: String,
    /** Account and amount of each posting, amounts as whole units, signed as rledger shows them. */
    val postings: List<Pair<String, Long?>>,
    val tags: List<Pair<String, String>>,
)

object Doubles {
    /**
     * An entry typed by hand (no tag of this plugin) with the same amount within a day on the same money account.
     * Entries carrying the plugin's tag are left out: two coffees at the same price are two spends.
     */
    fun similar(p: Proposal, entries: List<JournalEntry>): JournalEntry? {
        val day = runCatching { java.time.LocalDate.parse(p.date) }.getOrNull() ?: return null
        return entries.firstOrNull { e ->
            if (e.tags.any { it.first == p.pluginId }) return@firstOrNull false
            val d = runCatching { java.time.LocalDate.parse(e.date) }.getOrNull() ?: return@firstOrNull false
            if (kotlin.math.abs(d.toEpochDay() - day.toEpochDay()) > 1) return@firstOrNull false
            e.postings.any { (acct, amt) -> acct.equals(p.account, ignoreCase = true) && amt != null && kotlin.math.abs(amt) == p.amount }
        }
    }

    /** The values of [tag] on entries in the journal: what this plugin has already written. */
    fun written(tag: String, entries: List<JournalEntry>): Set<String> =
        entries.flatMap { e -> e.tags.filter { it.first == tag }.map { it.second.trim() } }.toSet()
}
