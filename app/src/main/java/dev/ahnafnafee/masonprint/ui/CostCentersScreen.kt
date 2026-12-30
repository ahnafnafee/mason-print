package dev.ahnafnafee.masonprint.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.Session
import dev.ahnafnafee.masonprint.data.model.CostCenter

@Composable
fun CostCentersScreen(state: AppState, session: Session, router: Router) {
    var changed by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    val selected = if (changed) draft else state.costCenter
    val account = state.user?.costCenters.orEmpty()
    val listed = (account + state.costCenterResults).distinctBy { it.code.lowercase() }
    val codes = listed.map { it.code.lowercase() }.toSet()
    val saved = state.savedCostCenters.filter { it.code.lowercase() !in codes }
    val typed = query.trim()
    val pick: (String?) -> Unit = { draft = it; changed = true }
    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(title = { Text("Payment method") }, navigationIcon = {
                IconButton(onClick = { router.pop() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            })
        },
        bottomBar = {
            Surface(tonalElevation = 2.dp) {
                Button(
                    onClick = {
                        if (changed) session.setCostCenter(draft)
                        router.pop()
                    },
                    modifier = Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(),
                ) { Text(if (changed) "Save payment method" else "Done") }
            }
        },
    ) { padding ->
        Column(
            Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Department accounts", style = MaterialTheme.typography.titleMedium)
            Column(Modifier.selectableGroup()) {
                if (selected != null && listed.none { it.code.equals(selected, true) } && saved.none { it.code.equals(selected, true) }) {
                    FundingChoice(selected, "Department code", true) { pick(selected) }
                }
                for (center in filterCostCenters(listed, typed).filter { it.active && it.complete }) {
                    FundingChoice(center.code, center.description, center.code.equals(selected, true)) { pick(center.code) }
                }
                for (entry in saved.filter { typed.isBlank() || normalizeCostCenterKey(it.code).contains(normalizeCostCenterKey(typed)) }) {
                    FundingChoice(entry.code, entry.description ?: "Saved on this phone", entry.code.equals(selected, true)) { pick(entry.code) }
                }
                if (typed.isNotBlank() && typed.none { it.isWhitespace() || it == '|' } &&
                    listed.none { it.code.equals(typed, true) } && saved.none { it.code.equals(typed, true) }
                ) {
                    FundingChoice(typed, "Use this department code", typed.equals(selected, true)) { pick(typed) }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                FundingChoice("My print balance", state.balanceText?.let { "$it available for this session" }
                    ?: "Use your personal balance for this session", selected == null) { pick(null) }
            }
            OutlinedTextField(
                value = query, onValueChange = { query = it }, singleLine = true,
                label = { Text("Find or enter a department code") }, modifier = Modifier.fillMaxWidth(),
            )
            TextButton(onClick = { session.searchCostCenters(typed) }, enabled = !state.searchingCostCenters) {
                Text(if (state.searchingCostCenters) "Searching…" else "Search server")
            }
            if (state.searchingCostCenters) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.costCenter != null) Text(
                "Current payment method: ${state.costCenter}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (saved.isNotEmpty() && typed.isBlank()) {
                var managing by rememberSaveable { mutableStateOf(false) }
                TextButton(onClick = { managing = !managing }) { Text(if (managing) "Done editing saved codes" else "Manage saved codes") }
                if (managing) saved.forEach { entry ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(entry.code, Modifier.weight(1f))
                        TextButton(onClick = { session.unsaveCostCenter(entry.code) }) { Text("Remove") }
                    }
                }
            }
        }
    }
}

@Composable
private fun FundingChoice(title: String, description: String?, selected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
    ) {
        Row(Modifier.padding(12.dp).heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            RadioButton(selected, onClick = null)
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

internal fun filterCostCenters(items: List<CostCenter>, query: String): List<CostCenter> {
    val needle = normalizeCostCenterKey(query)
    if (needle.isEmpty()) return items
    return items.filter { item ->
        normalizeCostCenterKey(item.code).contains(needle) ||
            item.description?.let { normalizeCostCenterKey(it).contains(needle) } == true
    }
}

internal fun normalizeCostCenterKey(text: String): String =
    text.lowercase().filter { it.isLetterOrDigit() }
