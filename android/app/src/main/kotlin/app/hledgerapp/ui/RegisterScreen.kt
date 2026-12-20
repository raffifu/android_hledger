package app.hledgerapp.ui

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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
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
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = s.back) }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            if (subtitle != null) Mono(subtitle)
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
            Surface(color = c.s1, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                Column(Modifier.padding(18.dp)) {
                    Text(s.balanceToday, color = c.fg2, style = MaterialTheme.typography.labelLarge)
                    Text(Fmt.amount(latest.balance), style = Ledger.numberStyle.copy(fontSize = 28.sp))
                }
            }
        }
        OutlinedTextField(
            value = search, onValueChange = { model.search.value = it },
            placeholder = { Text(s.searchAccount) }, label = { Text(s.searchAccount) },
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
            singleLine = true, shape = RoundedCornerShape(16.dp),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { model.load() }),
            colors = OutlinedTextFieldDefaults.colors(unfocusedContainerColor = c.s1, focusedContainerColor = c.s1),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)) {
            Text(s.colTransaction, Modifier.weight(1f), color = c.fg2, style = MaterialTheme.typography.labelMedium)
            Text(s.colChange, color = c.fg2, style = MaterialTheme.typography.labelMedium)
            Spacer(Modifier.width(24.dp))
            Text(s.colBalance, color = c.fg2, style = MaterialTheme.typography.labelMedium)
        }
        when {
            list == null && rows is Load.Failed -> Column(Modifier.padding(16.dp)) { Notice(s.engineMissing, ErrorText((rows as Load.Failed).error, s)) }
            list == null -> Loading(s)
            list.isEmpty() -> EmptyState(s.noneInAccount(search), "") { SecondaryButton(s.clearSearch) { model.search.value = ""; model.load() } }
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
                items(list) { r ->
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { nav.push(Route.Detail(r.transaction)) }
                            .heightIn(min = 60.dp).padding(horizontal = 20.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(r.transaction.payee.ifBlank { r.transaction.description }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                Fmt.dayLabel(r.transaction.date, today, s).let { d -> if (d.length > 12) Fmt.shortDate(r.transaction.date, s) else d } +
                                    ", " + r.otherAccounts.joinToString { Accounts.short(it) },
                                color = c.fg2, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val up = r.change.any { it.quantity.signum() > 0 }
                        Text(Fmt.amount(r.change, SignMode.Always, withCommodity = false), style = Ledger.numberStyle, color = if (up) c.ok else c.fg)
                        Spacer(Modifier.width(16.dp))
                        Text(Fmt.amount(r.balance, withCommodity = false), style = Ledger.numberStyle, color = c.fg2)
                    }
                }
                item { Text(s.registerNote, color = c.fg2, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(20.dp)) }
            }
        }
    }
}
