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
import androidx.compose.material.icons.outlined.ContentCopy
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
        BackHeader(s.transaction, onBack = { nav.pop() })
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusMark(t.status, s)
                Spacer(Modifier.width(8.dp))
                Text(Fmt.statusLabel(t.status, s), color = if (t.status == Status.Pending) c.pending else c.fg2, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.width(12.dp))
                Text(Fmt.longDate(t.date, s), color = c.fg2, style = MaterialTheme.typography.labelLarge)
            }
            Text(t.payee.ifBlank { t.description }, style = MaterialTheme.typography.headlineMedium, modifier = Modifier.semantics { heading() })
            if (t.note.isNotBlank()) Text(t.note, color = c.fg2)
            if (t.code.isNotBlank()) Text(s.code + " " + t.code, color = c.fg2)
            Text(
                Fmt.amount(sum.amount, if (sum.kind == TxnKind.Income) SignMode.Always else SignMode.None),
                style = Ledger.numberStyle.copy(fontSize = 32.sp, fontWeight = FontWeight.ExtraBold),
                color = if (sum.kind == TxnKind.Income) c.ok else c.fg,
            )
            SectionLabel(s.postings)
            Surface(color = c.s1, shape = RoundedCornerShape(16.dp)) {
                Column {
                    t.postings.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().clickable(role = Role.Button) { nav.push(Route.Register(p.account)) }
                                .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Mono(if (p.real) p.account else "(${p.account})", Modifier.weight(1f), color = c.fg)
                            Spacer(Modifier.width(8.dp))
                            Text(Fmt.amount(p.amounts), style = Ledger.numberStyle)
                        }
                    }
                }
            }
            if (t.tags.isNotEmpty()) {
                SectionLabel(s.tags)
                ChipRow { t.tags.forEach { (k, v) -> Chip(if (v.isBlank()) k else "$k: $v", false, { onFilter(QueryBuilder.tag(k, v.ifBlank { null })) }, mono = true) } }
            }
            if (text != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SectionLabel(s.inTheJournal, Modifier.weight(1f))
                    t.start?.let { Mono(it.file.substringAfterLast('/') + ":" + it.line) }
                }
                Surface(color = c.s2, shape = RoundedCornerShape(12.dp)) {
                    Mono(text, Modifier.padding(14.dp).horizontalScroll(rememberScrollState()), color = c.fg, size = 12)
                }
                TextButton(onClick = { ui.copy(text); copied = true }, modifier = Modifier.heightIn(min = 44.dp)) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(if (copied) s.copied else s.copyJournal)
                }
            }
            SectionLabel(s.moreLikeThis)
            if (t.payee.isNotBlank()) LikeRow(s.allFrom(t.payee), QueryBuilder.payee(t.payee)) { onFilter(QueryBuilder.payee(t.payee)) }
            sum.lead?.let { p -> LikeRow(s.allIn(Accounts.label(p.account)), QueryBuilder.account(p.account, exact = true)) { onFilter(QueryBuilder.account(p.account, exact = true)) } }
            LikeRow(s.addLikeThis, s.addLikeThisSub) {
                nav.push(Route.Add(likeThis(t, sum.kind, sum.lead?.account, sum.other?.account)))
            }
            Spacer(Modifier.size(24.dp))
        }
    }
}

private fun likeThis(t: Transaction, kind: TxnKind, lead: String?, other: String?): AddForm = when (kind) {
    TxnKind.Income -> AddForm(kind = kind, category = other ?: "", account = lead ?: "", description = t.payee)
    else -> AddForm(kind = kind, category = lead ?: "", account = other ?: "", description = t.payee)
}

@Composable
private fun LikeRow(title: String, sub: String, onClick: () -> Unit) {
    val c = Ledger.colors
    Surface(color = c.s1, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Mono(sub)
        }
    }
}

