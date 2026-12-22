package app.hledgerapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

import app.hledgerapp.core.QueryBuilder
import app.hledgerapp.core.SignMode
import app.hledgerapp.core.Status
import app.hledgerapp.core.Transaction
import app.hledgerapp.model.Accounts
import app.hledgerapp.model.AddForm
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.TxnKind
import app.hledgerapp.model.TxnView

@Composable
fun DetailScreen(app: LedgerApp, t: Transaction, nav: Navigator, onFilter: (String) -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val accounts by app.accounts.collectAsState()
    val text = remember(t) { app.journalText(t) }
    var copied by remember { mutableStateOf(false) }
    val sum = TxnView.summarize(t, accounts)

    Column(Modifier.fillMaxSize()) {
        BackHeader(s.transaction, onBack = { nav.pop() }) {
            if (text != null) IconButton(onClick = { ui.copy(text); copied = true }) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = if (copied) s.copied else s.copyJournal)
            }
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.padding(horizontal = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(t.payee.ifBlank { t.description }, style = MaterialTheme.typography.headlineMedium.copy(fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.Bold), modifier = Modifier.semantics { heading() })
                if (t.note.isNotBlank()) Text(t.note, color = c.fg2, style = MaterialTheme.typography.bodyLarge)
                if (t.code.isNotBlank()) Text(s.code + " " + t.code, color = c.fg2)
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val (bg, fg) = when (t.status) {
                        Status.Cleared -> c.okContainer to c.ok
                        Status.Pending -> c.pendingContainer to c.pending
                        Status.Unmarked -> c.s2 to c.fg2
                    }
                    Surface(color = bg, shape = RoundedCornerShape(8.dp)) {
                        Text(Fmt.statusLabel(t.status, s), color = fg, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
                    }
                    Text(Fmt.longDate(t.date, s), color = c.fg2, style = MaterialTheme.typography.bodySmall)
                }
                if (t.tags.isNotEmpty()) ChipRow { t.tags.forEach { (k, v) -> Chip(if (v.isBlank()) "#$k" else "#$k: $v", false, { onFilter(QueryBuilder.tag(v.ifBlank { k })) }, mono = true) } }
            }
            DetailCard(s.postings) {
                t.postings.forEachIndexed { i, p ->
                    if (i > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = c.s2)
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { nav.push(Route.Register(p.account)) }
                            .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Mono(if (p.real) p.account else "(${p.account})", Modifier.weight(1f), color = c.fg)
                        Spacer(Modifier.width(8.dp))
                        Text(Fmt.amount(p.amounts), style = Ledger.numberStyle.copy(fontSize = 14.sp, fontWeight = FontWeight.Bold))
                    }
                }
            }
            if (text != null) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        s.inTheJournal.uppercase() + (t.start?.let { " · " + it.file.substringAfterLast('/') + ":" + it.line } ?: ""),
                        style = MaterialTheme.typography.labelMedium, color = c.fg2, modifier = Modifier.padding(horizontal = 8.dp),
                    )
                    Surface(color = c.s2, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                        Mono(text, Modifier.padding(12.dp).horizontalScroll(rememberScrollState()), color = c.fg, size = 11)
                    }
                }
            }
            DetailCard(s.moreLikeThis) {
                var first = true
                fun sep(): Boolean = first.also { first = false }
                if (t.payee.isNotBlank()) LikeRow(s.allFrom(t.payee), QueryBuilder.payee(t.payee), sep()) { onFilter(QueryBuilder.payee(t.payee)) }
                sum.lead?.let { p -> LikeRow(s.allIn(Accounts.label(p.account)), QueryBuilder.account(p.account, exact = true), sep()) { onFilter(QueryBuilder.account(p.account, exact = true)) } }
                LikeRow(s.addLikeThis, s.addLikeThisSub, sep()) {
                    nav.push(Route.Add(likeThis(t, sum.kind, sum.lead?.account, sum.other?.account)))
                }
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

/** A white card with its small blue heading, like the mockup's Postings and More like this. */
@Composable
private fun DetailCard(title: String, content: @Composable () -> Unit) {
    val c = Ledger.colors
    Surface(color = c.s1, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 4.dp)) {
            Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = c.primary, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp))
            content()
        }
    }
}

private fun likeThis(t: Transaction, kind: TxnKind, lead: String?, other: String?): AddForm = when (kind) {
    TxnKind.Income -> AddForm(kind = kind, category = other ?: "", account = lead ?: "", description = t.payee)
    else -> AddForm(kind = kind, category = lead ?: "", account = other ?: "", description = t.payee)
}

@Composable
private fun LikeRow(title: String, sub: String, first: Boolean, onClick: () -> Unit) {
    val c = Ledger.colors
    if (!first) HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = c.s2)
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, color = c.fg2, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = c.fg2, modifier = Modifier.size(18.dp))
    }
}
