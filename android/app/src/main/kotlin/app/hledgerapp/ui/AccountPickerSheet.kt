package app.hledgerapp.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.AccountType
import app.hledgerapp.model.AccountPicker

/**
 * Every account in the journal as a tree, most used first, with a search on top. A tap on an account picks it;
 * the arrow opens or closes its subaccounts. A typed name that isn't an account yet can be used as a new one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AccountPickerSheet(
    title: String,
    known: List<AccountInfo>,
    usage: Map<String, Int>,
    selected: String,
    types: Set<AccountType>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val s = Ledger.strings
    val c = Ledger.colors
    val tree = remember(known, usage) { AccountPicker.tree(known, usage) }
    var expanded by remember(tree) { mutableStateOf(AccountPicker.startExpanded(tree, types, known, selected)) }
    var query by remember { mutableStateOf("") }
    val rows = remember(tree, expanded, query) { AccountPicker.rows(tree, expanded, query) }
    val typed = remember(tree, query) { AccountPicker.newAccount(tree, query) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = c.s1) {
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            Text(s.mostUsedFirst, color = c.fg2, style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                label = { Text(s.findAccount) }, singleLine = true, textStyle = Ledger.monoStyle.copy(color = c.fg),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
            )
        }
        LazyColumn(Modifier.fillMaxWidth().padding(top = 8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 24.dp)) {
            if (typed != null) item(key = "new") {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { onPick(typed) }.padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = c.primary, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(12.dp))
                    Text(s.useNewAccount(typed), color = c.primary, style = MaterialTheme.typography.bodyLarge)
                }
            }
            if (rows.isEmpty() && typed == null) item(key = "none") {
                Text(s.noAccountMatches, color = c.fg2, modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp))
            }
            items(rows, key = { it.account }) { row -> PickerLine(row, row.account == selected, searching = query.isNotBlank(),
                onToggle = { expanded = AccountPicker.toggle(expanded, row.account) }, onPick = { onPick(row.account) }) }
        }
    }
}

@Composable
private fun PickerLine(row: AccountPicker.Row, chosen: Boolean, searching: Boolean, onToggle: () -> Unit, onPick: () -> Unit) {
    val s = Ledger.strings
    val c = Ledger.colors
    // A bare parent ("Expenses") only opens and closes; a real account is picked by a tap on its name.
    val tap = if (row.pickable) onPick else onToggle
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = tap)
            .padding(start = (8 + row.depth * 20).dp, end = 20.dp)
            .semantics { if (row.hasChildren) stateDescription = if (row.expanded) s.expanded else s.collapsed },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            if (row.hasChildren && !searching) {
                IconButton(onClick = onToggle) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = if (row.expanded) s.collapse(row.name) else s.expand(row.name),
                        tint = c.fg2, modifier = Modifier.size(20.dp).rotate(if (row.expanded) 90f else 0f),
                    )
                }
            }
        }
        Text(
            row.name, modifier = Modifier.weight(1f),
            color = if (row.pickable) c.fg else c.fg2,
            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = if (row.depth == 0) FontWeight.SemiBold else FontWeight.Normal),
        )
        if (row.uses > 0) Text(s.timesUsed(row.uses), color = c.fg2, style = MaterialTheme.typography.bodySmall)
        if (chosen) { Spacer(Modifier.width(8.dp)); Icon(Icons.Filled.Check, contentDescription = s.chosen, tint = c.primary, modifier = Modifier.size(20.dp)) }
    }
}
