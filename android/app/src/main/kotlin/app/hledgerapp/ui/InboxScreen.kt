package app.hledgerapp.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.model.LedgerApp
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
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val items by host.items.collectAsState()
    val problems by host.problems.collectAsState()
    val recent by app.recent.collectAsState()
    val (commodity, style) = remember(recent) { app.defaultCommodity() }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf<String?>(null) }
    val today = LocalDate.now(ui.zone)

    fun syncNow() { if (!busy) scope.launch { busy = true; host.syncAll(); busy = false } }
    LaunchedEffect(Unit) { syncNow() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { nav.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = s.back) }
            Text(s.inbox, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f).semantics { heading() })
            if (busy) CircularProgressIndicator(Modifier.padding(12.dp).padding(end = 4.dp), strokeWidth = 2.dp)
            else IconButton(onClick = { syncNow() }) { Icon(Icons.Filled.Refresh, contentDescription = s.checkNow) }
        }
        LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
    Surface(color = c.s1, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(proposalAmount(p.amount, commodity, style), style = Ledger.numberStyle, modifier = Modifier.weight(1f))
                if (busy) CircularProgressIndicator(Modifier.padding(4.dp), strokeWidth = 2.dp)
            }
            Text(p.payee, style = MaterialTheme.typography.titleSmall)
            Text(listOfNotNull(date?.let { Fmt.dayLabel(it, today, s) }, p.detail.ifBlank { null }, pluginName, shortAccount(p.account)).joinToString(" · "),
                color = c.fg2, style = MaterialTheme.typography.bodySmall)
            when (item.state) {
                ItemState.LooksAdded -> Notice(s.looksAdded(item.message ?: ""), tone = Tone.Warning) {
                    LinkButton(s.alreadyInJournal, onSkip)
                    LinkButton(s.addAnyway, onAddAnyway)
                }
                ItemState.Failed -> Notice(s.couldntSave, mono = item.message, tone = Tone.Error) {
                    if (p.target != null) LinkButton(s.retry) { onPick(null) }
                    LinkButton(s.edit, onEdit)
                }
                ItemState.Waiting -> {}
            }
            if (item.state != ItemState.LooksAdded) {
                val target = p.target
                if (target != null) {
                    Text(s.willSaveTo(target), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    if (item.state == ItemState.Waiting) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { PrimaryButton(s.save, { onPick(null) }, enabled = !busy) }
                } else {
                    Text(s.pickWhereItGoes, color = c.fg2, style = MaterialTheme.typography.bodySmall)
                    ChipRow { p.choices.forEach { ch -> Chip(ch.label, selected = false, onClick = { if (!busy) onPick(ch) }) } }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinkButton(s.edit, onEdit)
                    LinkButton(s.alreadyInJournal, onSkip)
                }
            }
        }
    }
}

/** The last two parts of an account, as the lists show them. */
private fun shortAccount(a: String) = a.split(':').takeLast(2).joinToString(":")
