package dev.ahnafnafee.masonprint.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.PickedFile
import dev.ahnafnafee.masonprint.core.UploadPhase
import dev.ahnafnafee.masonprint.core.batchPosition
import dev.ahnafnafee.masonprint.data.model.humanBytes
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import dev.ahnafnafee.masonprint.ui.theme.currentMasonColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/**
 * Upload is an operation on the queue, not a separate destination.
 *
 * [fraction] and [bytesSent] arrive as flows so that a progress tick redraws the bar and nothing else.
 */
@Composable
internal fun UploadQueueStatus(
    state: AppState,
    fraction: StateFlow<Float>,
    bytesSent: StateFlow<Long>,
    preparing: Boolean,
    waitingCount: Int,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onCheckQueue: () -> Unit,
) {
    when {
        state.upload != null -> UploadingCard(state, fraction, bytesSent, preparing, waitingCount, onCancel)
        preparing -> UploadCard {
            Text("Opening documents…", style = MaterialTheme.typography.titleSmall, modifier = Modifier.announced())
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        state.uploadNotSent.isNotEmpty() -> UploadIssueCard(state, onDismiss, onRetry, onCheckQueue)
    }
}

private fun Modifier.announced(): Modifier = semantics { liveRegion = LiveRegionMode.Polite }

@Composable
private fun UploadCard(content: @Composable () -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) { content() }
    }
}

@Composable
private fun UploadingCard(
    state: AppState,
    fraction: StateFlow<Float>,
    bytesSent: StateFlow<Long>,
    preparing: Boolean,
    waitingCount: Int,
    onCancel: () -> Unit,
) {
    val phase = state.uploadPhase
    val cancelling = state.uploadCancelling
    val size = state.uploadFiles.getOrNull(state.uploadIndex - 1)?.sizeBytes ?: -1L
    UploadCard {
        // The title changes with the phase, not with the bytes, so TalkBack is not read a percentage.
        Text(
            uploadCardTitle(state.uploadFiles, state.uploadIndex, phase, cancelling),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.announced(),
        )
        when {
            cancelling || phase != UploadPhase.Sending -> {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(uploadPhaseHint(phase, cancelling), style = MaterialTheme.typography.bodySmall)
            }
            size > 0 -> SizedProgress(size, fraction)
            else -> UnsizedProgress(bytesSent)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    preparing -> "Opening more documents…"
                    waitingCount > 0 -> "$waitingCount more waiting"
                    else -> ""
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onCancel, enabled = !cancelling) {
                Text(
                    when {
                        cancelling -> "Cancelling…"
                        // The file is already on its way, so this can only stop the wait.
                        phase == UploadPhase.Finishing -> "Stop waiting"
                        else -> "Cancel upload"
                    },
                )
            }
        }
    }
}

@Composable
private fun SizedProgress(sizeBytes: Long, fraction: StateFlow<Float>) {
    val sent by fraction.collectAsState()
    LinearProgressIndicator(progress = { sent.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    Text(uploadAmount(sizeBytes, sent, 0L), style = MaterialTheme.typography.bodySmall)
}

/** Without a total there is no percentage, so the bar only says that something is moving. */
@Composable
private fun UnsizedProgress(bytesSent: StateFlow<Long>) {
    val bytes by bytesSent.collectAsState()
    LinearProgressIndicator(Modifier.fillMaxWidth())
    Text(uploadAmount(-1L, 0f, bytes), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun UploadIssueCard(
    state: AppState,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onCheckQueue: () -> Unit,
) {
    val names = state.uploadNotSent
    val failure = state.uploadFailure
    val ambiguous = state.uploadAmbiguous
    var expanded by remember(names, failure) { mutableStateOf(false) }

    // Session has no flag for this check, but always answers it with a notice within its own limit.
    var checking by remember { mutableStateOf(false) }
    LaunchedEffect(state.notice) { if (state.notice != null) checking = false }
    LaunchedEffect(checking) {
        if (checking) {
            delay(20_000)
            checking = false
        }
    }

    Surface(
        shape = MaterialTheme.shapes.large,
        color = currentMasonColors.warnContainer,
        contentColor = currentMasonColors.onWarnContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    uploadIssueTitle(names.size, ambiguous),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f).announced(),
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Filled.Close,
                        if (state.uploadRetryable.isEmpty()) "Dismiss upload notice" else "Dismiss and discard the unsent documents",
                    )
                }
            }
            if (names.size == 1 && !expanded) {
                Text(names.first(), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(uploadIssueHint(failure, ambiguous), style = MaterialTheme.typography.bodySmall)
            if (checking) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Checking the queue…", style = MaterialTheme.typography.bodySmall, modifier = Modifier.announced())
            }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                val again = state.uploadRetryable.size
                if (again > 0 && ambiguous) {
                    FilledTonalButton(onClick = { checking = true; onCheckQueue() }, enabled = !checking) { Text("Check the queue") }
                    // Session reads the queue first and sends only what is not there.
                    TextButton(onClick = { checking = true; onRetry() }, enabled = !checking) { Text("Send again if missing") }
                } else if (again > 0) {
                    FilledTonalButton(onClick = onRetry) { Text(if (again == 1) "Retry" else "Retry $again documents") }
                }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide details" else "Details") }
            }
            if (expanded) {
                names.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                failure?.let {
                    val headline = if (it is PharosFailure.Offline) "Connection lost" else it.headline()
                    Text(
                        state.uploadFailedFile?.name?.let { name -> "$name: $headline" } ?: "Last upload issue: $headline",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    // When it is ambiguous the hint above has already said this.
                    if (!ambiguous) uploadDetailLine(it, ambiguous = false)?.let { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

internal fun uploadCardTitle(files: List<PickedFile>, index: Int, phase: UploadPhase, cancelling: Boolean): String {
    if (cancelling) return "Stopping the upload"
    val name = files.getOrNull(index - 1)?.name ?: "the document"
    val which = batchPosition(index, files.size)?.let { "file $it · $name" } ?: name
    return when (phase) {
        UploadPhase.Idle, UploadPhase.Opening -> "Opening $which"
        UploadPhase.Sending -> "Uploading $which"
        UploadPhase.Finishing -> "Finishing on the server · $which"
    }
}

internal fun uploadPhaseHint(phase: UploadPhase, cancelling: Boolean): String = when {
    cancelling && phase == UploadPhase.Finishing -> "Checking whether the document reached the queue."
    cancelling -> "No more documents will be sent."
    phase == UploadPhase.Finishing -> "The whole file was sent. Waiting for the print server to confirm it."
    else -> "Reading the document on this phone."
}

/** A percentage only when the total is known. */
internal fun uploadAmount(sizeBytes: Long, fraction: Float, bytesSent: Long): String = when {
    sizeBytes > 0 -> "${(fraction.coerceIn(0f, 1f) * 100).toInt()}% of ${humanBytes(sizeBytes)}"
    bytesSent > 0 -> "${humanBytes(bytesSent)} sent. Total size unknown."
    else -> "Total size unknown."
}

internal fun uploadIssueTitle(count: Int, ambiguous: Boolean): String = when {
    ambiguous -> if (count == 1) "1 document not confirmed" else "$count documents not confirmed"
    else -> if (count == 1) "1 document needs attention" else "$count documents need attention"
}

/** Do not turn a lost response into a promise that re-uploading is safe. */
internal fun uploadIssueHint(failure: PharosFailure?, ambiguous: Boolean = false): String = when {
    ambiguous && failure == null -> "The app closed before the server confirmed this. It may already be in the queue."
    ambiguous -> "The whole file was sent, but the server did not confirm it. It may already be in the queue."
    else -> when (failure) {
        is PharosFailure.Offline -> "The connection dropped before the upload finished. Retry when you are back online."
        is PharosFailure.Timeout -> "The connection was too slow to finish the upload. Retry on a stronger connection."
        is PharosFailure.Cancelled -> "You cancelled the upload. Retry to send what was left."
        is PharosFailure.SourceUnreadable -> "This phone can no longer open the file. Pick it or share it again."
        is PharosFailure.NotAPharosServer ->
            "Something other than the print server answered. Check for a Wi-Fi sign-in page, then retry."
        is PharosFailure.TlsFailed, is PharosFailure.TlsNotTrusted ->
            "The server's identity could not be checked, so the upload stopped."
        is PharosFailure.TooLarge -> failure.limitBytes?.takeIf { it > 0 }?.let {
            "The file limit is ${humanBytes(it)}. Check Details for the affected documents."
        } ?: "A document exceeds the file size limit. Check Details before trying again."
        is PharosFailure.UnsupportedType -> "A file type was not accepted. Try saving that document as a PDF."
        is PharosFailure.UploadDenied -> "Your account cannot upload documents to this server."
        is PharosFailure.Unauthenticated -> "Sign in again before uploading."
        else -> "Check the queue and the details below before uploading these files again."
    }
}
