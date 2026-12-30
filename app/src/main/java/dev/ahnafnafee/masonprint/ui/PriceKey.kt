package dev.ahnafnafee.masonprint.ui

import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.CostPreview
import dev.ahnafnafee.masonprint.data.model.FinishingOptions
import dev.ahnafnafee.masonprint.data.model.JobStats
import dev.ahnafnafee.masonprint.data.model.PrintJob

/**
 * Everything a price depends on, and nothing else.
 *
 * [PrintJob] itself cannot be the key: it carries the server's "seconds since submitted", which is
 * different on every queue read, so each read would throw a good price away.
 */
internal data class PriceKey(val jobs: List<PricedJob>, val printer: String, val costCenter: String?)

internal data class PricedJob(
    val location: String,
    val finishing: FinishingOptions?,
    val stats: JobStats,
    val cost: Double?,
    val processing: Boolean,
    val analysisFailed: Boolean,
)

/** Null when there is nothing that could be priced and released. */
internal fun priceKeyOf(jobs: List<PrintJob>, printer: String?, costCenter: String?): PriceKey? {
    if (printer == null || jobs.isEmpty() || jobs.any { !it.pending }) return null
    return PriceKey(
        jobs = jobs.map { PricedJob(it.location, it.finishing, it.stats, it.cost, it.isProcessing, it.analysisFailed) }
            .sortedBy { it.location },
        printer = printer,
        costCenter = costCenter?.trim()?.takeIf { it.isNotEmpty() },
    )
}

internal fun AppState.priceKey(): PriceKey? = priceKeyOf(chosen, selectedDevice?.location, costCenter)

/** A price together with the question it answers, so it can never be shown for another one. */
internal class PricedAnswer(val key: PriceKey, val preview: CostPreview)

internal fun PricedAnswer?.priceFor(key: PriceKey?): CostPreview? =
    if (this != null && this.key == key) preview else null

/** The server named a price for every selected document. */
internal val CostPreview.releasable: Boolean get() = !failed && !blocked && failure == null

/** Why Release is off, in words for the screen and for TalkBack. Null when it is on. */
internal fun releaseWaitReason(state: AppState, preview: CostPreview?): String? = when {
    state.releasing -> "Releasing"
    state.loadingReleaseHistory -> "Checking recent releases"
    state.mutating -> "${state.busy}. You can release when it finishes."
    preview == null -> "Checking the price"
    !preview.releasable -> "Release needs a price first"
    else -> null
}
