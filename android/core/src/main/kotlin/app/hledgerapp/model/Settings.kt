package app.hledgerapp.model

import app.hledgerapp.core.Period
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
enum class ThemeChoice { System, Light, Dark }

@Serializable
enum class LanguageChoice { System, English, Indonesian }

@Serializable
enum class DefaultPeriod {
    ThisMonth, ThisYear;

    fun period(): Period = if (this == ThisYear) Period.ThisYear else Period.ThisMonth
}

/** Where the journal lives. */
@Serializable
sealed interface JournalSource {
    /** A git repository the app clones into its own storage. Best when you add entries from several devices. */
    @Serializable
    data class GitRepo(val url: String, val branch: String = "", val username: String = "") : JournalSource

    /** A folder on the phone that other apps can open too. Needs All files access. S3 sync can keep it in step. */
    @Serializable
    data class Folder(val path: String) : JournalSource

    /** Files in the app's private storage. Nothing else needs access; S3 sync can keep them in step. */
    @Serializable
    data object AppStorage : JournalSource
}

/**
 * S3 sync for a journal in the app's storage or in a folder: an S3-compatible bucket (Cloudflare R2 first) and a
 * folder in it. The secret key is kept apart, encrypted ([SettingsStore.s3Secret]).
 */
@Serializable
data class S3Config(
    val endpoint: String,
    val bucket: String,
    val prefix: String = "ledger/",
    val accessKeyId: String,
    val region: String = "auto",
    /** The folder on the phone this sync was set up for. A different folder never syncs with this state. */
    val boundRoot: String = "",
)

@Serializable
data class SavedSearch(val name: String, val query: String)

@Serializable
enum class ReminderDays { Every, Weekdays }

/** The add reminders. Off until you turn them on in Settings, because turning them on asks for notifications. */
@Serializable
data class ReminderSettings(
    val enabled: Boolean = false,
    /** Minutes after midnight in the phone's time zone: 12:00 and 19:00 unless you change them. At most two. */
    val times: List<Int> = listOf(12 * 60, 19 * 60),
    val days: ReminderDays = ReminderDays.Every,
    /** Stay quiet when entries dated today already exist (see [ReminderPolicy.shouldNotify]). */
    val onlyIfNothingToday: Boolean = true,
)

@Serializable
data class AppSettings(
    val source: JournalSource? = null,
    /** The main journal, relative to the repository or folder. */
    val mainFile: String = "main.beancount",
    /** Where new entries go, relative too. Null means the main file. */
    val appendFile: String? = null,
    val theme: ThemeChoice = ThemeChoice.System,
    val language: LanguageChoice = LanguageChoice.System,
    val defaultPeriod: DefaultPeriod = DefaultPeriod.ThisMonth,
    val gitAuthorName: String = "Phone",
    val gitAuthorEmail: String = "phone@hledger-app.invalid",
    val savedSearches: List<SavedSearch> = listOf(
        SavedSearch("This month", "date:thismonth"),
        SavedSearch("Pending", "status:!"),
    ),
    val reminder: ReminderSettings = ReminderSettings(),
    /** Ids of the plugins switched on in Settings > Plugins. */
    val plugins: Set<String> = emptySet(),
    /** S3 sync, for [JournalSource.AppStorage] and [JournalSource.Folder]. Null means sync is off. */
    val s3: S3Config? = null,
) {
    val configured: Boolean get() = source != null

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        fun fromJson(s: String?): AppSettings =
            s?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() } ?: AppSettings()
    }
}

/** Saved settings, the git token and the S3 secret key. The Android side keeps both secrets encrypted with the Keystore. */
interface SettingsStore {
    fun load(): AppSettings
    fun save(settings: AppSettings)
    fun token(): String?
    fun setToken(token: String?)
    fun s3Secret(): String?
    fun setS3Secret(secret: String?)
}

class MemorySettingsStore(private var s: AppSettings = AppSettings(), private var t: String? = null, private var s3: String? = null) : SettingsStore {
    override fun load() = s
    override fun save(settings: AppSettings) { s = settings }
    override fun token() = t
    override fun setToken(token: String?) { t = token }
    override fun s3Secret() = s3
    override fun setS3Secret(secret: String?) { s3 = secret }
}
