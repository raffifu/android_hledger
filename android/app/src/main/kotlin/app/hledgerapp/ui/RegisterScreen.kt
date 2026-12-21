package app.hledgerapp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.core.QueryBuilder
import app.hledgerapp.core.SignMode
import app.hledgerapp.model.Accounts
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.Load
import app.hledgerapp.model.RegisterModel
import app.hledgerapp.model.valueOrLast
import java.time.LocalDate

@Composable
fun BackHeader(title: String, subtitle: String? = null, onBack: () -> Unit, trailing: @Composable () -> Unit = {}) {
    val s = Ledger.strings
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = s.back) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            if (subtitle != null) Mono(subtitle, size = 12)
        }
        trailing()
    }
}

@Composable
fun RegisterScreen(app: LedgerApp, account: String, nav: Navigator, onFilter: (String) -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    val ui = LocalUiPlatform.current
    val scope = rememberCoroutineScope()
    val model = remember(account) { RegisterModel(app, scope, account) }
    val search by model.search.collectAsState()
    val rows by model.rows.collectAsState()
    val revision by app.revision.collectAsState()
    LaunchedEffect(account, revision) { model.load() }
    val today = LocalDate.now(ui.zone)
    val list = rows.valueOrLast()

    Column(Modifier.fillMaxSize()) {
        BackHeader(Accounts.label(account), account, onBack = { nav.pop() }) {
            IconButton(onClick = { onFilter(QueryBuilder.account(account, exact = true)) }) {
                Icon(Icons.Outlined.FilterList, contentDescription = s.openInTransactions)
            }
        }
        val latest = list?.firstOrNull()
        if (latest != null && search.isBlank()) {
            Card(
                shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(containerColor = c.primaryContainer, contentColor = c.onPrimaryContainer),
            ) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 18.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(s.balanceToday, style = MaterialTheme.typography.labelLarge)
                    Text(Fmt.amount(latest.balance), style = Ledger.numberStyle.copy(fontSize = 28.sp, fontWeight = FontWeight.ExtraBold))
                }
            }
        }
        OutlinedTextField(
            value = search, onValueChange = { model.search.value = it },
            placeholder = { Text(s.searchAccount) }, label = { Text(s.searchAccount) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            singleLine = true, shape = RoundedCornerShape(24.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { model.load() }),
            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = c.s2, focusedContainerColor = c.s1, unfocusedBorderColor = c.s2),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
        when {
            list == null && rows is Load.Failed -> Column(Modifier.padding(16.dp)) { Notice(s.engineMissing, ErrorText((rows as Load.Failed).error, s)) }
            list == null -> Loading(s)
            list.isEmpty() -> EmptyState(s.noneInAccount(search), "") { SecondaryButton(s.clearSearch) { model.search.value = ""; model.load() } }
            // One tonal card: the column header, then the rows with hairlines between them.
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp)) {
                item {
                    Row(
                        Modifier.fillMaxWidth().background(c.s1, RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                    ) {
                        Text(s.colTransaction, Modifier.weight(1f), color = c.fg2, style = MaterialTheme.typography.labelMedium)
                        Text(s.colChange, color = c.fg2, style = MaterialTheme.typography.labelMedium)
                        Spacer(Modifier.width(16.dp))
                        Text(s.colBalance, color = c.fg2, style = MaterialTheme.typography.labelMedium)
                    }
                }
                itemsIndexed(list) { i, r ->
                    val shape = if (i == list.lastIndex) RoundedCornerShape(bottomStart = 16.dp, bottomEnd = 16.dp) else RectangleShape
                    HorizontalDivider(Modifier.background(c.s1).padding(horizontal = if (i == 0) 0.dp else 16.dp), color = c.s2)
                    Row(
                        Modifier.fillMaxWidth().clip(shape).background(c.s1).clickable(role = Role.Button) { nav.push(Route.Detail(r.transaction)) }
                            .heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(r.transaction.payee.ifBlank { r.transaction.description }, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                Fmt.dayLabel(r.transaction.date, today, s).let { d -> if (d.length > 12) Fmt.shortDate(r.transaction.date, s) else d } +
                                    ", " + r.otherAccounts.joinToString { Accounts.short(it) },
                                color = c.fg2, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val up = r.change.any { it.quantity.signum() > 0 }
                        Text(Fmt.amount(r.change, SignMode.Always, withCommodity = false), style = Ledger.numberStyle, color = if (up) c.ok else c.fg)
                        Spacer(Modifier.width(16.dp))
                        Text(Fmt.amount(r.balance, withCommodity = false), style = Ledger.numberStyle.copy(fontWeight = FontWeight.Bold))
                    }
                }
                item { Text(s.registerNote, color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 4.dp, vertical = 12.dp)) }
            }
        }
    }
}
