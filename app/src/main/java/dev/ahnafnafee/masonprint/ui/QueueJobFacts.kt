package dev.ahnafnafee.masonprint.ui

import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.Op
import dev.ahnafnafee.masonprint.core.RunningOp
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.net.PharosFailure

internal enum class QueueSettingKind { Mono, Colour, Sides, Copies, Layout }

internal data class QueuePrintSetting(
    val label: String,
    val kind: QueueSettingKind,
    val restriction: String? = null,
)

/** Show reported options without inventing defaults for jobs the server has not analysed. */
internal fun queuePrintSettings(job: PrintJob): List<QueuePrintSetting> = buildList {
    val options = job.finishing
    val colourLocked = job.pending && job.supportedFinishing.color == false
    val sidesLocked = job.pending && job.supportedFinishing.duplex == false
    val copiesLocked = job.pending && job.supportedFinishing.copies == false
    if (options?.mono != null || colourLocked) add(QueuePrintSetting(
        label = when (options?.mono) { true -> "Black & white"; false -> "Colour"; null -> "Colour setting" },
        kind = if (options?.mono == false) QueueSettingKind.Colour else QueueSettingKind.Mono,
        restriction = "colour".takeIf { colourLocked },
    ))
    if (options?.duplex != null || sidesLocked) add(QueuePrintSetting(
        label = when (options?.duplex) { true -> "Two-sided"; false -> "One-sided"; null -> "Sides" },
        kind = QueueSettingKind.Sides,
        restriction = "sides".takeIf { sidesLocked },
    ))
    if ((options?.copies ?: 1) > 1 || copiesLocked) add(QueuePrintSetting(
        label = options?.copies?.let { "$it ${if (it == 1L) "copy" else "copies"}" } ?: "Copies",
        kind = QueueSettingKind.Copies,
        restriction = "copies".takeIf { copiesLocked },
    ))
    options?.pagesPerSide?.takeIf { it > 1 }?.let {
        add(QueuePrintSetting("$it per side", QueueSettingKind.Layout))
    }
}

internal fun queuePageCount(job: PrintJob): String? {
    if (job.awaitingPageCount) return null
    return job.stats.totalPages?.takeIf { it > 0 }?.let { "$it ${if (it == 1L) "page" else "pages"}" }
}

/** Why an action that changes something is unavailable right now, or null when it is available. */
internal fun writeBlockReason(ops: Map<Op, RunningOp>): String? = when (ops.keys.firstOrNull { it.blocking }) {
    null -> null
    Op.Upload -> "Available when the upload finishes."
    Op.Release -> "Available when the release finishes."
    Op.Finishing -> "Available when the print options are saved."
    Op.Delete, Op.CancelRelease -> "Available when the cancellation finishes."
    else -> "Available in a moment."
}

/** Why a read failed. The general Offline text is about an address the user typed, which is wrong here. */
internal fun readCause(failure: PharosFailure): String = when (failure) {
    is PharosFailure.Offline -> "The print server did not answer. Check your Wi-Fi or mobile data."
    is PharosFailure.Timeout -> "The print server took too long to answer."
    else -> failure.headline()
}

/** What the queue says when its last read failed. [loadingMore] = only the next page is missing. */
internal data class QueueReadNote(val title: String, val body: String, val loadingMore: Boolean = false)

/**
 * Null when there is nothing to explain: the queue is current, a saved one is being replaced right
 * now, or nothing was ever loaded, which the empty state explains instead.
 */
internal fun queueReadNote(state: AppState, now: Long): QueueReadNote? {
    val failure = state.readFailure
    if (state.loadedAt == 0L && state.jobs.isEmpty()) return null
    if (failure == null && (!state.stale || state.refreshing)) return null
    val cause = failure?.let(::readCause)
    fun body(rest: String) = listOfNotNull(cause, rest).joinToString("\n")
    return when {
        state.stale -> QueueReadNote(
            title = if (failure == null) "Showing the saved queue" else "Couldn't update the queue",
            body = body("This queue is from ${humanDuration(now - state.loadedAt)} ago. Jobs may have changed or expired since."),
        )
        state.balanceStale -> QueueReadNote("Couldn't update your balance", body("The queue is up to date. The balance may not be."))
        else -> QueueReadNote("Couldn't load more jobs", body("The jobs shown here are up to date."), loadingMore = true)
    }
}

/** What logging off does, including whatever is in flight at this moment. */
internal fun signOutEffects(state: AppState): String = buildList {
    if (state.upload != null) add("An upload is still running. Logging off stops it.")
    if (state.releasing) add("A release is still in progress. Logging off does not undo it.")
    val unsent = state.uploadRetryable.size
    if (state.upload == null && unsent > 0) {
        add(if (unsent == 1) "1 unsent document will be discarded." else "$unsent unsent documents will be discarded.")
    }
    add("This ends your session on the server and clears the saved password, cached queue and release receipts from this phone.")
    add("Jobs already in the queue stay there.")
}.joinToString("\n\n")
