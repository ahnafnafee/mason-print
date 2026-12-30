package dev.ahnafnafee.masonprint.core

/**
 * When the queue is read, and which answers still count.
 *
 * One refresh runs at a time. A request made during one is never dropped: it buys exactly one more
 * pass, however many requests there were. Every write bumps [epoch], and a read that began before
 * the bump is discarded, because its page would repaint a released job as waiting.
 *
 * Not thread-safe: [Session] only touches it on the main thread.
 */
internal class RefreshGate(private val freshForMs: Long = ForegroundFreshMs) {
    private var ticket = 0L
    private var running = false
    private var again = false

    var epoch = 0L
        private set

    /** A ticket when the caller must start the refresh; null when one in flight will read again. */
    fun request(): Long? {
        if (running) {
            again = true
            return null
        }
        running = true
        again = false
        return ++ticket
    }

    /** The epoch this pass reads at. Requests made before it are answered by it. */
    fun beginPass(): Long {
        again = false
        return epoch
    }

    fun isCurrent(startedAt: Long): Boolean = startedAt == epoch

    fun wantsAnotherPass(ticket: Long, startedAt: Long): Boolean =
        running && ticket == this.ticket && (again || !isCurrent(startedAt))

    /** Ignored for a ticket that [abandon] has already retired. */
    fun finish(ticket: Long) {
        if (ticket != this.ticket) return
        running = false
        again = false
    }

    /** The running refresh was cancelled; the next request starts a new one at once. */
    fun abandon() {
        ticket++
        running = false
        again = false
    }

    /** Call when a write starts and again when it ends. */
    fun wrote() {
        epoch++
    }

    /** Whether returning to the foreground is worth a read. */
    fun isDue(loadedAt: Long, stale: Boolean, now: Long): Boolean = stale || !isFresh(loadedAt, now, freshForMs)
}

/** A time in the future means the clock moved, so it does not count as fresh. */
internal fun isFresh(loadedAt: Long, now: Long, ttlMs: Long): Boolean =
    loadedAt > 0L && now - loadedAt in 0 until ttlMs

internal const val ForegroundFreshMs = 30_000L

/** Printers change on the scale of semesters. */
internal const val DeviceListTtlMs = 6 * 60 * 60 * 1000L
