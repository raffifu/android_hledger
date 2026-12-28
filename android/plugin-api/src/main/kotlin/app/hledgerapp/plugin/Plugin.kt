package app.hledgerapp.plugin

/**
 * A plugin is a Gradle module compiled into the same APK and switched on in Settings > Plugins.
 *
 * It never touches the journal. It hands the app [Proposal]s; the app's core writes them, with the same strict
 * rledger check, backup and git push as the Add screen, and then tells the plugin with [onResolved].
 */
interface Plugin {
    /** Stable, lower case: also the name of the tag every entry from this plugin carries (`jago:<id>`). */
    val id: String
    val name: String

    /**
     * Fetches news. Called when the app opens, on a schedule, after a push wake-up, and on Check now.
     * Returns what should wait in the inbox (new or changed) and what was handled somewhere else.
     */
    suspend fun sync(ctx: PluginContext): SyncResult

    /**
     * The entry is in the journal now, or the person said it already was ([Resolution.AlreadyInJournal]).
     * [choice] is the button they pressed, null when the entry was written without asking or by hand.
     * May be called again for the same proposal (after a failed network call); it must be harmless to repeat.
     */
    suspend fun onResolved(ctx: PluginContext, proposal: Proposal, choice: Choice?, resolution: Resolution)

    /**
     * Builds a proposal that still waits in the inbox again from the plugin's settings as they are now, so a change to
     * an account map reaches items that came in before it. Called on every sync, after a settings change and right
     * before a pick is saved. Works offline. The default keeps the proposal as it is.
     */
    suspend fun refresh(ctx: PluginContext, proposal: Proposal): Proposal = proposal
}

enum class Resolution { Written, AlreadyInJournal }

data class SyncResult(
    val proposals: List<Proposal> = emptyList(),
    /** Proposal ids handled elsewhere (written by this phone earlier, ignored on another phone): drop them. */
    val resolved: List<String> = emptyList(),
    /** A problem in plain words for the plugin's settings and the inbox, or null when the sync worked. */
    val problem: String? = null,
)

/** What the core gives a plugin. Never the journal file itself. */
interface PluginContext {
    val storage: PluginStorage

    /** Accounts the journal knows (in strict mode every used account is declared). */
    suspend fun accounts(): List<String>
}

/** Per-plugin storage in the app's private files. Secrets are encrypted with a key that stays in the Android Keystore. */
interface PluginStorage {
    fun get(key: String): String?
    fun put(key: String, value: String?)
    fun secret(key: String): String?
    fun putSecret(key: String, value: String?)
}

class MemoryPluginStorage : PluginStorage {
    private val values = HashMap<String, String>()
    private val secrets = HashMap<String, String>()
    override fun get(key: String) = synchronized(this) { values[key] }
    override fun put(key: String, value: String?) = synchronized(this) { if (value == null) values.remove(key) else values[key] = value; Unit }
    override fun secret(key: String) = synchronized(this) { secrets[key] }
    override fun putSecret(key: String, value: String?) = synchronized(this) { if (value == null) secrets.remove(key) else secrets[key] = value; Unit }
}
