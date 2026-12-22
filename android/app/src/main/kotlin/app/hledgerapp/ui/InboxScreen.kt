package app.hledgerapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.PLUGIN_COMMODITY
import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.InboxItem
import app.hledgerapp.plugin.ItemState
import app.hledgerapp.plugins.PickOutcome
import app.hledgerapp.plugins.PluginHost
import kotlinx.coroutines.launch
import java.math.BigDecimal
import java.time.LocalDate

/**
 * The plugins, as the screens see them. [settings] draws a plugin's own setup screen (the Android side provides it,
 * since a plugin's setup may need the phone, like UnifiedPush); [description] is its line in Settings > Plugins.
 */
class PluginUi(
    val host: PluginHost,
    val description: (String) -> String,
    val settings: @Composable (pluginId: String, onBack: () -> Unit) -> Unit,
)

val LocalPlugins = staticCompositionLocalOf<PluginUi?> { null }

/** "Rp45.000" in the journal's own style. */
fun proposalAmount(amount: Long, commodity: String, style: AmountStyle): String =
    Fmt.amount(listOf(Amount(commodity, BigDecimal.valueOf(amount), style)))

@Composable
fun InboxScreen(app: LedgerApp, host: PluginHost, nav: Navigator) {
    val s = Ledger.strings
    val ui = LocalUiPlatform.current
    val items by host.items.collectAsState()
    val problems by host.problems.collectAsState()
    val recent by app.recent.collectAsState()
    val style = remember(recent) { app.defaultCommodity().second }
    val commodity = PLUGIN_COMMODITY
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<String?>(null) }
    val today = LocalDate.now(ui.zone)

    fun syncNow() { if (!busy) scope.launch { busy = true; host.syncAll(); busy = false } }
    LaunchedEffect(Unit) { syncNow() }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(s.inbox) {
            if (busy) CircularProgressIndicator(Modifier.padding(12.dp), strokeWidth = 2.dp)
            else IconButton(onClick = { syncNow() }) { Icon(Icons.Filled.Refresh, contentDescription = s.checkNow) }
            SettingsButton(nav)
        }
        LazyColumn(
            Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(problems.entries.toList(), key = { "problem:" + it.key }) { (id, msg) ->
                Notice(host.plugin(id)?.name ?: id, msg, tone = Tone.Warning)
            }
            if (items.isEmpty()) item { EmptyState(s.inboxEmpty, s.inboxEmptyBody) {} }
            items(items, key = { it.proposal.key }) { item ->
                InboxCard(item, host.plugin(item.proposal.pluginId)?.name ?: item.proposal.pluginId, commodity, style, today,
                    busy = working == item.proposal.key,
                    onPick = { choice ->
                        working = item.proposal.key
                        scope.launch {
                            val out = host.pick(item.proposal.key, choice)
                            working = null
                            if (out is PickOutcome.NeedsAccount) host.form(item.proposal.key)?.let { nav.push(Route.Add(it)) }
                        }
                    },
                    onEdit = { host.form(item.proposal.key)?.let { nav.push(Route.Add(it)) } },
                    onSkip = { scope.launch { host.skip(item.proposal.key) } },
                    // Without a known account it goes back to waiting for a pick, with the buttons.
                    onAddAnyway = { scope.launch { host.addAnyway(item.proposal.key) } },
                )
            }
        }
    }
}

@Composable
private fun InboxCard(
    item: InboxItem,
    pluginName: String,
    commodity: String,
    style: AmountStyle,
    today: LocalDate,
    busy: Boolean,
    onPick: (Choice?) -> Unit,
    onEdit: () -> Unit,
    onSkip: () -> Unit,
    onAddAnyway: () -> Unit,
) {
    val s = Ledger.strings
    val c = Ledger.colors
    val p = item.proposal
    val date = runCatching { LocalDate.parse(p.date) }.getOrNull()
    Surface(color = c.s1, shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PluginBadge(pluginName)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(p.payee, style = MaterialTheme.typography.titleSmall)
                    Text(listOfNotNull(date?.let { Fmt.dayLabel(it, today, s) }, p.detail.ifBlank { null }, pluginName, shortAccount(p.account)).joinToString(" · "),
                        color = c.fg2, style = MaterialTheme.typography.bodySmall)
                }
                if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Text(proposalAmount(p.amount, commodity, style), style = Ledger.monoStyle.copy(fontSize = 15.sp, fontWeight = FontWeight.Bold))
            }
            when (item.state) {
                ItemState.LooksAdded -> {
                    InlineNote(c.s2, c.fg) {
                        Icon(Icons.Outlined.Info, contentDescription = null, tint = c.fg2, modifier = Modifier.size(18.dp))
                        Text(s.looksAdded(item.message ?: ""), style = MaterialTheme.typography.bodyMedium)
                    }
                    Actions {
                        LinkButton(s.addAnyway, onAddAnyway)
                        TonalButton(s.alreadyInJournal, onClick = onSkip)
                    }
                }
                ItemState.Failed -> {
                    InlineNote(c.errorContainer, c.onErrorContainer) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(s.couldntSave, style = MaterialTheme.typography.labelLarge)
                            item.message?.let { Mono(it, color = c.onErrorContainer, size = 11) }
                        }
                    }
                    Actions {
                        LinkButton(s.edit, onEdit)
                        if (p.target != null) FilledButton(s.retry) { onPick(null) }
                    }
                }
                ItemState.Waiting -> {}
            }
            if (item.state != ItemState.LooksAdded) {
                val target = p.target
                if (target != null) {
                    Text(s.willSaveTo(target), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text(s.pickWhereItGoes.uppercase(s.locale), color = c.fg2, style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.5.sp))
                    ChipRow { p.choices.forEach { ch -> TonalButton(ch.label, enabled = !busy) { onPick(ch) } } }
                }
                Actions {
                    LinkButton(s.edit, onEdit)
                    LinkButton(s.alreadyInJournal, onSkip)
                    if (target != null && item.state == ItemState.Waiting) FilledButton(s.save, enabled = !busy) { onPick(null) }
                }
            }
        }
    }
}

/** The plugin's initials on a tonal square: where the entry came from. */
@Composable
private fun PluginBadge(name: String) {
    val c = Ledger.colors
    val words = name.split(' ').filter { it.isNotBlank() }
    val initials = (if (words.size > 1) words.take(2).joinToString("") { it.take(1) } else name.take(2)).uppercase()
    Box(Modifier.size(40.dp).background(c.pendingContainer, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        Text(initials, color = c.fg, fontSize = 13.sp, fontWeight = FontWeight.ExtraBold)
    }
}

@Composable
private fun InlineNote(bg: Color, fg: Color, content: @Composable () -> Unit) {
    Surface(
        color = bg, contentColor = fg, shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) { content() }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Actions(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) { content() }
}

@Composable
private fun TonalButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(20.dp)) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
private fun FilledButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(20.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Ledger.colors.primary, contentColor = Ledger.colors.onPrimary),
    ) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

/** The last two parts of an account, as the lists show them. */
private fun shortAccount(a: String) = a.split(':').takeLast(2).joinToString(":")
