package app.hledgerapp.android

import android.app.Application
import android.Manifest
import android.app.ActivityManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.pm.PackageManager
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.lifecycleScope
import app.hledgerapp.android.reminders.ReminderNotifications
import app.hledgerapp.android.reminders.ReminderScheduler
import app.hledgerapp.android.widget.QuickAddReceiver
import app.hledgerapp.android.widget.SummaryAmountsReceiver
import app.hledgerapp.android.widget.SummaryReceiver
import app.hledgerapp.android.widget.WidgetUpdater
import app.hledgerapp.model.LaunchRequest
import app.hledgerapp.android.plugins.JagoAuth
import app.hledgerapp.android.plugins.JagoSettingsScreen
import app.hledgerapp.android.plugins.Plugins
import app.hledgerapp.android.plugins.ProposalNotifications
import app.hledgerapp.plugin.ItemState
import app.hledgerapp.plugins.PluginHost
import app.hledgerapp.plugins.jago.JagoPlugin
import app.hledgerapp.ui.LocalPlugins
import app.hledgerapp.ui.PluginUi
import app.hledgerapp.ui.HomeWidget
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import android.app.LocaleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.LocaleList
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import app.hledgerapp.R
import app.hledgerapp.model.LanguageChoice
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.ThemeChoice
import app.hledgerapp.ui.AppFonts
import app.hledgerapp.ui.AppRoot
import app.hledgerapp.ui.IndonesianStrings
import app.hledgerapp.ui.LedgerTheme
import app.hledgerapp.ui.LocalResumeCount
import app.hledgerapp.ui.LocalUiPlatform
import app.hledgerapp.ui.Navigator
import app.hledgerapp.ui.Route
import app.hledgerapp.ui.Strings
import app.hledgerapp.ui.UiPlatform
import app.hledgerapp.ui.stringsFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.time.ZoneId

class LedgerApplication : Application() {
    lateinit var ledger: LedgerApp
        private set
    /** The plugins and their inbox. */
    lateinit var plugins: PluginHost
        private set

    /** Lives as long as the process: the ledger's work, the widget updates and the reminder checks run here. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        // JGit looks for a home folder for its user config; give it the app's own.
        System.setProperty("user.home", filesDir.absolutePath)
        ledger = LedgerApp(AndroidPlatform(this), AndroidSettingsStore(this), scope)
        plugins = Plugins.host(this, ledger)
        Plugins.start(this, scope)
        ReminderNotifications.createChannel(this)
        WidgetUpdater.watch(this, ledger, scope)
        // S3 sync in the background while it's on.
        scope.launch {
            ledger.settings.map { it.s3 != null }.distinctUntilChanged().collect { JournalSyncWork.schedule(this@LedgerApplication, it) }
        }
        // Plan the next reminder now and whenever its settings change.
        scope.launch {
            ledger.settings.map { it.reminder }.distinctUntilChanged().collect { ReminderScheduler.schedule(this@LedgerApplication, it) }
        }
        // Saving an entry dated today clears a reminder that is showing.
        scope.launch {
            ledger.saved.collect { d -> if (d == LocalDate.now(ZoneId.systemDefault())) ReminderNotifications.cancel(this@LedgerApplication) }
        }
    }
}

class MainActivity : ComponentActivity() {
    private val resumes = mutableIntStateOf(0)
    private var onFolder: ((String?) -> Unit)? = null
    private lateinit var nav: Navigator

    private val pickTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        onFolder?.invoke(uri?.let { TreePaths.toPath(it) })
        onFolder = null
    }

    private var onNotifications: ((Boolean) -> Unit)? = null
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
        onNotifications?.invoke(NotificationManagerCompat.from(this).areNotificationsEnabled())
        onNotifications = null
    }

    private val fonts by lazy {
        AppFonts(
            sans = FontFamily(
                Font(R.font.plus_jakarta_sans_regular, FontWeight.Normal),
                Font(R.font.plus_jakarta_sans_medium, FontWeight.Medium),
                Font(R.font.plus_jakarta_sans_semibold, FontWeight.SemiBold),
                Font(R.font.plus_jakarta_sans_bold, FontWeight.Bold),
                Font(R.font.plus_jakarta_sans_extrabold, FontWeight.ExtraBold),
            ),
            mono = FontFamily(
                Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
                Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
            ),
        )
    }

    private val ui = object : UiPlatform {
        override val zone: ZoneId get() = ZoneId.systemDefault()
        override fun copy(text: String) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("journal", text))
        }
        override fun pickFolder(onPicked: (String?) -> Unit) {
            onFolder = onPicked
            pickTree.launch(null)
        }
        override fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()
        override fun requestAllFilesAccess() {
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            runCatching { startActivity(i) }.onFailure { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
        override fun setLanguage(tag: String?) {
            if (Build.VERSION.SDK_INT >= 33) {
                getSystemService(LocaleManager::class.java).applicationLocales =
                    if (tag == null) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(tag)
            }
        }
        override fun notificationsAllowed(): Boolean = NotificationManagerCompat.from(this@MainActivity).areNotificationsEnabled()
        override fun requestNotifications(onResult: (Boolean) -> Unit) {
            val needsAsking = Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            if (!needsAsking) { onResult(notificationsAllowed()); return }
            onNotifications = onResult
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        override fun openNotificationSettings() {
            val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            runCatching { startActivity(i) }
        }
        override fun batteryRestricted(): Boolean = getSystemService(ActivityManager::class.java)?.isBackgroundRestricted == true
        override fun openBatterySettings() {
            runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
        }
        override fun pinWidget(widget: HomeWidget): Boolean {
            val m = AppWidgetManager.getInstance(this@MainActivity)
            if (!m.isRequestPinAppWidgetSupported) return false
            val cls = when (widget) {
                HomeWidget.QuickAdd -> QuickAddReceiver::class.java
                HomeWidget.Summary -> SummaryReceiver::class.java
                HomeWidget.SummaryWithAmounts -> SummaryAmountsReceiver::class.java
            }
            return runCatching { m.requestPinAppWidget(ComponentName(this@MainActivity, cls), null, null) }.getOrDefault(false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = (application as LedgerApplication).ledger
        nav = Navigator(if (app.settings.value.configured) Route.Accounts else Route.Setup)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!nav.pop()) { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
            }
        })
        setContent {
            val settings by app.settings.collectAsState()
            val dark = when (settings.theme) {
                ThemeChoice.System -> isSystemInDarkTheme()
                ThemeChoice.Light -> false
                ThemeChoice.Dark -> true
            }
            val config = LocalConfiguration.current
            val strings: Strings = remember(settings.language, config) {
                when (settings.language) {
                    LanguageChoice.English -> Strings()
                    LanguageChoice.Indonesian -> IndonesianStrings
                    LanguageChoice.System -> stringsFor(config.locales[0].language)
                }
            }
            val pluginUi = remember(strings) {
                PluginUi(
                    host = (application as LedgerApplication).plugins,
                    description = { id -> if (id == JagoPlugin.ID) strings.jagoDescription else "" },
                    settings = { id, onBack -> if (id == JagoPlugin.ID) JagoSettingsScreen(app, (application as LedgerApplication).plugins, onBack) },
                )
            }
            CompositionLocalProvider(LocalUiPlatform provides ui, LocalResumeCount provides resumes.intValue, LocalPlugins provides pluginUi) {
                LedgerTheme(dark = dark, fonts = fonts, strings = strings) {
                    AppRoot(app, nav)
                }
            }
        }
        if (savedInstanceState == null) handleLaunch(intent)
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleLaunch(intent)
    }

    /** A widget, launcher shortcut or reminder asked to open Add, or a plugin's notification asked to open its entry. */
    private fun handleLaunch(intent: Intent?) {
        intent ?: return
        if (intent.action == JagoAuth.ACTION_RESULT) {
            // The browser is back from the Jago sign-in: finish it, and show the plugin's settings with the outcome.
            val data = intent.data ?: return
            val ledgerApp = application as LedgerApplication
            JagoAuth.finish(this, data) { ledgerApp.plugins.syncAll() }
            val here = Route.PluginSettings(JagoPlugin.ID)
            if (nav.current != here) nav.push(here)
            return
        }
        if (intent.action == ProposalNotifications.ACTION_OPEN) {
            val app = (application as LedgerApplication)
            if (!app.ledger.settings.value.configured) { nav.tab(Route.Setup); return }
            val key = intent.getStringExtra(ProposalNotifications.EXTRA_KEY)
            val item = key?.let { k -> app.plugins.items.value.firstOrNull { it.proposal.key == k } }
            nav.tab(Route.Inbox)
            // Other: straight into the Add screen, filled in; a failed or doubtful one shows in the inbox with its note.
            if (item != null && item.state == ItemState.Waiting) app.plugins.form(item.proposal.key)?.let { nav.push(Route.Add(it, focusAmount = false)) }
            return
        }
        val req = LaunchRequest.parse(intent.action, intent.getStringExtra(LaunchRequest.EXTRA_KIND), intent.getStringExtra(LaunchRequest.EXTRA_PAYEE))
            ?: return
        if (intent.getBooleanExtra(LaunchRequest.EXTRA_FROM_REMINDER, false)) ReminderNotifications.cancel(this)
        val app = (application as LedgerApplication).ledger
        if (!app.settings.value.configured) { nav.tab(Route.Setup); return }
        lifecycleScope.launch {
            // Right after the app starts, the recent entries aren't read yet; a payee needs them for its accounts.
            if (req.payee != null && app.recent.value.isEmpty()) withTimeoutOrNull(4_000) { app.recent.first { it.isNotEmpty() } }
            nav.tab(Route.Accounts)
            nav.push(Route.Add(req.form(app.recent.value, app.accounts.value), focusAmount = true))
        }
    }
}
