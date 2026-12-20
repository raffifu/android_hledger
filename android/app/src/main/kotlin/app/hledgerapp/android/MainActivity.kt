package app.hledgerapp.android

import android.app.Application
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

    override fun onCreate() {
        super.onCreate()
        // JGit looks for a home folder for its user config; give it the app's own.
        System.setProperty("user.home", filesDir.absolutePath)
        ledger = LedgerApp(AndroidPlatform(this), AndroidSettingsStore(this), CoroutineScope(SupervisorJob() + Dispatchers.Default))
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
            CompositionLocalProvider(LocalUiPlatform provides ui, LocalResumeCount provides resumes.intValue) {
                LedgerTheme(dark = dark, fonts = fonts, strings = strings) {
                    AppRoot(app, nav)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumes.intValue++
    }
}
