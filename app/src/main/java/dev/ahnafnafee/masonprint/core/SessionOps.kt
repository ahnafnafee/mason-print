package dev.ahnafnafee.masonprint.core

import dev.ahnafnafee.masonprint.data.model.Device
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.model.htmlUnescaped
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import dev.ahnafnafee.masonprint.data.net.UploadSource
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Every piece of work [Session] runs, each holding its own key in [AppState.ops].
 *
 * [blocking] marks the work that disables other actions. Reads never do.
 */
enum class Op(val blocking: Boolean, internal val what: String) {
    Connect(true, "Connecting"),
    SignIn(true, "Signing in"),
    SignOut(true, "Signing out"),
    Upload(true, "Uploading"),
    Release(true, "Release"),
    Finishing(true, "Changing print options"),
    Delete(true, "Cancelling jobs"),
    CancelRelease(true, "Cancellation"),
    Refresh(false, "Refreshing"),
    LoadMore(false, "Loading more jobs"),
    Devices(false, "The printer list"),
    ResolveCode(false, "The code lookup");

    /** What has to finish before this may start. A read is never in here. */
    internal val conflictsWith: Set<Op>
        get() = when (this) {
            SignOut -> emptySet()
            Connect, SignIn, Release, Finishing, Delete, CancelRelease -> entries.filter { it.blocking }.toSet() - this
            Upload, Refresh, LoadMore, Devices, ResolveCode -> setOf(Connect, SignIn, SignOut)
        }
}

/** One run of an [Op]. Compared by identity, so a superseded run cannot release its successor's lock. */
class RunningOp(val label: String)

/** [notice] is null when a repeat needs no explanation, such as a list that is already loading. */
internal class Refusal(val notice: String?)

/** Null when [op] may start now. */
internal fun refusalFor(op: Op, running: Map<Op, RunningOp>): Refusal? {
    running[op]?.let { return Refusal(if (op.blocking) "${it.label}. Wait for it to finish." else null) }
    val (blocker, run) = running.entries.firstOrNull { it.key in op.conflictsWith } ?: return null
    val reason = when (blocker) {
        Op.Release -> "A release is still in progress"
        Op.Upload -> "An upload is in progress"
        Op.Finishing -> "Print options are still being saved"
        Op.CancelRelease -> "A cancellation request is still in progress"
        else -> run.label
    }
    return Refusal("$reason. ${op.what} will be available when it finishes.")
}

/**
 * The connect, sign-in or restore attempt in flight. [startedAt] is `SystemClock.elapsedRealtime()`,
 * so a wait screen can show elapsed time without trusting the wall clock.
 */
data class AuthAttempt(val kind: Kind, val host: String, val startedAt: Long) {
    enum class Kind {
        Connecting, SigningIn, Restoring,

        /** Checking the cookies of a finished web sign-in. The user is still looking at that page. */
        WebSession,
    }
}

/** Where the current file is. [Finishing] means every byte has left and the server has yet to answer. */
enum class UploadPhase { Idle, Opening, Sending, Finishing }

/** What the queue says about a document whose release was never acknowledged. */
enum class QueueCheck {
    Checking,
    StillWaiting,

    /** Probably released. It may also have expired or been deleted, so never "printed". */
    NoLongerWaiting,

    /** The queue could not be read, or not all of it. */
    Unknown,
}

/** A certificate question always goes to the shared prompt; any other failure stays with its own screen. */
internal inline fun AppState.withFailure(failure: PharosFailure, own: AppState.() -> AppState): AppState =
    if (failure is PharosFailure.TlsNotTrusted) copy(failure = failure) else own()

/** [complete] is false when the server holds more jobs than [queue], so absence proves nothing. */
internal fun queueCheck(location: String, queue: List<PrintJob>, complete: Boolean): QueueCheck {
    val job = queue.firstOrNull { it.location == location }
    return when {
        job != null -> if (job.pending) QueueCheck.StillWaiting else QueueCheck.NoLongerWaiting
        complete -> QueueCheck.NoLongerWaiting
        else -> QueueCheck.Unknown
    }
}

internal fun ReleaseOutcome.checkedAgainst(queue: List<PrintJob>, complete: Boolean): ReleaseOutcome =
    if (transport == null) this
    else copy(refused = refused.map { job ->
        job.location?.let { job.copy(queue = queueCheck(it, queue, complete)) } ?: job
    })

/** The follow-up read failed: stop saying the queue is being checked. */
internal fun ReleaseOutcome.uncheckable(): ReleaseOutcome = copy(
    refused = refused.map { if (it.queue == QueueCheck.Checking) it.copy(queue = QueueCheck.Unknown) else it },
)

/** False only when the server, or the lack of a connection to it, rules a release out. */
internal fun releaseMayHaveLanded(failure: PharosFailure): Boolean = when (failure) {
    is PharosFailure.Unauthenticated, is PharosFailure.NotFound,
    is PharosFailure.TlsNotTrusted, is PharosFailure.TlsFailed -> false
    is PharosFailure.Server -> (failure.error.status ?: 0) !in 300..499
    else -> true
}

/** Recent releases of [locations] that never got an answer, newest first. */
internal fun unansweredReleases(history: List<ReleaseRecord>, locations: Set<String>, now: Long): List<ReleaseRecord> =
    history.filter {
        it.jobLocation in locations && !it.accepted && it.charge == null &&
            it.cancellation?.verdict != CancelVerdict.Accepted && isFresh(it.requestedAt, now, UnansweredReleaseMs)
    }

internal const val UnansweredReleaseMs = 15 * 60_000L

/** Only the most recent one: an older printer is a guess, not a habit. */
internal fun lastUsedPrinter(recent: List<String>, devices: List<Device>): Device? =
    recent.firstOrNull()?.let { last -> devices.firstOrNull { it.location == last } }

// -- uploads ---------------------------------------------------------------------

/**
 * Counts time without progress in watchdog ticks rather than by the clock, so an upload that
 * Android froze in the background is not declared dead the moment it thaws.
 */
internal class StallClock(
    private val tickMs: Long = WatchdogTickMs,
    private val sendLimitMs: Long = StallSendMs,
    private val confirmLimitMs: Long = ServerConfirmMs,
) {
    private var bytes = -1L
    private var sent = false
    private var idleMs = 0L

    /** True once nothing has moved for longer than this phase allows. */
    fun tick(bytesSent: Long, bodySent: Boolean): Boolean {
        if (bytesSent != bytes || bodySent != sent) {
            bytes = bytesSent
            sent = bodySent
            idleMs = 0L
            return false
        }
        idleMs += tickMs
        return idleMs >= if (bodySent) confirmLimitMs else sendLimitMs
    }
}

internal const val WatchdogTickMs = 2_000L
internal const val StallSendMs = 45_000L

/** Below the upload client's 120 s read timeout, so the app's own message always comes first. */
internal const val ServerConfirmMs = 100_000L

/** Sending the same file again could work. The rest are answers about the file or the account. */
internal val PharosFailure.isRetryableUpload: Boolean
    get() = when (this) {
        is PharosFailure.TooLarge, is PharosFailure.UnsupportedType,
        is PharosFailure.UploadDenied, is PharosFailure.SourceUnreadable -> false
        is PharosFailure.Server -> retryable
        else -> true
    }

/** Every byte had left and nobody said no, so the document may be in the queue. */
internal fun uploadMayHaveArrived(failure: PharosFailure, allBytesLeft: Boolean): Boolean = allBytesLeft && when (failure) {
    is PharosFailure.Offline, is PharosFailure.Timeout,
    is PharosFailure.Cancelled, is PharosFailure.Unknown -> true
    is PharosFailure.Server -> failure.retryable
    else -> false
}

/**
 * Which of [candidates] are in [queue] as jobs this batch created: new since [knownBefore], same
 * name, submitted no earlier than the batch. A job whose age is unknown is not counted, because a
 * wrong "it arrived" loses the document. [confirmed] files claim their own jobs first.
 */
internal fun arrivedUploads(
    candidates: List<UploadSource>,
    confirmed: List<String>,
    queue: List<PrintJob>,
    knownBefore: Set<String>,
    startedAt: Long,
    now: Long,
): List<UploadSource> {
    val fresh = queue.filter { it.location !in knownBefore && it.submittedSince(startedAt, now) }.toMutableList()
    fun claim(name: String): Boolean {
        val at = fresh.indexOfFirst { it.name?.htmlUnescaped()?.trim().equals(name.trim(), ignoreCase = true) }
        if (at < 0) return false
        fresh.removeAt(at)
        return true
    }
    for (name in confirmed) claim(name)
    return candidates.filter { claim(it.fileName) }
}

/** The server's own "seconds since submitted" needs no agreement between the two clocks. */
private fun PrintJob.submittedSince(startedAt: Long, now: Long): Boolean {
    submissionAgeSeconds?.let { return now - (it * 1000).toLong() >= startedAt - 5_000L }
    val submitted = submittedAt?.toEpochMilli() ?: return false
    return submitted >= startedAt - 120_000L
}

internal fun cancelledSummary(sent: Int, total: Int, mayHaveArrived: Boolean): String =
    "Upload cancelled. $sent of $total document${if (total == 1) "" else "s"} added to queue." +
        if (mayHaveArrived) " The last one may still appear there." else ""

// -- web sign-in -----------------------------------------------------------------

/** Same scheme, host and port as the configured server. */
internal fun isServerOrigin(pageUrl: String, server: HttpUrl): Boolean {
    val page = pageUrl.toHttpUrlOrNull() ?: return false
    return page.scheme == server.scheme && page.host == server.host && page.port == server.port
}

/** A `Cookie` header as host-only session cookies for [server]. */
internal fun webSessionCookies(server: HttpUrl, cookieHeader: String): List<Cookie> =
    cookieHeader.split(';').mapNotNull { pair ->
        val eq = pair.indexOf('=')
        val name = pair.substringBefore('=').trim()
        if (eq < 0 || name.isEmpty()) return@mapNotNull null
        runCatching {
            Cookie.Builder()
                .name(name)
                .value(pair.substring(eq + 1).trim())
                .hostOnlyDomain(server.host)
                .path("/")
                .httpOnly()
                .apply { if (server.isHttps) secure() }
                .build()
        }.getOrNull()
    }
