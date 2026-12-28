package app.hledgerapp.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Inbox
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import kotlinx.coroutines.launch
import app.hledgerapp.core.Transaction
import app.hledgerapp.model.AccountsModel
import app.hledgerapp.model.AddForm
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.TransactionsModel

sealed interface Route {
    data object Accounts : Route
    data object Transactions : Route
    /** Pushed from the gear on each tab screen, so back returns to that tab. */
    data object Settings : Route
    data class Register(val account: String) : Route
    data class Detail(val transaction: Transaction) : Route
    /** [focusAmount]: opened from a widget, shortcut or reminder, so the amount field gets the keyboard. */
    data class Add(val start: AddForm? = null, val focusAmount: Boolean = false) : Route
    data object Setup : Route
    /** The new-journal wizard, shown while the chosen main file is missing or empty. */
    data object Wizard : Route
    /** Proposals from plugins waiting for a decision. */
    data object Inbox : Route
    data class PluginSettings(val pluginId: String) : Route
    /** Settings > Sync across phones (S3 sync). */
    data object S3Sync : Route
}

/** A small back stack: the bottom bar's tabs at the root, other screens pushed on top. */
class Navigator(start: Route) {
    val stack = mutableStateListOf(start)
    val current: Route get() = stack.last()
    fun push(r: Route) { stack.add(r) }
    fun tab(r: Route) { stack.clear(); stack.add(r) }
    /** Returns false when there's nothing to go back to, so the system can close the app. */
    fun pop(): Boolean = if (stack.size > 1) { stack.removeAt(stack.lastIndex); true } else false
    fun replace(r: Route) { stack[stack.lastIndex] = r }
}

@Composable
fun AppRoot(app: LedgerApp, nav: Navigator) {
    val settings by app.settings.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    // Screen models live as long as the root, so a tab keeps its state when you come back to it.
    val accounts = remember(settings.source) { AccountsModel(app, scope) }
    val transactions = remember(settings.source) { TransactionsModel(app, scope) }

    // Read the journal again when it changes source and whenever the app comes back to the foreground:
    // another device may have synced in the meantime.
    val resumes = LocalResumeCount.current
    val plugins = LocalPlugins.current
    val waiting = plugins?.host?.items?.collectAsState()?.value?.size ?: 0
    LaunchedEffect(settings.source, resumes) {
        if (!settings.configured) {
            if (nav.current != Route.Setup) nav.tab(Route.Setup)
        } else {
            if (app.setupNeeded()) { if (nav.current != Route.Wizard) nav.tab(Route.Wizard); return@LaunchedEffect }
            if (nav.current == Route.Wizard) nav.tab(Route.Accounts)
            // The screen models reload when refresh bumps the revision; loading here too ran everything twice.
            app.refresh()
            // Plugins check for news whenever the app comes back, too.
            plugins?.host?.syncAll()
        }
    }

    val current = nav.current
    val tabs = listOf(Route.Accounts, Route.Transactions, Route.Inbox)
    val s = Ledger.strings
    val c = Ledger.colors
    Scaffold(
        containerColor = c.bg,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (current in tabs) {
                NavigationBar(containerColor = c.s1) {
                    tabs.forEach { t ->
                        val (label, icon) = when (t) {
                            Route.Accounts -> s.accounts to Icons.Outlined.AccountBalanceWallet
                            Route.Transactions -> s.transactions to Icons.AutoMirrored.Outlined.ReceiptLong
                            else -> s.inbox to Icons.Outlined.Inbox
                        }
                        NavigationBarItem(
                            selected = current == t, onClick = { nav.tab(t) },
                            icon = {
                                if (t == Route.Inbox && waiting > 0) BadgedBox(badge = { Badge { Text(waiting.toString()) } }) { Icon(icon, contentDescription = null) }
                                else Icon(icon, contentDescription = null)
                            }, label = { Text(label) },
                            colors = NavigationBarItemDefaults.colors(indicatorColor = c.primaryContainer),
                        )
                    }
                }
            }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            when (val r = current) {
                Route.Accounts -> AccountsScreen(app, accounts, nav)
                Route.Transactions -> TransactionsScreen(app, transactions, nav)
                Route.Settings -> SettingsScreen(app, nav)
                is Route.Register -> RegisterScreen(app, r.account, nav, onFilter = { q -> transactions.run(q); nav.tab(Route.Transactions) })
                is Route.Detail -> DetailScreen(app, r.transaction, nav, onFilter = { q -> transactions.run(q); nav.tab(Route.Transactions) })
                is Route.Add -> AddScreen(app, r.start, nav, focusAmount = r.focusAmount, onSeeList = { transactions.run(""); nav.tab(Route.Transactions) })
                Route.Inbox -> if (plugins != null) InboxScreen(app, plugins.host, nav)
                is Route.PluginSettings -> plugins?.settings?.invoke(r.pluginId) { nav.pop() }
                Route.S3Sync -> S3SyncScreen(app, nav)
                Route.Wizard -> SetupWizardScreen(app, onDone = { notice -> nav.tab(Route.Accounts); if (notice != null) scope.launch { snackbar.showSnackbar(notice) } })
                Route.Setup -> SetupScreen(app, onDone = { nav.tab(if (app.setupNeeded()) Route.Wizard else Route.Accounts) }, onCancel = if (settings.configured) ({ nav.pop() }) else null)
            }
        }
    }
}
