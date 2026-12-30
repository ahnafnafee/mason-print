package dev.ahnafnafee.masonprint.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ahnafnafee.masonprint.core.FinishingEdits
import dev.ahnafnafee.masonprint.core.normalizePageRange
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.ui.icons.Lucide

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PrintOptionsDialog(
    jobs: List<PrintJob>,
    canEdit: Boolean,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onApply: (FinishingEdits) -> Unit,
) {
    var edits by remember(jobs.map { it.location }) { mutableStateOf(FinishingEdits()) }
    val job = jobs.singleOrNull()
    val editableRange = job?.supportedFinishing?.pageRange == true
    val total = job?.let { if (it.awaitingPageCount) null else it.stats.totalPages }
        ?.takeIf { it > 0 }
    val currentRange = job?.finishing?.pageRange.orEmpty()
    var rangeDraft by rememberSaveable(job?.location, currentRange) { mutableStateOf(currentRange) }
    val normalized = normalizePageRange(rangeDraft, total)
    val valid = !editableRange || rangeDraft == currentRange || normalized != null
    val wanted = edits.copy(pageRange = normalized.takeIf { editableRange && rangeDraft != currentRange &&
        it != normalizePageRange(currentRange) })

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = RoundedCornerShape(topStart = 32.dp, topEnd = 32.dp),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            val maxContentHeight = (maxHeight - 112.dp).coerceAtLeast(0.dp)
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Print options", style = MaterialTheme.typography.headlineSmall)
                Column(Modifier.heightIn(max = maxContentHeight).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(job?.let { it.name ?: "Untitled document" } ?: "Applies to ${jobs.size} documents",
                        style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    PrintOptionControls(jobs, edits, canEdit, enabled) { edits = it }
                    if (editableRange) {
                        OutlinedTextField(
                            value = rangeDraft,
                            onValueChange = { rangeDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Pages to print") },
                            placeholder = { Text("All pages") },
                            supportingText = { Text(if (!valid) {
                                total?.let { "Enter pages from 1 to $it, such as 2,4-6." }
                                    ?: "Enter page numbers or ranges, such as 2,4-6."
                            } else "Leave blank for all pages. Example: 2,4-6.") },
                            isError = !valid,
                            singleLine = true,
                            enabled = canEdit && enabled,
                        )
                    } else if (job != null) {
                        PrintOptionNote(if (job.awaitingPageCount) "Page selection is available after processing if supported."
                            else "Page selection is unavailable for this document.")
                    }
                }
                Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Button(onClick = { onApply(wanted) }, enabled = canEdit && enabled && valid && wanted.changesAny(jobs)) {
                        Text("Save options")
                    }
                }
            }
        }
    }
}

@Composable
internal fun PrintOptionControls(
    jobs: List<PrintJob>,
    edits: FinishingEdits,
    canEdit: Boolean,
    enabled: Boolean,
    onChange: (FinishingEdits) -> Unit,
) {
    val copiesValues = jobs.map { it.finishing?.copies }
    val sidesValues = jobs.map { it.finishing?.duplex }
    val colorValues = jobs.map { it.finishing?.mono }
    val copies = copiesValues.distinct().singleOrNull()
    val duplex = sidesValues.distinct().singleOrNull()
    val mono = colorValues.distinct().singleOrNull()
    val copiesLocked = jobs.none { it.supportedFinishing.copies != false }
    val sidesLocked = jobs.none { it.supportedFinishing.duplex != false }
    val colorLocked = jobs.none { it.supportedFinishing.color != false }
    val displayedCopies = edits.copies ?: copies
    val canChange = canEdit && enabled

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Copies", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                OutlinedIconButton(
                    onClick = { onChange(edits.copy(copies = ((displayedCopies ?: 2L) - 1).coerceAtLeast(1L).takeUnless { it == copies })) },
                    enabled = canChange && !copiesLocked && (displayedCopies == null || displayedCopies > 1L),
                ) { Icon(Lucide.Minus, "Fewer copies") }
                Text(
                    displayedCopies?.toString() ?: if (copiesValues.any { it != null }) "Mixed" else "—",
                    Modifier.widthIn(min = 48.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium,
                )
                OutlinedIconButton(
                    onClick = { onChange(edits.copy(copies = ((displayedCopies ?: 0L) + 1).coerceAtMost(99L).takeUnless { it == copies })) },
                    enabled = canChange && !copiesLocked && (displayedCopies == null || displayedCopies < 99L),
                ) { Icon(Lucide.Plus, "More copies") }
            }
            if (canEdit && copiesLocked) PrintOptionNote("The print server sets the copy count for these documents.")
        }
        PrintOptionChoice(
            label = "Sides",
            first = "One-sided",
            second = "Double-sided",
            selected = edits.duplex ?: duplex,
            mixed = sidesValues.distinct().size > 1,
            enabled = canChange && !sidesLocked,
            locked = canEdit && sidesLocked,
            onSelect = { onChange(edits.copy(duplex = it.takeUnless { it == duplex })) },
        )
        PrintOptionChoice(
            label = "Color mode",
            first = "Color",
            second = "Black & white",
            selected = edits.mono ?: mono,
            mixed = colorValues.distinct().size > 1,
            enabled = canChange && !colorLocked,
            locked = canEdit && colorLocked,
            onSelect = { onChange(edits.copy(mono = it.takeUnless { it == mono })) },
        )

        if (!canEdit) PrintOptionNote("This server keeps the print options set at upload.")
        jobs.forEach { job ->
            val restricted = edits.unsupportedFor(job)
            if (restricted.isNotEmpty()) {
                PrintOptionNote("${job.name ?: "Document"} keeps its current ${restricted.joinToString(" and ")}.")
            }
        }
    }
}

@Composable
private fun PrintOptionChoice(
    label: String,
    first: String,
    second: String,
    selected: Boolean?,
    mixed: Boolean,
    enabled: Boolean,
    locked: Boolean,
    onSelect: (Boolean) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(if (selected == null && mixed) "$label · Mixed" else label, style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = selected == false, onClick = { onSelect(false) }, label = { Text(first) }, enabled = enabled)
            FilterChip(selected = selected == true, onClick = { onSelect(true) }, label = { Text(second) }, enabled = enabled)
        }
        if (locked) PrintOptionNote("Set by the print server for these documents.")
    }
}

@Composable
private fun PrintOptionNote(message: String) {
    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
