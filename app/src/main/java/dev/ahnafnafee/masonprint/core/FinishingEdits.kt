package dev.ahnafnafee.masonprint.core

import dev.ahnafnafee.masonprint.data.model.FinishingPayload
import dev.ahnafnafee.masonprint.data.model.PrintJob

/** Null means keep this field on each document, including a mixed selection. */
data class FinishingEdits(
    val mono: Boolean? = null,
    val duplex: Boolean? = null,
    val copies: Long? = null,
    val pageRange: String? = null,
) {
    fun changesAny(jobs: List<PrintJob>): Boolean = jobs.any { optionsFor(it) != FinishingPayload.from(it.finishing) }

    fun optionsFor(job: PrintJob): FinishingPayload {
        val current = FinishingPayload.from(job.finishing)
        return current.copy(
            mono = mono?.takeUnless { job.supportedFinishing.color == false } ?: current.mono,
            duplex = duplex?.takeUnless { job.supportedFinishing.duplex == false } ?: current.duplex,
            copies = copies?.takeUnless { job.supportedFinishing.copies == false } ?: current.copies,
            pageRange = if (job.supportedFinishing.pageRange == true) pageRange ?: current.pageRange else current.pageRange,
        )
    }

    fun unsupportedFor(job: PrintJob): List<String> = buildList {
        val current = FinishingPayload.from(job.finishing)
        if (mono != null && mono != current.mono && job.supportedFinishing.color == false) add("colour")
        if (duplex != null && duplex != current.duplex && job.supportedFinishing.duplex == false) add("sides")
        if (copies != null && copies != current.copies && job.supportedFinishing.copies == false) add("copies")
    }
}

/** Empty selects all pages. Null indicates invalid input. */
internal fun normalizePageRange(input: String, totalPages: Long? = null): String? {
    if (input.isBlank()) return ""
    val ranges = input.split(',').map { entry ->
        val parts = entry.trim().split('-', '–')
        if (parts.size > 2) return null
        val start = parts.first().trim().toLongOrNull() ?: return null
        val end = if (parts.size == 2) parts[1].trim().toLongOrNull() ?: return null else start
        if (start < 1 || end < start || (totalPages != null && end > totalPages)) return null
        start..end
    }.sortedBy { it.first }
    val merged = mutableListOf<LongRange>()
    for (range in ranges) {
        val previous = merged.lastOrNull()
        if (previous != null && range.first - 1 <= previous.last) {
            merged[merged.lastIndex] = previous.first..maxOf(previous.last, range.last)
        } else {
            merged.add(range)
        }
    }
    return merged.joinToString(",") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
}
