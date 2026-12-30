package dev.ahnafnafee.masonprint.core

import android.os.SystemClock
import dev.ahnafnafee.masonprint.data.model.Capabilities
import dev.ahnafnafee.masonprint.data.model.CostCenter
import dev.ahnafnafee.masonprint.data.model.Device
import dev.ahnafnafee.masonprint.data.model.FinishingPayload
import dev.ahnafnafee.masonprint.data.model.Page
import dev.ahnafnafee.masonprint.data.model.PharosJson
import dev.ahnafnafee.masonprint.data.model.PharosUser
import dev.ahnafnafee.masonprint.data.model.PrintJob
import dev.ahnafnafee.masonprint.data.model.Purse
import dev.ahnafnafee.masonprint.data.model.SettingsDocument
import dev.ahnafnafee.masonprint.data.model.Transaction
import dev.ahnafnafee.masonprint.data.model.cleanSentence
import dev.ahnafnafee.masonprint.data.model.dbl
import dev.ahnafnafee.masonprint.data.model.dblCI
import dev.ahnafnafee.masonprint.data.model.encode
import dev.ahnafnafee.masonprint.data.model.htmlUnescaped
import dev.ahnafnafee.masonprint.data.model.obj
import dev.ahnafnafee.masonprint.data.model.str
import dev.ahnafnafee.masonprint.data.model.strCI
import dev.ahnafnafee.masonprint.data.model.strIn
import dev.ahnafnafee.masonprint.data.model.toJsonObject
import dev.ahnafnafee.masonprint.data.net.ApiResult
import dev.ahnafnafee.masonprint.data.net.Credentials
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import dev.ahnafnafee.masonprint.data.net.PharosTarget
import dev.ahnafnafee.masonprint.data.net.TrustedCertificate
import dev.ahnafnafee.masonprint.data.net.UnknownUploadFraction
import dev.ahnafnafee.masonprint.data.net.UploadOutcome
import dev.ahnafnafee.masonprint.data.net.UploadSource
import dev.ahnafnafee.masonprint.data.net.getOrNull
import dev.ahnafnafee.masonprint.data.net.isSha256Fingerprint
import dev.ahnafnafee.masonprint.data.prefs.SavedCostCenter
import dev.ahnafnafee.masonprint.data.upload.MimeTypes
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.Cookie

/** Where the app is in the sign-in lifecycle. Drives which screen [ui.AppRoot] draws. */
enum class Phase { Boot, Connect, SignedOut, Working, Ready }

/** One immutable snapshot of everything the UI renders. */
data class AppState(
    val phase: Phase = Phase.Boot,
    val host: String = "",
    val apiVersion: String? = null,
    val capabilities: Capabilities? = null,
    val user: PharosUser? = null,
    val jobs: List<PrintJob> = emptyList(),
    val jobsCount: Long? = null,
    val nextJobsPage: Page<*>? = null,
    val loadedAt: Long = 0L,
    val devices: List<Device> = emptyList(),
    /** When [devices] last came from the server in full, epoch ms. 0 = a saved list of unknown age. */
    val devicesLoadedAt: Long = 0L,
    /** Why the last printer-list read failed. Belongs on the printer screen only. */
    val devicesFailure: PharosFailure? = null,
    val selectedDevice: Device? = null,
    /** Device `Location`s this account has starred, newest-irrelevant: the picker sorts by label. */
    val favouriteDevices: Set<String> = emptySet(),
    /** Device `Location`s this account last released at, most recent first. */
    val recentDevices: List<String> = emptyList(),
    /**
     * What the next release should charge: null = the user's own balance (all of their purses, in
     * the server's spending order), non-null = that cost-centre code instead. A department that
     * pays for its students' printing shows up here, and on those accounts it is the difference
     * between a $2.50 job and a free one — which is why it is session state rather than a field on
     * a dialog, so the cost preview and the release cannot disagree.
     */
    val costCenter: String? = null,
    val fundingChosenManually: Boolean = false,
    /**
     * Live results from `GET {UserUri}/costcenters?search=`, kept separate from the logon snapshot
     * in `Capabilities.grantedCostCenters` because they are different things: the snapshot is what
     * was granted at sign-in, the search is the whole namespace, and the web client lets you pick a
     * code it had never seen. Legality is the server's decision at release, not the client's here.
     */
    val costCenterResults: List<CostCenter> = emptyList(),
    val searchingCostCenters: Boolean = false,
    /**
     * Cost-centre codes this account has charged to before, most recent first. The server publishes
     * no directory of codes, so this phone-held list is the only place the code a department handed
     * out survives between sessions — a manually typed code becomes reusable the moment it is used.
     */
    val savedCostCenters: List<SavedCostCenter> = emptyList(),
    /** Work in flight. Each run owns its key, so finishing one can never unlock another. */
    val ops: Map<Op, RunningOp> = emptyMap(),
    /** The connect, sign-in or restore attempt in flight, if any. Drives the wait UI and its Cancel. */
    val auth: AuthAttempt? = null,
    val codeResolved: Boolean = false,
    /** Why the last printer-code lookup failed. Belongs beside the code entry only. */
    val codeFailure: PharosFailure? = null,
    val upload: UploadProgress? = null,
    val uploadPhase: UploadPhase = UploadPhase.Idle,
    /** Cancel was pressed and the upload is unwinding. */
    val uploadCancelling: Boolean = false,
    /**
     * The documents this device handed the app for the current — or, once finished, the most recent —
     * send, in the order they are sent.
     *
     * Android's picker returns a list, which cannot be reconstructed from
     * `persistedUriPermissions`, which holds every file ever granted and carries no batch. So the
     * batch is recorded here, by the code that actually received it. Kept after the transfer ends so
     * the queue can identify documents needing attention after a partial upload.
     */
    val uploadFiles: List<PickedFile> = emptyList(),
    /** 1-based position within [uploadFiles] of the file now transferring; 0 when nothing is. */
    val uploadIndex: Int = 0,
    /**
     * Names from [uploadFiles] without confirmed success — refused by the server, held back for
     * size, never attempted, or left unconfirmed by a lost response.
     *
     * Keep the attempted names for an actionable issue list. A lost response is unconfirmed:
     * neither a matching old job name nor a timeout proves what happened to this upload.
     */
    val uploadNotSent: List<String> = emptyList(),
    /** The names [Session.retryUpload] would send again. The open handles never enter state. */
    val uploadRetryable: List<String> = emptyList(),
    /** Every byte of a failed file had left the phone, so its job may exist. */
    val uploadAmbiguous: Boolean = false,
    /** The file [uploadFailure] is about when exactly one attempted upload failed. */
    val uploadFailedFile: PickedFile? = null,
    /** Kept separately so refreshing the queue cannot erase the last upload issue. */
    val uploadFailure: PharosFailure? = null,
    /** What went wrong with something the user did, and the certificate question. */
    val failure: PharosFailure? = null,
    /** Why the last queue or balance read failed. The next good read clears it. */
    val readFailure: PharosFailure? = null,
    val notice: String? = null,
    /** What the snackbar offers next, if anything, such as reviewing a refused release. */
    val noticeAction: SnackAction? = null,
    /**
     * Locations of the jobs the user has selected, in [PrintJob.location] terms.
     *
     * This used to be a `remember` inside the queue screen, which is fine while the queue is the only
     * screen that cares. Selection now outlives it — Confirm and Result both read it, and the
     * bottom bar has to survive a trip to the printer picker — so it belongs with the data it
     * selects. Locations, not ids: they are what every bulk endpoint takes, and they are the only
     * stable key this API has.
     */
    val selection: Set<String> = emptySet(),
    /**
     * The queue on screen came from the server, but the most recent attempt to confirm it failed.
     * The queue then says so and shows an age.
     */
    val stale: Boolean = false,
    /**
     * The same for the balance alone, because a stale balance read as live is how a student finds
     * out at the printer that they are actually in arrears.
     */
    val balanceStale: Boolean = false,
    /** Statement rows from `GET {UserUri}/transactions`, loaded on demand by the Account screen. */
    val transactions: List<Transaction> = emptyList(),
    val loadingTransactions: Boolean = false,
    val transactionsFailure: PharosFailure? = null,
    /** Per-job outcome of the release that just happened, for the Result screen. */
    val outcome: ReleaseOutcome? = null,
    val releaseHistory: List<ReleaseRecord> = emptyList(),
    val loadingReleaseHistory: Boolean = false,
    /** Recent statement rows for Released Jobs. Null until the first successful read. */
    val releaseTransactions: List<Transaction>? = null,
    val checkingReleaseHistory: Boolean = false,
    val releaseHistoryFailure: PharosFailure? = null,
    val cancellingReleaseId: String? = null,
) {
    val signedIn: Boolean get() = phase == Phase.Ready && user != null

    /** The words for the blocking work in flight, or null. A background read never shows up here. */
    val busy: String? get() = ops.entries.firstOrNull { it.key.blocking }?.value?.label

    /** The only condition that should disable an action which changes something. */
    val mutating: Boolean get() = ops.keys.any { it.blocking }
    val releasing: Boolean get() = Op.Release in ops
    val updatingFinishing: Boolean get() = Op.Finishing in ops
    val refreshing: Boolean get() = Op.Refresh in ops
    val loadingDevices: Boolean get() = Op.Devices in ops
    val resolvingCode: Boolean get() = Op.ResolveCode in ops
    val loadingMoreJobs: Boolean get() = Op.LoadMore in ops

    /** TEMPORARY, for source compatibility: does not tick. Collect [Session.uploadFraction] instead. */
    val uploadFraction: Float get() = upload?.fraction ?: 0f

    /** The selected jobs, in queue order. Everything downstream of a selection reads it through here. */
    val chosen: List<PrintJob> get() = jobs.filter { it.location in selection }

    /** Recent releases of the selected documents that never got an answer. Confirm must warn on these. */
    val unconfirmedReleases: List<ReleaseRecord>
        get() = if (releasing) emptyList() else unansweredReleases(releaseHistory, selection, System.currentTimeMillis())

    /** Jobs the queue is currently offering: pending ones, unless released ones are being shown. */
    fun pendingJobs(showReleased: Boolean): List<PrintJob> =
        jobs.filter { if (showReleased) true else it.pending }

    /**
     * The headline balance. `Balance` is the server's own total across purses; deployments that
     * report only the per-purse list get the sum, which is what their own web UI shows.
     */
    val balanceText: String? get() = user?.balance?.let { b ->
        capabilities?.formats?.money(b.amount ?: b.total)
    }

    /** Per-funding-source breakdown, only interesting when the server reported more than one. */
    val purseBreakdown: List<Purse>
        get() = user?.balance?.purses.orEmpty().let { if (it.size > 1) it else emptyList() }

    val canPrint: Boolean get() = capabilities?.canUpload == true

    /** How the next release would be paid for, in words the campus would recognise. */
    val fundingLabel: String
        get() = costCenter?.takeIf { it.isNotBlank() } ?: "My own balance"
}

/** What a snackbar offers besides dismissing itself. */
enum class SnackAction { ViewQueue, RetryRelease }

/**
 * What a release actually did, per job.
 *
 * The vendor's web client reports release results one job at a time (`Responses[]`, each with its own
 * `Status`), and the reasons are the server's — `This document expired and is no longer held.` is not
 * something the client could invent. So the clone keeps the server's sentence next to the job it
 * applies to and shows both, rather than a count.
 *
 * `balanceBefore` / `balanceAfter` are kept because the money is the point of the screen: a student
 * who was told "released" and sees an unchanged balance needs to know whether the department paid or
 * nothing was charged at all.
 */
data class ReleaseOutcome(
    val printer: String,
    val fundingIntent: String,
    val requested: Int,
    val released: List<String>,
    val refused: List<RefusedJob>,
    val balanceBefore: String?,
    val balanceAfter: String?,
    /**
     * Document names for [released], by location, captured *before* the call.
     *
     * The receipt cannot look them up afterwards: a released job leaves the pending queue, so by
     * the time the result screen draws, `state.jobs` no longer holds it and the row falls back to
     * the location, which on this server is a 65-character opaque id. A refusal never had this
     * problem because [RefusedJob] already carries its name.
     */
    val releasedNames: Map<String, String> = emptyMap(),
    /** Set when the call never got an answer at all, which is different from every job being refused. */
    val transport: PharosFailure? = null,
) {
    val allReleased: Boolean get() = transport == null && refused.isEmpty() && released.isNotEmpty()
    val releasedText: String
        get() = when {
            transport != null -> "No answer from the server"
            released.isEmpty() && refused.isNotEmpty() -> "No jobs released"
            else -> "${released.size} of $requested job${if (requested == 1) "" else "s"} released"
        }
}

/**
 * One job a release did not move, with the server's own reason.
 *
 * When the whole call went unanswered, [queue] says what a later read of the queue shows for it.
 */
data class RefusedJob(
    val name: String,
    val reason: String?,
    val status: Int?,
    val location: String? = null,
    val queue: QueueCheck? = null,
)

/**
 * The answer to `POST /printjobs/cost`, already qualified by what it was priced *against*.
 *
 * The funding source is part of the result rather than something the dialog remembers, because the
 * number is meaningless without it: the same five pages are $0.50 on a student's own purse and $0.00
 * on a department that has free printing.
 */
data class CostPreview(
    val totalText: String,
    val fundingLabel: String,
    val perJob: List<String> = emptyList(),
    val failed: Boolean = false,
    /**
     * The server answered, and answered `-1`: it declined to price this selection. The stock web
     * client will not release a job in this state (`JobRelease_JobsFailedCosting`), so the clone
     * warns instead of sending the student to a printer that will refuse them.
     */
    val blocked: Boolean = false,
    /**
     * Why there is no price, in the server's own words when it had any.
     *
     * Distinguished from [failed] on purpose: "this server refused to price that document, and said
     * it is still being processed" is retryable and belongs next to the price, whereas a call that
     * got no answer is in [failure]. GMU says `JobActionNotAllowedStillProcessing` for
     * every job uploaded in the last few seconds, which is the common case, not the exotic one.
     */
    val reason: String? = null,
    /** Set when the call itself failed. Shown beside the price; it never reaches [AppState.failure]. */
    val failure: PharosFailure? = null,
)

/**
 * The only mutable object in the app, and the only place that talks to [dev.ahnafnafee.masonprint.data.net.PharosClient].
 *
 * It is app-scoped rather than a `ViewModel` because the sequence it owns — probe → sign in →
 * load jobs → upload → refresh — must survive a rotation and, more importantly, must survive
 * *leaving the screen an upload was started from*. The stock app attached this state to the
 * Activity and lost the upload result on rotation, which is one of the two mechanisms behind
 * "it said it uploaded and there is nothing in the queue" (docs/FINDINGS.md §14 U3).
 *
 * Everything runs on the main dispatcher, so the plain fields below need no lock. Work goes through
 * [launchOp], which owns its entry in [AppState.ops] and always gives it back.
 */
class Session(private val graph: AppGraph) {

    private val _state = MutableStateFlow(
        AppState(
            host = graph.prefs.host,
            // The last account's remembered funding source, so a warm start does not flash "my own
            // balance" at someone who always charges a department. Re-applied for real at sign-in,
            // when the server has said who this actually is.
            costCenter = graph.prefs.lastAccount?.let { graph.prefs.costCenterFor(it) },
            // Codes this account has charged to before, so the funding picker offers them at once.
            savedCostCenters = graph.prefs.lastAccount?.let { graph.prefs.savedCostCentersFor(it) } ?: emptyList(),
        ),
    )
    val state: StateFlow<AppState> = _state

    private val _uploadFraction = MutableStateFlow(0f)

    /**
     * Progress of the file now uploading, or [UnknownUploadFraction] when its size is unknown. Kept
     * out of [AppState] so a tick redraws one bar and not the whole app.
     */
    val uploadFraction: StateFlow<Float> = _uploadFraction

    private val _uploadBytes = MutableStateFlow(0L)

    /** Bytes of the current file handed to the network, for a file whose size is unknown. */
    val uploadBytes: StateFlow<Long> = _uploadBytes

    /** Whether a password can really be stored encrypted here; null until the keystore has opened. */
    val canRememberPassword: StateFlow<Boolean?> get() = graph.secrets.encryption

    /** Last line of defence. An op has already given back its lock by the time this runs. */
    private val crashGuard = CoroutineExceptionHandler { _, error ->
        MpLog.error("session", "uncaught", error)
        _state.update {
            val stranded = it.phase == Phase.Working && it.ops.isEmpty()
            it.copy(
                phase = if (stranded) Phase.SignedOut else it.phase,
                auth = if (stranded) null else it.auth,
                failure = it.failure ?: PharosFailure.Unknown(error),
            )
        }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + graph.mainDispatcher + crashGuard)

    private var scope = newScope()
    private val previewDownloads = Mutex()
    private val receiptChecks = Mutex()
    private val receiptWrites = Mutex()

    private var notificationJob: Job? = null
    private var receiptWatcher: Job? = null

    /** The connect, sign-in, restore or web-session job. One at a time; [cancelAuth] stops it. */
    private var authJob: Job? = null

    /** What to repeat once a certificate is trusted. In memory only; dropped on every other ending. */
    private class RetryAuth(val target: PharosTarget, val creds: Credentials?, val restoring: Boolean)
    private var retryAuth: RetryAuth? = null

    /** The last web cookies tried, so every page load does not ask the server about the same ones. */
    private var triedWebCookies: String? = null

    private val gate = RefreshGate()
    private var refreshJob: Job? = null

    /** The background look that waits for a document to be priced — see [watchAnalysis]. */
    private var analysisWatcher: Job? = null

    private var settings: SettingsDocument? = null
    private var savedJobsPage: Page<PrintJob>? = null

    /** The user picked the printer. False while [AppState.selectedDevice] is only a suggestion. */
    private var printerChosen = false

    /** The call sending the current file. Cancelling it ends that file, not the bookkeeping after it. */
    private var uploadCall: Job? = null

    /** Files not confirmed in the queue, with what it takes to look for them there. */
    private class Unsent(
        val sources: List<UploadSource>,
        val maybeArrived: List<UploadSource>,
        val confirmed: List<String>,
        val knownBefore: Set<String>,
        val startedAt: Long,
    )
    private var unsent: Unsent? = null
    private var unsentCheck: Job? = null

    init {
        // Last on purpose: it runs at once on the main thread and needs every field above.
        boot()
    }

    // ------------------------------------------------------------------ operations

    /** True if [op] may start now; otherwise says why instead of ignoring the tap. */
    private fun admit(op: Op): Boolean {
        val refusal = refusalFor(op, _state.value.ops) ?: return true
        refusal.notice?.let(::notify)
        return false
    }

    /**
     * Reserve [op] before anything is launched, so a double tap cannot start two, then run [block].
     * The reservation is given back however that ends. [reserve] lands in the same state update as
     * the reservation. Null when the op was refused; [admitted] means the caller already asked.
     */
    private fun launchOp(
        op: Op,
        label: String,
        admitted: Boolean = false,
        reserve: (AppState) -> AppState = { it },
        onError: (Exception) -> Unit = { publishUnexpected(it) },
        block: suspend CoroutineScope.() -> Unit,
    ): Job? {
        if (!admitted && !admit(op)) return null
        val run = RunningOp(label)
        _state.update { reserve(it).copy(ops = it.ops + (op to run)) }
        val job = scope.launch { runOp(op, run, onError, block) }
        // A coroutine cancelled before it was dispatched never reaches runOp's finally.
        job.invokeOnCompletion { release(op, run) }
        return job
    }

    private suspend fun runOp(
        op: Op,
        run: RunningOp,
        onError: (Exception) -> Unit,
        block: suspend CoroutineScope.() -> Unit,
    ) {
        try {
            // Its own scope, so a failed child is caught here instead of failing the launch.
            coroutineScope(block)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MpLog.warn("session", "$op failed", e)
            onError(e)
        } finally {
            release(op, run)
        }
    }

    /** Only the run that holds the key can give it back. */
    private fun release(op: Op, run: RunningOp) = _state.update {
        if (it.ops[op] === run) it.copy(ops = it.ops - op) else it
    }

    private fun publishUnexpected(error: Exception) = _state.update {
        if (it.failure is PharosFailure.TlsNotTrusted) it else it.copy(failure = PharosFailure.Unknown(error))
    }

    /** A session change supersedes the reads of the session before it. */
    private fun stopBackgroundReads() {
        notificationJob?.cancel()
        receiptWatcher?.cancel()
        analysisWatcher?.cancel()
        refreshJob?.cancel()
        gate.abandon()
    }

    // ------------------------------------------------------------------ foreground watchers

    /**
     * Called only while the signed-in app is in the foreground. Coming back reads the queue only if
     * it is older than [ForegroundFreshMs]; after that the server's own notifications drive it. The
     * connection is rebuilt when the network changes, because a parked poll would not notice.
     */
    suspend fun watchQueueChanges() {
        val target = graph.target ?: return
        val account = _state.value.user?.accountKey ?: return
        val watcher = currentCoroutineContext().job
        notificationJob?.cancelAndJoin()
        notificationJob = watcher
        try {
            graph.networkChanges.onSubscription { emit(Unit) }.collectLatest {
                refreshIfStale()
                var connected = false
                graph.api.watchQueueChanges(target) {
                    delay(700) // let a burst of events settle into one read
                    if (_state.value.signedIn && graph.target === target && _state.value.user?.accountKey == account) {
                        // The first call only says that the channel opened, which is not news.
                        if (connected) refresh() else refreshIfStale()
                        connected = true
                    }
                }
            }
        } finally {
            if (notificationJob === watcher) notificationJob = null
        }
    }

    private fun activityKey(): String? {
        val account = _state.value.user?.accountKey ?: return null
        val server = graph.target?.savedAddress ?: return null
        return printActivityKey(server, account)
    }

    private suspend fun loadReleaseHistory(server: String, account: String): List<ReleaseRecord> = try {
        withContext(graph.ioDispatcher) {
            graph.secrets.readPrintActivity(printActivityKey(server, account))?.let {
                runCatching { PharosJson.decodeFromString(ListSerializer(ReleaseRecord.serializer()), it) }.getOrNull()
            }.orEmpty()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        MpLog.warn("release", "receipts could not be read", e)
        emptyList()
    }

    /** A receipt that cannot be stored must not fail the release it describes. */
    private suspend fun saveReleaseHistory() = receiptWrites.withLock {
        val key = activityKey() ?: return@withLock
        val receipts = _state.value.releaseHistory
        try {
            withContext(graph.ioDispatcher) {
                graph.secrets.savePrintActivity(key, PharosJson.encodeToString(ListSerializer(ReleaseRecord.serializer()), receipts))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MpLog.warn("release", "receipts could not be saved", e)
        }
    }

    fun clearReleaseHistory() {
        if (_state.value.loadingReleaseHistory || _state.value.releasing || _state.value.cancellingReleaseId != null) {
            notify("Receipts can be cleared once the current request finishes.")
            return
        }
        _state.update { it.copy(releaseHistory = emptyList()) }
        scope.launch { saveReleaseHistory() }
    }

    /** Foreground-only follow-up, bounded to five reads and one minute per new receipt batch. */
    suspend fun pollReleaseHistory() {
        val watcher = currentCoroutineContext().job
        receiptWatcher?.cancelAndJoin()
        receiptWatcher = watcher
        try { withTimeoutOrNull(60_000) {
            for (pause in listOf(0L, 1_500L, 3_500L, 7_000L, 15_000L)) {
                delay(pause)
                // Only the release itself matters here; the outer timeout bounds the wait.
                while (_state.value.releasing) delay(250)
                val now = System.currentTimeMillis()
                if (!_state.value.signedIn || _state.value.releaseHistory.none {
                        it.charge == null && it.requestedAt in (now - 120_000)..now
                    }) break
                checkReleaseHistory()
            }
        } } finally { if (receiptWatcher === watcher) receiptWatcher = null }
    }

    fun refreshReleaseHistory() { scope.launch { checkReleaseHistory() } }

    private suspend fun checkReleaseHistory() {
        val target = graph.target ?: return
        val key = activityKey() ?: return
        if (!_state.value.signedIn || _state.value.loadingReleaseHistory || !receiptChecks.tryLock()) return
        fun current() = graph.target === target && activityKey() == key && _state.value.signedIn
        try {
            _state.update { it.copy(checkingReleaseHistory = true, releaseHistoryFailure = null) }
            val result = if (target.userUri == null) {
                when (val restored = graph.api.refreshUser(target, includeBalance = false)) {
                    is ApiResult.Err -> restored
                    is ApiResult.Ok -> readReleaseTransactions { skip, size ->
                        if (current()) graph.api.transactions(target, skip, size, newestFirst = true)
                        else ApiResult.Err(PharosFailure.NotFound("Session changed"))
                    }
                }
            } else readReleaseTransactions { skip, size ->
                if (current()) graph.api.transactions(target, skip, size, newestFirst = true)
                else ApiResult.Err(PharosFailure.NotFound("Session changed"))
            }
            if (!current()) return
            when (result) {
                is ApiResult.Err -> _state.update { it.copy(releaseHistoryFailure = result.failure) }
                is ApiResult.Ok -> {
                    _state.update {
                        it.copy(
                            releaseTransactions = result.value,
                            releaseHistory = matchReleaseCharges(it.releaseHistory, result.value, System.currentTimeMillis()),
                        )
                    }
                    if (_state.value.releaseHistory.isNotEmpty()) saveReleaseHistory()
                }
            }
        } finally {
            if (current()) _state.update { it.copy(checkingReleaseHistory = false) }
            receiptChecks.unlock()
        }
    }

    /** The original Location reaches Secure Release even after it disappears from the user queue. */
    fun attemptReleaseCancellation(receiptId: String) {
        val target = graph.target
        val key = activityKey()
        val before = _state.value
        if (target == null || key == null || !before.signedIn) {
            notify("Sign in first.")
            return
        }
        val receipt = before.releaseHistory.firstOrNull { it.id == receiptId }
        if (receipt == null || !canAttemptCancellation(before.releaseHistory, receipt)) {
            notify("This release can no longer be cancelled from here.")
            return
        }
        val attemptedAt = System.currentTimeMillis()
        fun current() = graph.target === target && activityKey() == key && _state.value.signedIn
        suspend fun record(result: ReleaseCancellation) {
            if (!current()) return
            _state.update { state -> state.copy(releaseHistory = state.releaseHistory.map {
                if (it.id == receiptId) it.copy(cancellation = result) else it
            }) }
            saveReleaseHistory()
        }
        launchOp(Op.CancelRelease, "Requesting cancellation", reserve = { it.copy(cancellingReleaseId = receiptId) }) {
            gate.wrote()
            try {
                record(ReleaseCancellation(CancelVerdict.Unconfirmed, "Cancellation requested; no acknowledgement received yet.", attemptedAt))
                val verdict = try {
                    when (val result = graph.api.deleteJobs(target, PrintRequests.deleteLocations(listOf(receipt.jobLocation)))) {
                        is ApiResult.Err -> unconfirmedCancellation(result.failure, attemptedAt)
                        is ApiResult.Ok -> cancellationVerdict(result.value, receipt.jobLocation, attemptedAt)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    unconfirmedCancellation(PharosFailure.Unknown(error), attemptedAt)
                }
                gate.wrote()
                record(verdict)
            } finally {
                _state.update { if (it.cancellingReleaseId == receiptId) it.copy(cancellingReleaseId = null) else it }
            }
            if (current()) refresh()
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /**
     * Restore whatever can be restored without asking a question.
     *
     * Cookies come from encrypted storage first: Pharos' session cookie outlives the app process,
     * so a warm start can skip the password entirely (see [resume]). The stock app could not do
     * this — it kept credentials in plaintext prefs and always re-authenticated, and it never called
     * the server's `/logout` at all, so the cookie it abandoned was still valid (docs/FINDINGS.md §10 S4).
     */
    private fun boot() {
        scope.launch {
            try {
                restoreSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MpLog.error("session", "the last session could not be restored", e)
                _state.update { it.copy(phase = if (graph.target == null) Phase.Connect else Phase.SignedOut) }
            }
        }
    }

    private suspend fun restoreSession() = coroutineScope {
        // Three independent disk reads, all off the main thread: the keystore alone can take seconds.
        val cookies = async { graph.cookieJar.restore() }
        val savedCreds = async { graph.secrets.loadCredentials() }
        val savedQueue = async { graph.snapshot.loadAsync() }
        launch { showCachedDevices() }
        /*
         * A remembered host has to become a live target even when there are no credentials to try.
         * This used to return *before* `useTarget`, which left `graph.target` null, so a launch into
         * "host remembered, password not remembered" drew a sign-in form whose button silently did
         * nothing (found on device: the tap landed on the button and no request ever left the process).
         */
        val target = graph.prefs.host.takeIf { it.isNotBlank() }?.let { PharosTarget.parse(it) }
        if (target == null) {
            _state.update { it.copy(phase = Phase.Connect) }
            return@coroutineScope
        }
        graph.useTarget(target)
        _state.update { it.copy(host = target.displayHost) }
        /*
         * The offline snapshot goes on screen before anything is asked of the network: a cold
         * start with no signal then shows the held jobs and the cached balance with their age
         * on them, instead of a spinner. It is marked `stale`, so the queue's offline card and
         * the grey hero say exactly how much to trust it — the same rendering a failed refresh
         * produces, never a modal (Spec §2.0.7 `offline_stale`).
         */
        val creds = savedCreds.await()
        val restored = savedQueue.await()
        if (creds != null && restored != null && restored.snapshot.host == target.displayHost) {
            settings = restored.snapshot.settingsBody?.let {
                runCatching { SettingsDocument(it.toJsonObject()) }.getOrNull()
            }
            _state.update {
                it.copy(
                    jobs = restored.jobsPage?.items.orEmpty(),
                    jobsCount = restored.jobsPage?.count,
                    nextJobsPage = null,
                    loadedAt = restored.snapshot.savedAt,
                    user = restored.user ?: it.user,
                    capabilities = restored.capabilities ?: it.capabilities,
                    apiVersion = restored.snapshot.apiVersion ?: it.apiVersion,
                    stale = true,
                    balanceStale = true,
                )
            }
        }
        cookies.await()
        if (creds == null) {
            _state.update { it.copy(phase = Phase.SignedOut) }
            // The form offers single sign-on only when it knows the server uses it.
            scope.launch { publishServer(target, readSettings(target)) }
            return@coroutineScope
        }
        startSignIn(target, creds, restoring = true)
    }

    /** The saved printer list, until a live one replaces it. */
    private suspend fun showCachedDevices() {
        if (_state.value.devices.isNotEmpty()) return
        val saved = graph.prefs.loadCachedDevices()
        if (saved.isEmpty()) return
        _state.update {
            if (it.devices.isNotEmpty()) it
            else it.copy(devices = saved, devicesLoadedAt = graph.prefs.cachedDevicesAt).withLastPrinter()
        }
    }

    /** Suggest the last-used printer. Confirm still names it, and nothing is released by this. */
    private fun AppState.withLastPrinter(): AppState =
        if (printerChosen || selectedDevice != null || !signedIn) this
        else copy(selectedDevice = lastUsedPrinter(recentDevices, devices))

    /** What this phone remembers about [account]. */
    private fun AppState.withAccountPrefs(account: String): AppState = copy(
        favouriteDevices = graph.prefs.favouriteDevicesFor(account),
        recentDevices = graph.prefs.recentDevicesFor(account),
        savedCostCenters = graph.prefs.savedCostCentersFor(account),
        fundingChosenManually = false,
    ).withDepartmentDefault(account)

    private fun AppState.withDepartmentDefault(account: String): AppState =
        if (fundingChosenManually) this else copy(costCenter = defaultDepartmentCode(
            graph.prefs.costCenterFor(account), savedCostCenters.map { it.code }, user?.costCenters.orEmpty(),
        ))

    /** The settings document, or null. Capped, because nothing it adds is worth a long wait. */
    private suspend fun readSettings(target: PharosTarget): SettingsDocument? =
        withTimeoutOrNull(SettingsWaitMs) { graph.api.settings(target).getOrNull() }

    private fun publishServer(target: PharosTarget, doc: SettingsDocument?) {
        if (doc == null || settings != null || graph.target !== target) return
        settings = doc
        val version = graph.api.apiVersion ?: target.headerApiVersion
        _state.update {
            it.copy(
                apiVersion = version ?: it.apiVersion,
                capabilities = doc.capabilities(version, if (it.signedIn) it.user else null),
            )
        }
    }

    // ------------------------------------------------------------------ connect

    private fun newAttempt(kind: AuthAttempt.Kind, target: PharosTarget) =
        AuthAttempt(kind, target.displayHost, SystemClock.elapsedRealtime())

    /** End [attempt] with [change]. A cancelled or superseded attempt changes nothing. */
    private fun settleAuth(attempt: AuthAttempt, change: (AppState) -> AppState) = _state.update {
        if (it.auth !== attempt) it else change(it).copy(auth = null)
    }

    private fun failAuth(attempt: AuthAttempt, failure: PharosFailure) {
        if (_state.value.auth !== attempt) return
        // The typed password is kept only while a certificate decision could still use it.
        if (failure !is PharosFailure.TlsNotTrusted) retryAuth = null
        settleAuth(attempt) {
            // Both the explicit "sign in" tap and a failed silent restore land on the same form: the
            // restore path must not throw the user back to the host field, because the host is fine
            // and only the session is dead.
            it.copy(phase = if (it.phase == Phase.Working) Phase.SignedOut else it.phase, failure = failure)
        }
    }

    /**
     * Point the app at a server. Uses the unauthenticated `GET /PharosAPI/settings` probe, which
     * answers both "is Pharos here" and "which version" before a password is typed — the two
     * questions the stock app only answered after a failed login. The address is remembered only
     * once it has answered like Pharos.
     */
    fun connect(input: String) {
        val target = PharosTarget.parse(input.trim())
        if (target == null) {
            _state.update { it.copy(failure = PharosFailure.NotAPharosServer("\"$input\" is not a hostname or URL")) }
            return
        }
        if (_state.value.signedIn) {
            notify("Sign out before changing the server.")
            return
        }
        if (!admit(Op.Connect)) return
        stopBackgroundReads()
        retryAuth = RetryAuth(target, creds = null, restoring = false)
        val attempt = newAttempt(AuthAttempt.Kind.Connecting, target)
        authJob = launchOp(
            Op.Connect, "Contacting ${target.displayHost}", admitted = true,
            reserve = { it.copy(auth = attempt, failure = null) },
            onError = { failAuth(attempt, PharosFailure.Unknown(it)) },
        ) {
            val expanded = async { readSettings(target) }
            when (val result = graph.api.probe(target)) {
                is ApiResult.Err -> {
                    expanded.cancel()
                    failAuth(attempt, result.failure)
                }

                is ApiResult.Ok -> {
                    val doc = expanded.await() ?: result.value.settings?.let { SettingsDocument(it) }
                    if (_state.value.auth !== attempt) return@launchOp
                    useServer(target, doc, target.headerApiVersion ?: result.value.apiVersion, attempt)
                }
            }
        }
    }

    /** Commit a server that answered. Does not suspend, so Cancel cannot leave it half done. */
    private fun useServer(target: PharosTarget, doc: SettingsDocument?, version: String?, attempt: AuthAttempt) {
        val changed = graph.prefs.host != target.savedAddress
        retryAuth = null
        triedWebCookies = null
        graph.useTarget(target)
        graph.api.apiVersion = version
        settings = doc
        savedJobsPage = null
        if (changed) {
            // Printer locations and a saved password mean nothing to another server.
            graph.prefs.cachedDevicesJson = null
            printerChosen = false
            scope.launch(graph.ioDispatcher) { graph.secrets.forgetCredentialOnly() }
        }
        settleAuth(attempt) {
            val base = if (changed) AppState(costCenter = it.costCenter, savedCostCenters = it.savedCostCenters, ops = it.ops, notice = it.notice, noticeAction = it.noticeAction) else it
            base.copy(
                phase = Phase.SignedOut,
                host = target.displayHost,
                apiVersion = version ?: graph.prefs.lastApiVersion,
                capabilities = doc?.capabilities(version, null),
                failure = null,
            )
        }
    }

    /** Back to the server field from the sign-in form. The saved host stays until a new one answers. */
    fun changeServer() {
        val s = _state.value
        if (s.signedIn || s.auth != null || s.busy != null) {
            notify("Finish or cancel what is running before changing the server.")
            return
        }
        retryAuth = null
        _state.update { it.copy(phase = Phase.Connect, failure = null) }
    }

    /** The username that last signed in on this phone, to prefill the form. */
    fun lastUserName(): String = graph.prefs.lastUserName.orEmpty()

    // ------------------------------------------------------------------ sign in

    fun signIn(username: String, password: String, remember: Boolean) {
        // Not `isBlank` for the password: spaces are unusual, not invalid, and the server decides.
        if (username.isBlank() || password.isEmpty()) {
            notify("Enter your username and password.")
            return
        }
        // Typing a password outranks a web session still being checked in the background.
        if (_state.value.auth?.kind == AuthAttempt.Kind.WebSession) cancelAuth()
        // A tap on "Sign in" must never be a silent no-op. If nothing installed a target yet — a
        // host restored from prefs, or a deep link that skipped Connect — derive one from the saved
        // or shown host instead of returning without a request or a message.
        val target = graph.target
            ?: listOf(graph.prefs.host, _state.value.host).firstNotNullOfOrNull { PharosTarget.parse(it) }
                ?.also { graph.useTarget(it) }
        if (target == null) {
            MpLog.warn("session", "sign-in with no usable target (host=\"${_state.value.host}\")")
            _state.update { it.copy(phase = Phase.Connect) }
            return
        }
        startSignIn(target, Credentials(username.trim(), password, remember), restoring = false)
    }

    private fun startSignIn(target: PharosTarget, creds: Credentials, restoring: Boolean) {
        if (!admit(Op.SignIn)) return
        stopBackgroundReads()
        retryAuth = RetryAuth(target, creds, restoring)
        val attempt = newAttempt(if (restoring) AuthAttempt.Kind.Restoring else AuthAttempt.Kind.SigningIn, target)
        authJob = launchOp(
            Op.SignIn, if (restoring) "Restoring session" else "Signing in", admitted = true,
            // Set before the launch, so the very next frame already shows the right wait screen.
            reserve = { it.copy(phase = Phase.Working, auth = attempt, failure = null) },
            onError = {
                graph.api.credentials = null
                failAuth(attempt, PharosFailure.Unknown(it))
            },
        ) { authenticate(target, creds, restoring, attempt) }
    }

    private suspend fun authenticate(target: PharosTarget, creds: Credentials, restoring: Boolean, attempt: AuthAttempt) {
        val result = if (restoring) resume(target, creds) else {
            graph.api.credentials = creds
            graph.api.logon(target, creds)
        }
        when (result) {
            is ApiResult.Ok -> enterReady(target, result.value, creds, attempt, settings)

            is ApiResult.Err -> {
                if (_state.value.auth !== attempt) return
                /*
                 * A silent restore that failed because the network is gone is not a sign-out:
                 * the cookie may still be perfectly alive. With a cached queue on screen the
                 * honest state is Ready + stale — the offline card and the aged hero — so a
                 * student underground still sees their held jobs. Only an answer from the
                 * server (bad password, revoked session) sends this to the sign-in form.
                 */
                val offline = result.failure is PharosFailure.Offline || result.failure is PharosFailure.Timeout
                if (restoring && offline && canShowSavedQueue()) {
                    showSavedQueue(creds)
                } else {
                    graph.api.credentials = null
                    failAuth(attempt, result.failure)
                }
                /*
                 * The CAS fallback under the error card is gated on `capabilities.sso`, and the
                 * restore path reaches this line without ever having probed (a persisted host
                 * goes straight to `SignedOut`), so without this a GMU user whose session expired
                 * would never see the button that gets them to `login.gmu.edu`.
                 */
                if (settings == null && !_state.value.signedIn) scope.launch { publishServer(target, readSettings(target)) }
            }
        }
    }

    /**
     * The restored cookie first, the password only if the server no longer honours it. A connection
     * that failed is not asked twice. The password then rides every later request, which is how
     * Pharos re-authenticates when its cookie ages out mid-use.
     */
    private suspend fun resume(target: PharosTarget, creds: Credentials): ApiResult<PharosUser> {
        if (graph.cookieJar.loadForRequest(target.root).isNotEmpty()) {
            graph.api.credentials = null
            when (val byCookie = graph.api.refreshUser(target, includeBalance = false)) {
                is ApiResult.Ok -> if (byCookie.value.accountKey == graph.prefs.lastAccount) {
                    graph.api.credentials = creds
                    return byCookie
                } else {
                    dropSessionCookies(target)
                }

                is ApiResult.Err -> when (byCookie.failure) {
                    is PharosFailure.Offline, is PharosFailure.Timeout,
                    is PharosFailure.TlsNotTrusted, is PharosFailure.TlsFailed -> return byCookie
                    else -> Unit
                }
            }
        }
        graph.api.credentials = creds
        return graph.api.logon(target, creds)
    }

    /**
     * Cancellable reads first, then one commit that does not suspend, so a Cancel at any moment
     * leaves the old state or the new one and nothing in between. Shared by the password, the silent
     * restore and the web session, which has no [creds].
     */
    private fun enterReady(
        target: PharosTarget,
        user: PharosUser,
        creds: Credentials?,
        attempt: AuthAttempt,
        doc: SettingsDocument?,
    ) {
        val account = user.accountKey
        val restoring = attempt.kind == AuthAttempt.Kind.Restoring
        if (_state.value.auth !== attempt) return

        // ---- commit: nothing below suspends ----
        retryAuth = null
        triedWebCookies = null
        if (doc != null) settings = doc
        if (creds != null) graph.prefs.lastUserName = creds.username
        graph.prefs.lastAccount = account
        if (_state.value.user?.accountKey != account) printerChosen = false
        settleAuth(attempt) {
            val same = it.user?.accountKey == account
            it.copy(
                phase = Phase.Ready,
                user = user,
                jobs = if (same) it.jobs else emptyList(),
                jobsCount = if (same) it.jobsCount else null,
                loadedAt = if (same) it.loadedAt else 0L,
                selection = if (same) it.selection else emptySet(),
                selectedDevice = if (same) it.selectedDevice else null,
                transactions = if (same) it.transactions else emptyList(),
                outcome = null,
                releaseHistory = emptyList(),
                loadingReleaseHistory = true,
                balanceStale = user.balance == null,
                releaseTransactions = null,
                releaseHistoryFailure = null,
                checkingReleaseHistory = false,
                apiVersion = graph.api.apiVersion ?: it.apiVersion,
                capabilities = doc?.capabilities(graph.api.apiVersion, user) ?: it.capabilities.takeIf { same },
                failure = null,
                readFailure = null,
                notice = when {
                    creds == null -> "Signed in with single sign-on. You will be asked again after the app restarts."
                    restoring -> "Signed in as ${user.preferredName.ifBlank { creds.username }}"
                    else -> null
                },
                noticeAction = null,
            ).withAccountPrefs(account).withLastPrinter()
        }
        if (!restoring) {
            // On the session scope: there is no Cancel left to race, and sign-out waits for it.
            scope.launch(graph.ioDispatcher) {
                if (creds != null && creds.rememberMe) {
                    if (graph.secrets.awaitEncryption()) graph.secrets.saveCredentials(creds)
                    else if (_state.value.user?.accountKey == account) {
                        notify("Secure storage is unavailable. Your password was not saved.")
                    }
                } else graph.secrets.forgetCredentialOnly()
            }
        }
        loadReceiptsInBackground(target, account)
        scope.launch { showCachedDevices() }
        scope.launch { offerUnfinishedUploads(target) }
        refresh(jobsFirst = true)
    }

    private fun loadReceiptsInBackground(target: PharosTarget, account: String) {
        scope.launch {
            val history = loadReleaseHistory(target.savedAddress, account)
            _state.update {
                if (graph.target === target && it.signedIn && it.user?.accountKey == account) {
                    it.copy(releaseHistory = history, loadingReleaseHistory = false)
                } else it
            }
        }
    }

    private fun canShowSavedQueue(): Boolean = _state.value.let { it.user != null && it.hasQueue }

    /** Ready, offline and marked stale. The next read signs in again with [creds]. */
    private fun showSavedQueue(creds: Credentials?) {
        graph.api.credentials = creds
        retryAuth = null
        _state.update {
            val account = it.user?.accountKey
            val ready = it.copy(phase = Phase.Ready, auth = null, failure = null, stale = true, balanceStale = true,
                loadingReleaseHistory = account != null)
            (if (account == null) ready else ready.withAccountPrefs(account)).withLastPrinter()
        }
        val account = _state.value.user?.accountKey
        val target = graph.target
        if (account != null && target != null) loadReceiptsInBackground(target, account)
    }

    /**
     * Stop the connect, sign-in or restore in flight. The request is cancelled at its socket and its
     * answer, if one was already on the way, is ignored.
     *
     * [showSavedQueue] applies to a restore: open the cached queue offline instead of the sign-in
     * form, keeping the credential in memory so the next refresh can sign in.
     */
    fun cancelAuth(showSavedQueue: Boolean = false) {
        val attempt = _state.value.auth ?: return
        val creds = retryAuth?.creds
        val target = graph.target
        val op = if (attempt.kind == AuthAttempt.Kind.Connecting) Op.Connect else Op.SignIn
        authJob?.cancel()
        authJob = null
        retryAuth = null
        // Given back here rather than when the request unwinds, so the form works at once.
        _state.update {
            it.copy(
                ops = it.ops - op,
                auth = null,
                failure = null,
                phase = if (it.phase == Phase.Working) Phase.SignedOut else it.phase,
            )
        }
        when (attempt.kind) {
            AuthAttempt.Kind.Connecting -> Unit

            AuthAttempt.Kind.Restoring ->
                if (showSavedQueue && canShowSavedQueue()) showSavedQueue(creds) else graph.api.credentials = null

            AuthAttempt.Kind.SigningIn, AuthAttempt.Kind.WebSession -> {
                graph.api.credentials = null
                triedWebCookies = null
                if (target != null) dropSessionCookies(target)
            }
        }
    }

    /** An abandoned attempt must not leave a live session behind in the jar. */
    private fun dropSessionCookies(target: PharosTarget) {
        val expired = graph.cookieJar.loadForRequest(target.root).map { cookie ->
            Cookie.Builder().name(cookie.name).value(cookie.value).path(cookie.path).expiresAt(1L)
                .apply { if (cookie.hostOnly) hostOnlyDomain(cookie.domain) else domain(cookie.domain) }
                .build()
        }
        graph.cookieJar.saveFromResponse(target.root, expired)
    }

    /**
     * Sign the app in with the session a finished web sign-in (CAS, MFA) left in the WebView.
     *
     * Call it for every finished page with that page's address and `CookieManager.getCookie(address)`.
     * Pages of any other origin are ignored. The server has to name a user for these cookies before
     * anything changes on screen; until then a failure is silent, because the first page of the flow
     * carries only an anonymous cookie. Nothing about this session is saved as a credential, so it
     * ends with the app.
     */
    fun adoptWebSession(pageUrl: String, cookieHeader: String) {
        val target = graph.target ?: return
        val s = _state.value
        if (s.phase != Phase.SignedOut && s.phase != Phase.Connect) return
        if (s.auth != null && s.auth.kind != AuthAttempt.Kind.WebSession) return
        if (cookieHeader == triedWebCookies || !isServerOrigin(pageUrl, target.root)) return
        val cookies = webSessionCookies(target.root, cookieHeader)
        if (cookies.isEmpty()) return
        if (s.auth != null) cancelAuth()
        if (!admit(Op.SignIn)) return
        stopBackgroundReads()
        triedWebCookies = cookieHeader
        // Only the page's own cookies may answer for it, not a leftover from an earlier session.
        dropSessionCookies(target)
        graph.cookieJar.saveFromResponse(target.root, cookies)
        val attempt = newAttempt(AuthAttempt.Kind.WebSession, target)
        authJob = launchOp(
            Op.SignIn, "Signing in", admitted = true,
            reserve = { it.copy(auth = attempt) },
            onError = { rejectWebSession(target, attempt, PharosFailure.Unknown(it)) },
        ) {
            graph.api.credentials = null
            when (val result = graph.api.refreshUser(target, includeBalance = true)) {
                is ApiResult.Err -> rejectWebSession(target, attempt, result.failure)
                is ApiResult.Ok -> if (result.value.accountKey == UnknownAccount) {
                    rejectWebSession(target, attempt, PharosFailure.NotFound("no user"))
                } else {
                    enterReady(target, result.value, creds = null, attempt = attempt, doc = settings)
                }
            }
        }
    }

    private fun rejectWebSession(target: PharosTarget, attempt: AuthAttempt, failure: PharosFailure) {
        if (_state.value.auth !== attempt) return
        MpLog.info("session", "web session not accepted (${failure.javaClass.simpleName})")
        // No verdict on the cookies themselves: let the next page load try them again.
        if (failure is PharosFailure.Offline || failure is PharosFailure.Timeout) triedWebCookies = null
        dropSessionCookies(target)
        settleAuth(attempt) { it }
    }

    // ------------------------------------------------------------------ queue

    /**
     * Refresh the balance and the queue, read side by side and shown as each arrives, so the thing
     * the user came for never waits for the other — the stock app waited for every call in its sync
     * sequence before drawing anything (docs/FINDINGS.md §8.3).
     *
     * Never refused because something else is running: a request during a refresh buys one more pass
     * after it. Returns whether a refresh is now running, so a pull indicator can be honest.
     */
    @Suppress("UNUSED_PARAMETER") // [jobsFirst] is what always happens now; kept for callers.
    fun refresh(jobsFirst: Boolean = false): Boolean {
        val target = graph.target ?: return false
        if (!_state.value.signedIn) return false
        val ticket = gate.request() ?: return true
        // A deliberate look at the queue takes over from the background one. The two must not race
        // for the same page, and this path starts the next background look itself when it lands.
        analysisWatcher?.cancel()
        refreshJob = launchOp(
            Op.Refresh, "Refreshing", admitted = true,
            onError = { e ->
                _state.update {
                    it.copy(readFailure = PharosFailure.Unknown(e), stale = it.hasQueue, outcome = it.outcome?.uncheckable())
                }
            },
        ) {
            try {
                do {
                    val epoch = gate.beginPass()
                    readQueueAndUser(target, epoch)
                } while (gate.wantsAnotherPass(ticket, epoch) && graph.target === target && _state.value.signedIn)
            } finally {
                gate.finish(ticket)
                if (_state.value.signedIn) watchAnalysis()
            }
        }
        return true
    }

    /** For moments nobody asked for a read, such as returning to the app. */
    fun refreshIfStale() {
        val s = _state.value
        if (s.refreshing || !gate.isDue(s.loadedAt, s.stale || s.balanceStale, System.currentTimeMillis())) return
        refresh()
    }

    /** There is a queue worth keeping on screen, even if it is empty. */
    private val AppState.hasQueue: Boolean get() = jobs.isNotEmpty() || loadedAt > 0L

    private suspend fun readQueueAndUser(target: PharosTarget, epoch: Long) = coroutineScope {
        fun current() = gate.isCurrent(epoch) && graph.target === target && _state.value.signedIn
        val server = if (settings == null) async { readSettings(target) } else null
        // An offline cold start has no user route yet. Restore it before asking for jobs.
        val restored = if (target.userUri == null) graph.api.refreshUser(target, includeBalance = false) else null
        val userRead = async { if (restored is ApiResult.Err) restored else graph.api.refreshUser(target, includeBalance = true) }
        val jobs: ApiResult<Page<PrintJob>> = if (restored is ApiResult.Err) restored else readLoadedQueue(target)
        if (current()) when (jobs) {
            is ApiResult.Ok -> applyJobsPage(jobs.value)

            is ApiResult.Err -> _state.update {
                /*
                 * If there is already a queue on screen, this is a refresh that failed, not a
                 * first load: keep the list, mark it stale, and let the queue say "cached N
                 * minutes ago". Dropping the jobs to an error screen would be the worst possible
                 * answer for someone standing at a printer with a full list they can still read.
                 */
                val problem = jobs.failure
                it.withFailure(problem) { copy(readFailure = problem) }
                    .copy(stale = it.hasQueue, outcome = it.outcome?.uncheckable())
            }
        }
        val user = userRead.await()
        if (server != null) publishServer(target, server.await())
        if (!current()) return@coroutineScope
        val signedOff = (user as? ApiResult.Err)?.failure
        if (graph.api.credentials == null &&
            (signedOff is PharosFailure.Unauthenticated || signedOff is PharosFailure.NotFound)) {
            endWebSession(target)
            return@coroutineScope
        }
        _state.update {
            when (user) {
                is ApiResult.Ok -> it.copy(
                    user = user.value,
                    capabilities = settings?.capabilities(graph.api.apiVersion, user.value) ?: it.capabilities,
                    balanceStale = false,
                    // Everything answered, so the connection is back. Refusals and the certificate
                    // question are still true and stay.
                    failure = if (jobs is ApiResult.Ok) it.failure?.takeUnless { f -> f.retryable } else it.failure,
                ).withDepartmentDefault(user.value.accountKey)

                is ApiResult.Err -> {
                    val problem = user.failure
                    it.withFailure(problem) { copy(readFailure = this.readFailure ?: problem) }.copy(balanceStale = true)
                }
            }
        }
        /*
         * A refresh that produced both a queue page and a user is the moment to persist the
         * offline snapshot. Wire bodies, re-parsed on boot by the same code that parsed them
         * here — see [SnapshotCache]. Best-effort by design: a cache write that fails must
         * never turn a successful refresh into a failure.
         */
        val jobsBody = (jobs as? ApiResult.Ok)?.body
        val userBody = (user as? ApiResult.Ok)?.body
        if (jobsBody != null && userBody != null) {
            graph.snapshot.saveAsync(
                SnapshotCache.Snapshot(
                    savedAt = System.currentTimeMillis(),
                    host = target.displayHost,
                    apiVersion = graph.api.apiVersion ?: _state.value.apiVersion,
                    jobsBody = jobsBody,
                    userBody = userBody,
                    settingsBody = settings?.raw?.encode(),
                ),
            )
        }
    }

    /** A web session has no password to renew itself with, so its end is a sign-in question. */
    private fun endWebSession(target: PharosTarget) {
        dropSessionCookies(target)
        triedWebCookies = null
        _state.update {
            it.copy(phase = Phase.SignedOut, notice = "Your single sign-on session ended. Sign in again.", noticeAction = null)
        }
    }

    /**
     * Read the queue again to the depth already on screen, so a refresh never shortens the list.
     * Shared by the deliberate refresh, the background look that waits for a document to be priced,
     * and the search for an upload that may have arrived.
     */
    private suspend fun readLoadedQueue(target: PharosTarget): ApiResult<Page<PrintJob>> {
        val first = graph.api.printJobs(target, skip = 0)
        if (first !is ApiResult.Ok) return first
        var page = first.value
        val jobs = page.items.associateBy { it.location }.toMutableMap()
        val wanted = _state.value.jobs.size
        val visited = mutableSetOf<String>()
        while (jobs.size < wanted && page.hasMoreAfter(jobs.size)) {
            val next = page.absoluteNextPage ?: break
            if (!visited.add(next)) break
            when (val result = graph.api.nextPage(target, page)) {
                is ApiResult.Err -> return result
                is ApiResult.Ok -> {
                    page = result.value
                    val before = jobs.size
                    jobs.putAll(page.items.associateBy { it.location })
                    if (jobs.size == before) { page = page.copy(nextPageLink = null); break }
                }
            }
        }
        return first.copy(value = page.copy(items = jobs.values.toList(), count = first.value.count))
    }

    /**
     * Put one fresh reading of the queue on screen. Every caller goes through here, or a queue would
     * change character depending on who asked for it.
     */
    private fun applyJobsPage(page: Page<PrintJob>) {
        savedJobsPage = page
        _state.update {
            val items = page.items.distinctBy { job -> job.location }
            val more = page.hasMoreAfter(items.size)
            // A job that is no longer waiting cannot be released, and keeping it selected disables
            // the whole selection.
            val selection = it.selection.intersect(items.filter { job -> job.pending }.map { job -> job.location }.toSet())
            val gone = it.chosen.count { job ->
                job.pending && queueCheck(job.location, items, complete = !more) == QueueCheck.NoLongerWaiting
            }
            // The Result screen explains its own jobs.
            val say = if (gone > 0 && it.outcome == null) {
                if (gone == 1) "1 selected document is no longer waiting, so it was deselected."
                else "$gone selected documents are no longer waiting, so they were deselected."
            } else null
            it.copy(
                jobs = items,
                selection = selection,
                jobsCount = page.count,
                nextJobsPage = if (more) page else null,
                loadedAt = System.currentTimeMillis(),
                readFailure = null,
                stale = false,
                outcome = it.outcome?.checkedAgainst(items, complete = !more),
                notice = say ?: it.notice,
                noticeAction = if (say != null) null else it.noticeAction,
            )
        }
    }

    /**
     * Keep looking at the queue while the server is still working on a document, then stop.
     *
     * Polling remains available when the notification connection cannot be established. A document GMU has
     * accepted is *not* priced yet — conversion, page counting and costing run server-side and
     * complete in about six seconds — so the single queue read that fires the instant an upload
     * returns always lands mid-analysis, and its row says "still counting". Before this, nothing
     * asked again: the price appeared only after a restart or a manual pull, which reads to a
     * student as the app having failed the first time (defect 19, reported from a Pixel).
     *
     * Bounded, because some jobs never become priced. GMU answers `PageCounting: Failed` for a
     * document it cannot parse and `-1` for a cost centre it rejects, and 60 more requests will not
     * change either answer; [stillAwaitsCosting] excludes the first and the budget covers the
     * second. When the budget runs out the row keeps its honest words and the refresh arrow in the
     * top bar remains the unbounded option.
     */
    private fun watchAnalysis() {
        if (analysisWatcher?.isActive == true) return
        analysisWatcher = scope.launch {
            var spent = 0L
            while (isActive && spent < AnalysisPollBudgetMs && _state.value.signedIn &&
                _state.value.jobs.any { stillAwaitsCosting(it) }) {
                delay(AnalysisPollMs)
                val target = graph.target ?: return@launch
                // A refresh, an upload or a release owns the queue: let it land. The budget is for
                // reads, so waiting costs nothing.
                if (_state.value.refreshing || _state.value.mutating) continue
                spent += AnalysisPollMs
                val epoch = gate.epoch
                val jobs = readLoadedQueue(target)
                if (!gate.isCurrent(epoch) || graph.target !== target) continue
                when (jobs) {
                    is ApiResult.Ok -> applyJobsPage(jobs.value)
                    // Quiet on purpose: a background look that fails must not trade a readable
                    // queue for an error screen. The queue marks itself stale and says so.
                    is ApiResult.Err -> _state.update {
                        val problem = jobs.failure
                        it.withFailure(problem) { copy(readFailure = problem) }.copy(stale = it.hasQueue)
                    }
                }
            }
        }
    }

    fun loadMoreJobs() {
        val target = graph.target ?: return
        val shown = _state.value
        if (!shown.signedIn || shown.nextJobsPage == null) return
        val page = savedJobsPage?.takeIf { it.hasMoreAfter(shown.jobs.size) } ?: return
        launchOp(Op.LoadMore, "Loading more jobs", onError = { e ->
            _state.update { it.copy(readFailure = PharosFailure.Unknown(e)) }
        }) {
            val epoch = gate.epoch
            when (val more = graph.api.nextPage(target, page)) {
                is ApiResult.Ok -> if (gate.isCurrent(epoch)) {
                    savedJobsPage = more.value
                    _state.update {
                        val merged = (it.jobs + more.value.items).distinctBy { job -> job.location }
                        it.copy(
                            jobs = merged,
                            nextJobsPage = if (merged.size > it.jobs.size && more.value.hasMoreAfter(merged.size)) more.value else null,
                            jobsCount = more.value.count ?: it.jobsCount,
                            readFailure = null,
                        )
                    }
                    // A refresh already on the wire asked for the shorter list and would cut this one.
                    gate.wrote()
                    watchAnalysis()
                }

                is ApiResult.Err -> _state.update { it.withFailure(more.failure) { copy(readFailure = more.failure) } }
            }
        }
    }

    // ------------------------------------------------------------------ upload

    /** Queue a document. See [uploadAll]. */
    fun upload(source: UploadSource) = uploadAll(listOf(source))

    /**
     * Queue one or more documents. False when nothing was started, with a notice saying why.
     *
     * Everything checkable locally is checked locally *before* the bytes move — capability, size,
     * extension — because the server's answer to each is a 403/413/415 that arrives after the user
     * has watched a progress bar for the whole upload. The server's answer still wins
     * ([PharosFailure.UploadDenied] and friends are rendered when they arrive); this only avoids
     * paying for the round trip.
     *
     * A multi-file pick is sent **one file at a time, in order**, because that is what the wire is:
     * `POST {UserUri}/printjobs` takes one `MetaData`+`Content` pair, and Pharos has no batch upload
     * (docs/PHAROS-API-FINDINGS.md §2 — the only bulk endpoints are `cost`, `PATCH` and `DELETE`, and
     * all three take jobs that already exist). Sequential is also the only ordering that keeps the
     * progress bar honest. A file the server refuses does not stop the others, unless the failure is
     * about the connection or the account — see [stopsBatch].
     */
    fun uploadAll(sources: List<UploadSource>): Boolean {
        if (sources.isEmpty()) return false
        val target = graph.target
        val before = _state.value
        if (target == null || !before.signedIn) {
            notify("Sign in first.")
            return false
        }
        val caps = before.capabilities
        val limit = caps?.maxUploadBytes ?: settings?.maxUploadBytes

        if (caps != null && !caps.canUpload) {
            // Local gate, so the user learns before 40 MB has moved. The server still has the last
            // word — 403 arrives as PharosFailure.UploadDenied and is rendered the same way.
            notify(caps.uploadBlockReason ?: "This account cannot upload documents")
            return false
        }
        if (!admit(Op.Upload)) return false

        val files = sources.map { PickedFile.of(it) }
        val plan = planUpload(sources, limit)
        unsent = null
        forgetPending(plan.overLimit)
        if (plan.nothingToSend) {
            _state.update {
                it.copy(
                    uploadFiles = files,
                    uploadIndex = 0,
                    uploadNotSent = files.map { f -> f.name },
                    uploadRetryable = emptyList(),
                    uploadAmbiguous = false,
                    uploadFailedFile = files.singleOrNull(),
                    uploadFailure = PharosFailure.TooLarge(limit, oversizeSentence(plan.overLimit, limit), locallyGated = true),
                )
            }
            return true
        }
        plan.overLimit.forEach {
            MpLog.warn("upload", "${it.fileName} is over the published limit and will not be sent")
        }
        sources.filter { MimeTypes.forExtension(it.extension) == null }
            // Not fatal: the resolver may have supplied a type the vendor table lacks. Say so and
            // still try, because the server is the authority.
            .forEach { MpLog.warn("upload", "extension .${it.extension} is not in the vendor allowlist") }

        val sending = plan.send
        _uploadFraction.value = 0f
        _uploadBytes.value = 0L
        launchOp(
            Op.Upload,
            if (sending.size == 1) sendingLabel(sending.first().fileName, 1, 1) else "Uploading ${sending.size} documents",
            admitted = true,
            // Reserved before launching so the queue shows progress immediately and another
            // picker/share callback cannot start a second batch during coroutine dispatch.
            reserve = {
                it.copy(
                    upload = UploadProgress(),
                    uploadPhase = UploadPhase.Opening,
                    uploadCancelling = false,
                    uploadFiles = files,
                    uploadIndex = sources.indexOf(sending.first()) + 1,
                    uploadNotSent = plan.overLimit.map { source -> source.fileName },
                    uploadRetryable = emptyList(),
                    uploadAmbiguous = false,
                    uploadFailedFile = null,
                    uploadFailure = null,
                )
            },
        ) {
            try {
                sendBatch(target, sources, plan, limit)
            } finally {
                _state.update {
                    if (it.upload == null) it
                    else it.copy(upload = null, uploadPhase = UploadPhase.Idle, uploadCancelling = false, uploadIndex = 0)
                }
            }
        }
        return true
    }

    private suspend fun sendBatch(target: PharosTarget, sources: List<UploadSource>, plan: UploadPlan, limit: Long?) {
        val sending = plan.send
        val skippedForSize = plan.overLimit.map { it.fileName }
        val knownBefore = _state.value.jobs.map { it.location }.toSet()
        val startedAt = System.currentTimeMillis()
        val sent = mutableListOf<UploadSource>()
        val refused = mutableListOf<UploadSource>()
        val retryable = mutableListOf<UploadSource>()
        val maybeArrived = mutableListOf<UploadSource>()
        var notAttempted: List<UploadSource> = sending
        var lastFailure: PharosFailure? = null

        try {
            val finishing = settings?.defaultFinishing() ?: FinishingPayload.from(null)
            // A printer this app only suggested is not the user's choice, so it is not sent as one.
            val printer = _state.value.selectedDevice?.takeIf { printerChosen }
            val body = PrintRequests.metaData(finishing, printer?.location)
            for ((position, source) in sending.withIndex()) {
                if (_state.value.uploadCancelling) {
                    lastFailure = PharosFailure.Cancelled(afterSend = false)
                    break
                }
                notAttempted = sending.drop(position + 1)
                val progress = UploadProgress()
                _uploadFraction.value = 0f
                _uploadBytes.value = 0L
                _state.update {
                    it.copy(
                        upload = progress,
                        uploadPhase = UploadPhase.Opening,
                        uploadIndex = sources.indexOf(source) + 1,
                        // A refusal about file 2 of 4 must not still be on screen while file 3 goes up.
                        uploadNotSent = skippedForSize + refused.map { s -> s.fileName },
                    )
                }
                val tracker = SendTracker(source)
                when (val result = sendOne(target, source, body, progress, tracker)) {
                    is ApiResult.Ok -> {
                        sent += source
                        forgetPending(listOf(source))
                    }

                    is ApiResult.Err -> {
                        val failure = result.failure
                        refused += source
                        lastFailure = failure
                        if (failure.isRetryableUpload) retryable += source else forgetPending(listOf(source))
                        if (uploadMayHaveArrived(failure, tracker.allBytesLeft)) maybeArrived += source
                        // The reasons that stop a batch (no network, session gone, this host is
                        // not Pharos at all) will not fix themselves between file 2 and file 3, so
                        // stop rather than fail the rest of the pick the same way.
                        if (failure.stopsBatch) break
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            MpLog.error("upload", "the batch stopped unexpectedly", e)
            lastFailure = PharosFailure.Unknown(e)
        }

        gate.wrote()
        // Look before offering to send again: a file whose answer was lost may already be there.
        if (maybeArrived.isNotEmpty()) {
            val arrived = lookForArrivals(target, maybeArrived, sent.map { it.fileName }, knownBefore, startedAt).orEmpty()
            sent += arrived
            refused -= arrived.toSet()
            retryable -= arrived.toSet()
            maybeArrived -= arrived.toSet()
            forgetPending(arrived)
        }
        val again = retryable + notAttempted
        unsent = if (again.isEmpty()) null else
            Unsent(again, maybeArrived.toList(), sent.map { it.fileName }, knownBefore, startedAt)

        val notAttemptedNames = notAttempted.map { it.fileName }
        val failure = lastFailure
        val summary = if (failure is PharosFailure.Cancelled) {
            cancelledSummary(sent.size, sending.size, maybeArrived.isNotEmpty())
        } else {
            batchSummary(sent.map { it.fileName }, refused.map { it.fileName }, skippedForSize, notAttemptedNames)
        }
        /*
         * Preserve the upload issue separately from refresh failures, and re-read the queue at
         * the end. A status code alone is not enough to act on: when GMU answered a real upload
         * with `405` (wrong URL — see [dev.ahnafnafee.masonprint.data.net.uploadUrl]), the queue still said
         * "0 on the server", and the only way a student could tell that nothing had arrived was
         * to pull to refresh themselves. The separate uploadFailure survives a refresh that
         * fails too, while the remembered queue is replaced with whatever the server actually
         * holds. One refresh for the whole batch, not one per file: each is a full page of jobs.
         */
        _state.update {
            it.copy(
                upload = null,
                uploadPhase = UploadPhase.Idle,
                uploadCancelling = false,
                uploadIndex = 0,
                uploadNotSent = refused.map { s -> s.fileName } + skippedForSize + notAttemptedNames,
                uploadRetryable = again.map { s -> s.fileName },
                uploadAmbiguous = maybeArrived.isNotEmpty(),
                // Only name a file for the failure card when exactly one file failed; with two
                // the card would quote the last refusal while pretending it covered both.
                uploadFailedFile = refused.singleOrNull()?.let { s -> PickedFile.of(s) },
                uploadFailure = when {
                    refused.isNotEmpty() || notAttempted.isNotEmpty() -> failure
                    skippedForSize.isNotEmpty() -> PharosFailure.TooLarge(limit, null, locallyGated = true)
                    else -> null
                },
                // Certificate approval uses the shared trust prompt.
                failure = (failure as? PharosFailure.TlsNotTrusted) ?: it.failure,
                notice = summary,
                noticeAction = null,
            )
        }
        if (failure !is PharosFailure.TlsNotTrusted) refresh()
    }

    /** What OkHttp's writer thread has reported about one file. */
    private class SendTracker(private val source: UploadSource) {
        val bytes = AtomicLong(0L)
        @Volatile var bodySent = false

        /** False once the file is settled: a late callback must not draw on the next one's bar. */
        @Volatile var live = true

        /** Counts the document itself, so a cut in the closing bytes is still treated as sent. */
        val allBytesLeft: Boolean get() = bodySent || (source.sizeBytes > 0 && bytes.get() >= source.sizeBytes)
    }

    /**
     * Send one file, giving up when nothing has moved for too long. The socket timeouts cannot do
     * this alone: they allow minutes of silence, and a frozen bar gives the user nothing to act on.
     */
    private suspend fun sendOne(
        target: PharosTarget,
        source: UploadSource,
        metaData: String,
        progress: UploadProgress,
        tracker: SendTracker,
    ): ApiResult<UploadOutcome> = try {
        coroutineScope {
            val call = async<ApiResult<UploadOutcome>> {
                // After an offline start nothing has told this session where the user's queue lives.
                val route = if (target.userUri == null) graph.api.refreshUser(target, includeBalance = false) else null
                if (route is ApiResult.Err) route
                else graph.api.upload(
                    target, source, metaData,
                    onHeartbeat = { bytes -> onUploadBytes(bytes, progress, tracker) },
                    onProgress = { fraction -> onUploadProgress(fraction, progress, tracker) },
                )
            }
            uploadCall = call
            var stalled = false
            val watchdog = launch {
                val clock = StallClock()
                while (true) {
                    delay(WatchdogTickMs)
                    if (clock.tick(tracker.bytes.get(), tracker.bodySent)) {
                        MpLog.warn("upload", "nothing has moved for too long (all sent: ${tracker.bodySent}); giving up")
                        stalled = true
                        call.cancel()
                        break
                    }
                }
            }
            try {
                call.await()
            } catch (e: CancellationException) {
                ensureActive() // sign-out cancels this whole upload, which is not a result
                ApiResult.Err(
                    if (stalled) PharosFailure.Timeout(writePhase = !tracker.allBytesLeft)
                    else PharosFailure.Cancelled(afterSend = tracker.allBytesLeft),
                )
            } finally {
                tracker.live = false
                watchdog.cancel()
                if (uploadCall === call) uploadCall = null
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ApiResult.Err(PharosFailure.Unknown(e))
    }

    /** On OkHttp's thread, every 64 KB. */
    private fun onUploadBytes(bytes: Long, progress: UploadProgress, tracker: SendTracker) {
        val first = tracker.bytes.getAndSet(bytes) == 0L
        if (!tracker.live) return
        if (first) showUploadPhase(progress, UploadPhase.Sending)
        if (bytes - _uploadBytes.value >= 256 * 1024) _uploadBytes.value = bytes
    }

    /** On OkHttp's thread. `1f` arrives once, when the whole request has left. */
    private fun onUploadProgress(fraction: Float, progress: UploadProgress, tracker: SendTracker) {
        if (fraction >= 1f) tracker.bodySent = true
        if (!tracker.live) return
        progress.set(fraction)
        val shown = _uploadFraction.value
        when {
            fraction >= 1f -> {
                _uploadFraction.value = 1f
                showUploadPhase(progress, UploadPhase.Finishing)
            }
            fraction < 0f -> _uploadFraction.value = UnknownUploadFraction
            fraction - shown >= 0.01f -> _uploadFraction.value = fraction
        }
    }

    private fun showUploadPhase(progress: UploadProgress, phase: UploadPhase) = _state.update {
        if (it.upload === progress) it.copy(uploadPhase = phase) else it
    }

    /** Stop the current file and leave the rest unsent. They all stay available to [retryUpload]. */
    fun cancelUpload() {
        if (_state.value.upload == null || _state.value.uploadCancelling) return
        _state.update { it.copy(uploadCancelling = true) }
        uploadCall?.cancel()
    }

    /**
     * Send the unconfirmed files again. If one of them may have arrived, the queue is read first and
     * only what is missing is sent; when it cannot be read, nothing is.
     */
    fun retryUpload() {
        if (unsent == null) {
            notify("There is nothing left to send again.")
            return
        }
        if (!admit(Op.Upload)) return
        checkUnsent { left -> uploadAll(left) }
    }

    /** Look for files whose answer was lost, and say what the queue shows. */
    fun checkUnconfirmedUploads() {
        if (unsent == null || !admit(Op.Upload)) return
        checkUnsent { left ->
            notify(
                if (left.size == 1) "\"${left.first().fileName}\" is not in the queue yet. You can send it again."
                else "${left.size} documents are not in the queue yet. You can send them again.",
            )
        }
    }

    /** Settle what the queue can settle, then hand over whatever is still missing. */
    private fun checkUnsent(whenMissing: (List<UploadSource>) -> Unit) {
        val target = graph.target ?: return
        if (unsentCheck?.isActive == true) return
        unsentCheck = scope.launch {
            if (!settleUnsent(target)) {
                notify("The queue could not be checked, so nothing was sent. Try again in a moment.")
                return@launch
            }
            val left = unsent?.sources
            if (left == null) notify("Found in the queue. Nothing needs to be sent again.") else whenMissing(left)
        }
    }

    /** Drop the files that turn out to be in the queue. False when the queue could not be read. */
    private suspend fun settleUnsent(target: PharosTarget): Boolean {
        val batch = unsent ?: return true
        if (batch.maybeArrived.isEmpty()) return true
        val arrived = lookForArrivals(target, batch.maybeArrived, batch.confirmed, batch.knownBefore, batch.startedAt)
            ?: return false
        if (unsent !== batch || arrived.isEmpty()) return true
        forgetPending(arrived)
        val left = batch.sources - arrived.toSet()
        val maybe = batch.maybeArrived - arrived.toSet()
        unsent = if (left.isEmpty()) null else
            Unsent(left, maybe, batch.confirmed + arrived.map { it.fileName }, batch.knownBefore, batch.startedAt)
        _state.update {
            val names = it.uploadNotSent.toMutableList()
            arrived.forEach { source -> names.remove(source.fileName) }
            it.copy(
                uploadNotSent = names,
                uploadRetryable = left.map { s -> s.fileName },
                uploadAmbiguous = maybe.isNotEmpty(),
                uploadFailedFile = if (names.isEmpty()) null else it.uploadFailedFile,
                uploadFailure = if (names.isEmpty()) null else it.uploadFailure,
            )
        }
        return true
    }

    /** Which of [candidates] the server already holds, or null when it could not be asked. */
    private suspend fun lookForArrivals(
        target: PharosTarget,
        candidates: List<UploadSource>,
        confirmed: List<String>,
        knownBefore: Set<String>,
        startedAt: Long,
    ): List<UploadSource>? = withTimeoutOrNull(ArrivalLookMs) {
        delay(1_500) // Pharos may need a moment to register the job after an abrupt disconnect.
        val epoch = gate.epoch
        when (val read = readLoadedQueue(target)) {
            is ApiResult.Err -> null
            is ApiResult.Ok -> {
                if (gate.isCurrent(epoch) && _state.value.signedIn) applyJobsPage(read.value)
                arrivedUploads(candidates, confirmed, read.value.items, knownBefore, startedAt, System.currentTimeMillis())
            }
        }
    }

    /**
     * Documents handed over in an earlier run whose outcome nobody saw. They are offered, never sent
     * by themselves: the process may have died after the server had them.
     */
    private suspend fun offerUnfinishedUploads(target: PharosTarget) {
        graph.pendingUploads.restore()
        val left = graph.pendingUploads.items.value.filter { it.handedOver }
        if (left.isEmpty() || unsent != null || _state.value.mutating) return
        val sources = graph.pendingUploads.sources(left.map { it.id })
        if (sources.isEmpty()) return
        unsent = Unsent(sources, sources, emptyList(), emptySet(), left.minOf { it.addedAt })
        val names = sources.map { it.fileName }
        _state.update {
            it.copy(
                uploadFiles = sources.map { s -> PickedFile.of(s) },
                uploadNotSent = names,
                uploadRetryable = names,
                uploadAmbiguous = true,
                uploadFailedFile = null,
                uploadFailure = null,
            )
        }
        settleUnsent(target)
    }

    /** Settled one way or the other, so the kept copy can go. */
    private fun forgetPending(sources: List<UploadSource>) {
        val ids = sources.mapNotNull { it.pendingId }
        if (ids.isNotEmpty()) scope.launch { graph.pendingUploads.remove(ids) }
    }

    // ------------------------------------------------------------------ devices & release

    /**
     * Read the printer list, unless the one on screen is younger than [DeviceListTtlMs]. [force] is
     * the user asking. A failure keeps the list that is there and says why in `devicesFailure`.
     */
    fun loadDevices(force: Boolean = false) {
        val target = graph.target ?: return
        val shown = _state.value
        if (!force && shown.devices.isNotEmpty() &&
            isFresh(shown.devicesLoadedAt, System.currentTimeMillis(), DeviceListTtlMs)) return
        launchOp(
            Op.Devices, "Finding printers",
            onError = { e -> _state.update { it.copy(devicesFailure = PharosFailure.Unknown(e)) } },
        ) {
            /*
             * Every page, not just the first. GMU answers `Count: 302` and serves 200 at a time, so a
             * single call silently lost 102 stations — and a student whose printer was one of them
             * could not find it in the list at all. The list is read once and cached, so paging it
             * out in full here is cheaper than making the screen page on scroll.
             */
            val pageSize = 200
            val cap = 2_000
            val all = LinkedHashMap<String, Device>()
            var failure: PharosFailure? = null
            while (true) {
                when (val result = graph.api.devices(target, skip = all.size, pageSize = pageSize)) {
                    is ApiResult.Err -> {
                        failure = result.failure
                        break
                    }

                    is ApiResult.Ok -> {
                        val page = result.value
                        val before = all.size
                        page.items.forEach { device -> if (device.location !in all) all[device.location] = device }
                        if (all.size == before || !page.hasMoreAfter(all.size) || all.size >= cap) break
                    }
                }
            }
            if (graph.target !== target) return@launchOp
            val found = all.values.toList()
            val problem = failure
            // A refusal partway keeps what already arrived — a partial list still finds most
            // printers, where an empty one finds none — but never at the cost of a longer one.
            if (problem != null && found.size <= _state.value.devices.size) {
                _state.update { it.withFailure(problem) { copy(devicesFailure = problem) } }
                return@launchOp
            }
            // 0 = not complete, so the next visit reads it again.
            val loadedAt = if (problem == null) System.currentTimeMillis() else 0L
            graph.prefs.saveCachedDevices(found, loadedAt)
            _state.update {
                val listed = it.copy(devices = found, devicesLoadedAt = loadedAt, devicesFailure = null).withLastPrinter()
                if (problem == null) listed else listed.withFailure(problem) { copy(devicesFailure = problem) }
            }
        }
    }

    /**
     * The document behind a job, downloaded for preview and kept in the cache directory.
     *
     * Cached by job location: a job's content cannot change once it is on the server, so a second
     * look costs nothing. The cache directory is the right home for it — the OS may reclaim it, and
     * a queued document is always re-downloadable. The failure goes to the caller and nowhere else.
     */
    suspend fun loadDocument(job: PrintJob): ApiResult<File> = previewDownloads.withLock {
        val target = graph.target ?: return@withLock ApiResult.Err(PharosFailure.NotFound(job.location))
        val identity = "${target.root}|${_state.value.user?.accountKey}|${job.location}"
        try {
            withContext(graph.ioDispatcher) { downloadDocument(target, job, identity) }
        } catch (e: IOException) {
            ApiResult.Err(PharosFailure.Unknown(e))
        }
    }

    private suspend fun downloadDocument(target: PharosTarget, job: PrintJob, identity: String): ApiResult<File> {
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val dir = File(graph.app.cacheDir, "preview").apply { mkdirs() }
        val dest = File(dir, "$key.pdf")
        if (dest.exists() && dest.length() > 0L) return ApiResult.Ok(dest, 200)
        val partial = File.createTempFile("download-", ".part", dir)
        try {
            return when (val result = graph.api.jobContent(target, job.location, partial)) {
                is ApiResult.Err -> result
                is ApiResult.Ok -> when {
                    partial.length() == 0L -> throw IOException("The server returned an empty document")
                    !partial.renameTo(dest) -> throw IOException("The document could not be saved on this phone")
                    else -> ApiResult.Ok(dest, result.status)
                }
            }
        } finally {
            partial.delete()
        }
    }

    /** [loadDocument] without the reason. */
    suspend fun documentFor(job: PrintJob): File? = loadDocument(job).getOrNull()

    /** Resolving a code only chooses a printer. Release always requires the review screen. */
    fun resolveDeviceToken(token: String) {
        val target = graph.target
        if (target == null || !_state.value.signedIn) {
            notify("Sign in first.")
            return
        }
        launchOp(
            Op.ResolveCode, "Reading printer code",
            reserve = { it.copy(codeResolved = false, codeFailure = null) },
            onError = { e -> _state.update { it.copy(codeFailure = PharosFailure.Unknown(e)) } },
        ) {
            when (val result = graph.api.deviceById(target, token)) {
                is ApiResult.Ok -> {
                    printerChosen = true
                    _state.update { it.copy(selectedDevice = result.value, codeResolved = true, codeFailure = null) }
                }
                is ApiResult.Err -> _state.update { it.withFailure(result.failure) { copy(codeFailure = result.failure) } }
            }
        }
    }

    fun consumeResolvedCode() = _state.update { it.copy(codeResolved = false) }

    fun dismissCodeFailure() = _state.update { it.copy(codeFailure = null) }

    fun selectDevice(device: Device?) {
        printerChosen = true
        _state.update { it.copy(selectedDevice = device) }
    }

    /**
     * Choose what pays for the next release. `null` means the user's own balance.
     *
     * Not validated against `User.CostCenters`: a department code the bursar issued yesterday is
     * not in the list the server sends today, and the server is the authority anyway — a wrong code
     * comes back as a refusal naming the code, which [dev.ahnafnafee.masonprint.ui.headline] surfaces.
     */
    fun setCostCenter(code: String?) {
        val trimmed = code?.trim()?.takeIf { it.isNotEmpty() }
        _state.update { it.copy(costCenter = trimmed, fundingChosenManually = true) }
        // Remembered against the signed-in account, so it comes back on the next sign-in.
        val account = _state.value.user?.accountKey ?: graph.prefs.lastAccount
        if (account != null) scope.launch {
            if (trimmed != null) graph.prefs.setCostCenterFor(account, trimmed)
            /*
             * Charging to a code is also a vote to use it again. The code is saved with whatever
             * description any loaded list knows, so the next "Pay with" offers it as a tap instead
             * of a typing exercise — the server's directory cannot do this, because it does not
             * exist (a search answers with the codes already on the account).
             */
            if (trimmed != null) {
                graph.prefs.noteCostCenterUsed(account, trimmed, knownCostCenter(trimmed)?.description)
                _state.update { it.copy(savedCostCenters = graph.prefs.savedCostCentersFor(account)) }
            }
        }
    }

    /**
     * Removes a code from the saved list. The active funding source is untouched: forgetting a
     * shortcut is not switching funding, and the code stays chargeable by typing it.
     */
    fun unsaveCostCenter(code: String) {
        val account = _state.value.user?.accountKey ?: graph.prefs.lastAccount ?: return
        val next = _state.value.savedCostCenters.filterNot { it.code.equals(code, ignoreCase = true) }
        if (next.size == _state.value.savedCostCenters.size) return
        _state.update { it.copy(savedCostCenters = next) }
        scope.launch { graph.prefs.setSavedCostCentersFor(account, next) }
    }

    /** The server's own record of a code, from any list this session has loaded, or null. */
    private fun knownCostCenter(code: String): CostCenter? {
        val snapshot = _state.value
        return snapshot.capabilities?.usableCostCenters?.firstOrNull { it.code.equals(code, true) }
            ?: snapshot.costCenterResults.firstOrNull { it.code.equals(code, true) }
            ?: snapshot.user?.costCenters?.firstOrNull { it.code.equals(code, true) }
    }

    /**
     * `GET {UserUri}/costcenters?search=`. The web client pages these six at a time; the clone asks
     * for a dozen because someone typing a department prefix wants to scan the list, not page it.
     *
     * A failure here is deliberately *not* surfaced as a `failure`: on this API an unknown path
     * answers 401 rather than 404, so a deployment with cost-centre search switched off would look
     * like a broken sign-in. The dialog keeps the free-text field for exactly that case.
     */
    fun searchCostCenters(query: String) {
        val target = graph.target ?: return
        if (!_state.value.signedIn) {
            notify("Sign in first.")
            return
        }
        if (_state.value.searchingCostCenters) return
        val account = _state.value.user?.accountKey
        fun current() = graph.target === target && _state.value.signedIn && _state.value.user?.accountKey == account
        _state.update { it.copy(searchingCostCenters = true) }
        scope.launch {
            try {
                when (val result = graph.api.costCenters(target, query, pageSize = 12)) {
                    is ApiResult.Ok -> if (current()) _state.update { state ->
                        state.copy(
                            costCenterResults = (state.costCenterResults + result.value)
                                .distinctBy { it.code }
                                .filter { it.code.isNotBlank() }
                                .take(40),
                        )
                    }

                    is ApiResult.Err -> if (current())
                        notify("This server did not answer the cost-centre search. You can still type the code.")
                }
            } finally {
                if (current()) _state.update { it.copy(searchingCostCenters = false) }
            }
        }
    }

    /**
     * Star or unstar a printer for the signed-in account.
     *
     * Local, and deliberately so: Pharos has no notion of a favourite, and inventing a server field
     * for one would be a write this app cannot verify. A star is a preference about a person, not a
     * fact about a device.
     */
    fun toggleFavouriteDevice(device: Device) {
        val account = _state.value.user?.accountKey ?: graph.prefs.lastAccount ?: return
        val location = device.location.takeIf { it.isNotBlank() } ?: return
        val next = _state.value.favouriteDevices.let {
            if (location in it) it - location else it + location
        }
        graph.prefs.setFavouriteDevicesFor(account, next)
        _state.update { it.copy(favouriteDevices = next) }
    }

    /**
     * Release [jobs] at the chosen printer and record what happened **per job**.
     *
     * Two things learned the hard way shape this. The endpoint answers 200 with a per-job array, so a
     * refusal is *inside* the success — a release that moved nothing looks like one that moved
     * everything unless each row is read (docs/PHAROS-API-FINDINGS.md §2c). And `CostCenterCode` is a
     * request, not a receipt: GMU has echoed an empty code back from a 200 write, so the Result
     * screen says what the release was *asked* to charge, never "Charged to X".
     *
     * A release without an answer is never sent again by the app. The queue is re-read instead, and
     * each job in the outcome says what that showed ([QueueCheck]).
     */
    fun releaseSelected(jobs: List<PrintJob>) {
        val target = graph.target
        val before = _state.value
        val device = before.selectedDevice
        if (target == null || !before.signedIn) {
            notify("Sign in first.")
            return
        }
        if (before.loadingReleaseHistory) {
            notify("Checking recent releases. Try again in a moment.")
            return
        }
        if (jobs.isEmpty()) {
            notify("Select a document first.")
            return
        }
        if (device == null) {
            notify("Choose a printer first.")
            return
        }
        // Against the newest queue, not the list the screen was drawn from.
        val waiting = before.jobs.filter { it.pending }.map { it.location }.toSet()
        if (jobs.any { it.location !in waiting }) {
            notify("A selected document is no longer waiting. Check the queue and select again.")
            return
        }
        val costCenter = before.costCenter
        val names = jobs.associate { it.location to (it.name ?: it.location.substringAfterLast('/')) }
        val balance = before.balanceText
        val intent = before.fundingLabel
        val printer = device.label
        val requestedAt = System.currentTimeMillis()
        val batch = java.util.UUID.randomUUID().toString()
        fun record(accepted: Set<String>, refused: Set<String> = emptySet()) {
            val additions = jobs.filter { it.location !in refused }.map { job ->
                ReleaseRecord("$batch:${job.location}", job.location, names[job.location].orEmpty(),
                    device.location, printer, requestedAt, job.location in accepted)
            }
            _state.update { it.copy(releaseHistory = mergeReleaseHistory(
                it.releaseHistory.filterNot { receipt -> receipt.id.startsWith("$batch:") }, additions)) }
        }
        fun unanswered(failure: PharosFailure) {
            gate.wrote()
            // A server that said no released nothing, so there is no receipt to warn about later.
            record(emptySet(), if (releaseMayHaveLanded(failure)) emptySet() else names.keys)
            _state.update {
                it.copy(
                    outcome = ReleaseOutcome(
                        printer = printer,
                        fundingIntent = intent,
                        requested = jobs.size,
                        released = emptyList(),
                        // `reason = null` on purpose: the Result screen quotes
                        // `transport.headline()` for all of these, so the wording stays the
                        // one the failure-text tests already pin.
                        refused = jobs.map { j ->
                            RefusedJob(names[j.location] ?: j.location, null, null, j.location, QueueCheck.Checking)
                        },
                        balanceBefore = balance,
                        balanceAfter = balance,
                        transport = failure,
                    ),
                )
            }
        }
        launchOp(
            Op.Release, "Releasing ${jobs.size} job(s)",
            onError = { e ->
                unanswered(PharosFailure.Unknown(e))
                refresh()
            },
        ) {
            gate.wrote()
            // Persist the attempt before sending: process death or a lost response leaves an honest receipt.
            record(emptySet())
            saveReleaseHistory()
            val body = PrintRequests.release(jobs, device.location, before.user?.cardId, costCenterCode = costCenter)
            when (val result = graph.api.release(target, body)) {
                is ApiResult.Err -> unanswered(result.failure)

                is ApiResult.Ok -> {
                    gate.wrote()
                    val op = result.value
                    val failed = op.failures.mapNotNull { r -> r.strIn("Location", "JobLocation") }.toSet()
                    val refused = op.failures.map { row ->
                        val loc = row.strIn("Location", "JobLocation")
                        RefusedJob(
                            name = names[loc] ?: loc?.substringAfterLast('/').orEmpty().ifBlank { "A job" },
                            reason = cleanSentence(row.strIn("UserMessage", "Message")?.htmlUnescaped()),
                            status = (row.dbl("Status") ?: row.dbl("StatusCode"))?.toInt(),
                            location = loc,
                        )
                    }
                    val moved = op.actedLocations.filter { it !in failed }
                    record(moved.toSet(), failed)
                    val after = op.updatedUser?.let { u ->
                        _state.value.capabilities?.formats?.money(u.balance?.amount ?: u.balance?.total)
                    } ?: balance
                    /*
                     * Remember the machine only when the server accepted a release. A
                     * refused release is not a visit, and recording one would put a printer the
                     * student never successfully used at the top of their list.
                     */
                    val account = _state.value.user?.accountKey ?: graph.prefs.lastAccount
                    if (moved.isNotEmpty() && account != null) {
                        graph.prefs.noteDeviceUsed(account, device.location)
                    }
                    _state.update {
                        it.copy(
                            user = op.updatedUser ?: it.user,
                            // What was refused stays selected, so fixing it does not start with finding it.
                            selection = it.selection.intersect(failed),
                            recentDevices = account?.let { a -> graph.prefs.recentDevicesFor(a) } ?: it.recentDevices,
                            outcome = ReleaseOutcome(
                                printer = printer,
                                fundingIntent = intent,
                                requested = jobs.size,
                                released = moved,
                                releasedNames = names,
                                refused = refused,
                                balanceBefore = balance,
                                balanceAfter = after,
                            ),
                            notice = when {
                                moved.isEmpty() -> null
                                refused.isEmpty() -> "Released ${moved.size} job(s) at $printer"
                                else -> "${refused.size} of ${jobs.size} jobs were refused and are still selected."
                            },
                            noticeAction = if (moved.isNotEmpty() && refused.isNotEmpty()) SnackAction.RetryRelease else null,
                        )
                    }
                }
            }
            // Either way: a timeout says nothing about what the server did, only the queue does.
            refresh()
            saveReleaseHistory()
        }
    }

    fun clearOutcome() = _state.update { it.copy(outcome = null) }

    fun toggleJob(location: String) = _state.update {
        it.copy(selection = if (location in it.selection) it.selection - location else it.selection + location)
    }

    fun setSelection(locations: Set<String>) = _state.update { it.copy(selection = locations) }

    fun clearSelection() = _state.update { it.copy(selection = emptySet()) }

    /** Select or deselect every job the queue is currently showing. */
    fun toggleSelectAll(showReleased: Boolean) = _state.update {
        val visible = it.pendingJobs(showReleased).map { j -> j.location }
        val allSelected = visible.isNotEmpty() && visible.all { l -> l in it.selection }
        it.copy(selection = if (allSelected) emptySet() else visible.toSet())
    }

    /** Statement rows for the Account screen. Loaded lazily; the queue does not need them. */
    fun loadTransactions() {
        val target = graph.target ?: return
        if (_state.value.loadingTransactions) return
        scope.launch {
            _state.update { it.copy(loadingTransactions = true, transactionsFailure = null) }
            try {
                when (val result = graph.api.transactions(target, skip = 0, pageSize = 50)) {
                    is ApiResult.Ok -> _state.update { it.copy(transactions = result.value.items) }
                    is ApiResult.Err -> _state.update { it.copy(transactionsFailure = result.failure) }
                }
            } finally {
                _state.update { it.copy(loadingTransactions = false) }
            }
        }
    }

    /**
     * Apply only the edited, supported fields to each job, then verify the stored settings.
     * A document can forbid colour changes while still accepting sides and copies.
     *
     * False when nothing was sent, so a dialog can stay open; a notice says why.
     */
    fun applyFinishing(requestedJobs: List<PrintJob>, edits: FinishingEdits, onVerified: () -> Unit = {}): Boolean {
        val target = graph.target
        val before = _state.value
        if (target == null || !before.signedIn) {
            notify("Sign in first.")
            return false
        }
        if (before.capabilities?.finishingUpdateAllowed == false) {
            notify("This server does not allow print options to be changed.")
            return false
        }
        val locations = requestedJobs.map { it.location }.toSet()
        val jobs = before.jobs.filter { it.pending && it.location in locations }
        if (jobs.isEmpty() || jobs.size != locations.size) {
            notify("Some of those documents are no longer waiting. Check the queue and try again.")
            return false
        }
        if (edits.pageRange != null) {
            val job = jobs.singleOrNull()
            val total = job?.takeUnless { it.awaitingPageCount }?.stats?.totalPages?.takeIf { it > 0 }
            if (job?.supportedFinishing?.pageRange != true ||
                normalizePageRange(edits.pageRange, total) != edits.pageRange
            ) {
                notify("Choose a valid page range for one supported document.")
                return false
            }
        }
        if (!edits.changesAny(jobs)) {
            notify("Those print options are already set, or cannot be changed for this document.")
            return false
        }
        val deviceLocation = before.selectedDevice?.location
        val costCenterCode = before.costCenter
        val started = launchOp(
            Op.Finishing, "Updating print options",
            onError = { e ->
                gate.wrote()
                publishUnexpected(e)
                refresh()
            },
        ) {
            gate.wrote()
            // Keep per-job writes and bounded verification retries. Unsupported fields are
            // preserved before sending, so they cannot trigger an endless false mismatch.
            val wantedByLocation = jobs.associate { it.location to edits.optionsFor(it) }
            val restrictions = jobs.mapNotNull { job ->
                edits.unsupportedFor(job).takeIf { it.isNotEmpty() }?.let { fields ->
                    "${job.name ?: "Document"}: ${fields.joinToString(" and ")} cannot be changed."
                }
            }
            val refused = mutableMapOf<String, String>() // location -> the server's sentence
            var remaining = jobs.filter { wantedByLocation.getValue(it.location) != FinishingPayload.from(it.finishing) }
            var verifyFailure: PharosFailure? = null
            pass@ for (pass in 0 until 3) {
                if (remaining.isEmpty()) break@pass
                for (job in remaining) {
                    val body = PrintRequests.update(
                        jobs = listOf(job),
                        finishing = wantedByLocation.getValue(job.location),
                        deviceLocation = deviceLocation,
                        costCenterCode = costCenterCode,
                    )
                    when (val result = graph.api.patchJobs(target, body)) {
                        is ApiResult.Err -> {
                            gate.wrote()
                            _state.update { it.copy(failure = result.failure) }
                            refresh() // the change may have landed
                            return@launchOp
                        }

                        is ApiResult.Ok -> if (result.value.failures.isNotEmpty()) {
                            refused[job.location] =
                                result.value.failures.firstNotNullOfOrNull { r ->
                                    cleanSentence(r.strIn("UserMessage", "Message")?.htmlUnescaped())
                                } ?: (job.name ?: job.location)
                        }
                    }
                    delay(350)
                }
                // What actually stuck? A fresh read of the queue, not the PATCH's own echo.
                when (val fresh = graph.api.printJobs(target, skip = 0)) {
                    is ApiResult.Ok -> {
                        val stored = fresh.value.items.associateBy { it.location }.toMutableMap()
                        var page = fresh.value
                        val visited = mutableSetOf<String>()
                        while (remaining.any { it.location !in stored } && page.hasMoreAfter(stored.size)) {
                            val next = page.absoluteNextPage ?: break
                            if (!visited.add(next)) break
                            when (val more = graph.api.nextPage(target, page)) {
                                is ApiResult.Err -> { verifyFailure = more.failure; break }
                                is ApiResult.Ok -> {
                                    page = more.value
                                    val seen = stored.size
                                    stored.putAll(page.items.associateBy { it.location })
                                    if (stored.size == seen) break
                                }
                            }
                        }
                        // Publish the read-back before allowing another edit, keeping loaded
                        // documents and selection beyond the first page intact.
                        val unverified = verifyFailure != null
                        _state.update { state ->
                            state.copy(
                                jobs = state.jobs.map { stored[it.location] ?: it },
                                jobsCount = fresh.value.count,
                                loadedAt = System.currentTimeMillis(),
                                stale = unverified,
                            )
                        }
                        remaining = remaining.filterNot { job -> refused.containsKey(job.location) }
                            .filter { job ->
                                val fin = stored[job.location]?.finishing
                                val wanted = wantedByLocation.getValue(job.location)
                                // Null finishing is "not stored", not "stored as we asked".
                                fin == null ||
                                    fin.mono != wanted.mono ||
                                    fin.duplex != wanted.duplex ||
                                    (fin.copies ?: 1L) != wanted.copies ||
                                    (fin.pagesPerSide ?: 1L) != wanted.pagesPerSide ||
                                    normalizePageRange(fin.pageRange.orEmpty()) != normalizePageRange(wanted.pageRange.orEmpty())
                            }
                        if (unverified) break@pass
                    }

                    is ApiResult.Err -> {
                        verifyFailure = fresh.failure
                        break@pass
                    }
                }
            }
            gate.wrote()
            val unchanged = remaining.size
            val problem = verifyFailure
            _state.update {
                val told = it.copy(
                    notice = (listOf(when {
                        problem != null -> "Changes were sent, but could not be verified. Refresh the queue before releasing."

                        refused.isNotEmpty() ->
                            refused.values.distinct().joinToString(" · ") +
                                " — ${refused.size} of ${jobs.size} job" +
                                "${if (refused.size == 1) "" else "s"} refused."

                        unchanged > 0 ->
                            "$unchanged of ${jobs.size} job${if (unchanged == 1) "" else "s"} would not " +
                                "change — the server kept its own setting. Pull to refresh and check " +
                                "before you release."

                        else -> "Saved the supported settings for ${jobs.size} job${if (jobs.size == 1) "" else "s"}."
                    }) + restrictions).joinToString(" "),
                    noticeAction = null,
                )
                if (problem == null) told
                else told.withFailure(problem) { copy(readFailure = problem) }.copy(stale = true)
            }
            if (problem == null && refused.isEmpty() && remaining.isEmpty()) onVerified()
        }
        return started != null
    }

    /** False when nothing was sent, so a dialog can stay open; a notice says why. */
    fun deleteJobs(jobs: List<PrintJob>): Boolean {
        val target = graph.target
        val before = _state.value
        if (target == null || !before.signedIn) {
            notify("Sign in first.")
            return false
        }
        val locations = jobs.map { it.location }.toSet()
        val pending = before.jobs.filter { it.pending && it.location in locations }
        if (pending.isEmpty()) {
            notify("Those documents are no longer waiting in the queue.")
            return false
        }
        val attemptedAt = System.currentTimeMillis()
        val started = launchOp(
            Op.Delete, "Cancelling print jobs",
            onError = { e ->
                gate.wrote()
                publishUnexpected(e)
                refresh()
            },
        ) {
            gate.wrote()
            val result = graph.api.deleteJobs(target, PrintRequests.delete(pending))
            gate.wrote()
            when (result) {
                is ApiResult.Err -> _state.update { it.copy(failure = result.failure) }
                is ApiResult.Ok -> {
                    val answers = pending.associate { it.location to cancellationVerdict(result.value, it.location, attemptedAt) }
                    val cancelled = answers.filterValues { it.verdict == CancelVerdict.Accepted }.keys
                    val remaining = answers.values.filter { it.verdict != CancelVerdict.Accepted }
                    _state.update {
                        it.copy(
                            selection = it.selection - cancelled,
                            notice = when {
                                pending.size == 1 && remaining.isNotEmpty() -> remaining.single().message
                                remaining.isNotEmpty() -> "Cancellation confirmed for ${cancelled.size} of ${pending.size} jobs. ${remaining.first().message}"
                                cancelled.size == 1 -> "Print job cancelled"
                                else -> "${cancelled.size} print jobs cancelled"
                            },
                            noticeAction = SnackAction.ViewQueue,
                        )
                    }
                }
            }
            refresh() // after an error too: the request may have landed
        }
        return started != null
    }

    /**
     * `POST /printjobs/cost` — the pre-release price the stock app never showed, asked **with the
     * currently selected funding source**. That qualifier is the whole reason this is one function
     * rather than a helper on the dialog: on a department-funded account the same selection
     * estimates at zero, and a price is only worth showing if it was computed against the thing that
     * will actually be charged. `cost` and `PATCH` share a body on this API (see [PrintRequests]),
     * so the preview and the change that follows cannot disagree.
     *
     * A failed call is reported in [CostPreview.failure] and nowhere else.
     */
    fun previewCost(jobs: List<PrintJob>, onResult: (CostPreview) -> Unit): Job? {
        val target = graph.target ?: return null
        if (jobs.isEmpty()) return null
        val funding = _state.value.fundingLabel
        val body = PrintRequests.cost(
            jobs,
            _state.value.selectedDevice?.location,
            _state.value.costCenter,
        )
        return scope.launch {
            val preview = try {
                when (val result = graph.api.cost(target, body)) {
                    is ApiResult.Ok -> {
                        val formats = _state.value.capabilities?.formats
                        val estimate = result.value
                        /*
                         * Prices are read the way the bundle reads them: the costing object is merged
                         * over the job (`var t = e.Costing || e.PrintJob || {}`), and a cost of **-1
                         * means the server would not price this job**, which the bundle treats as a
                         * reason to refuse release. Zero is free and -1 is not zero; conflating them is
                         * how a student discovers a refused release standing at the printer.
                         * docs/FUNDING-MODELS.md §2.9.
                         */
                        val byLocation = jobs.associateBy { it.location }
                        val refusedLocations = estimate.refusals.mapNotNull { it.jobLocation }.toSet()
                        val lines = estimate.lines.mapNotNull { raw ->
                            val location = raw.strIn("Location", "JobLocation")
                            if (location != null && location in refusedLocations) return@mapNotNull null
                            val line = raw.obj("Costing") ?: raw.obj("PrintJob") ?: raw
                            /*
                             * The queue's own title comes before anything derived from the Location. The
                             * fallbacks used to run the other way, so a cost line without a DocumentName
                             * printed the tail of the job Location — a 64-character opaque id — at a
                             * student, next to a price. The id is never a name; if the document cannot be
                             * named, the row says so rather than showing wire detail.
                             */
                            val name = line.strCI("DocumentName") ?: line.strCI("Name")
                                ?: byLocation[location]?.name
                                ?: "Untitled document"
                            val amount = line.dblCI("Cost") ?: line.dblCI("Price") ?: line.dblCI("Amount")
                            val shown = when {
                                amount == null -> "?"
                                amount < 0 -> "unknown"
                                else -> formats?.money(amount) ?: amount.toString()
                            }
                            "$name  ·  $shown"
                        }
                        val total = estimate.total
                        /*
                         * HTTP 200 is not an answer here. This endpoint prices per job and reports each
                         * job's own status inside the array, so a document GMU is still analysing comes
                         * back 200-with-a-405 and has to be shown as "no price yet, because …" — the
                         * server's sentence, not a paraphrase. docs/FUNDING-MODELS.md §2.9,
                         * evidence/probe-cost.json.
                         */
                        val refusal = estimate.refusals.firstOrNull()
                        CostPreview(
                            totalText = when {
                                total == null -> if (refusal != null) "Not available" else "?"
                                total < 0 -> "Unknown"
                                else -> formats?.money(total) ?: total.toString()
                            },
                            fundingLabel = funding,
                            perJob = lines,
                            blocked = !estimate.covers(jobs.map { it.location }.toSet()),
                            reason = refusal?.let {
                                it.message ?: "This server would not price the selection (HTTP ${it.status})."
                            },
                        )
                    }

                    is ApiResult.Err ->
                        CostPreview("Not available", funding, emptyList(), failed = true, failure = result.failure)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CostPreview("Not available", funding, emptyList(), failed = true, failure = PharosFailure.Unknown(e))
            }
            onResult(preview)
        }
    }

    // ------------------------------------------------------------------ sign out

    /**
     * End the session here and on the server. Works with no server configured, and every step is
     * bounded, so it always lands on the sign-in form.
     */
    fun signOut() {
        if (Op.SignOut in _state.value.ops) return
        val target = graph.target
        val watcher = notificationJob
        val receipts = receiptWatcher
        val previous = scope
        scope = newScope()
        val run = RunningOp("Signing out")
        // Before anything is cancelled: what unwinds must already see a signed-out app.
        _state.update {
            it.copy(
                phase = Phase.Working, user = null, auth = null, ops = mapOf(Op.SignOut to run),
                upload = null, uploadPhase = UploadPhase.Idle, uploadCancelling = false, cancellingReleaseId = null,
            )
        }
        stopBackgroundReads()
        previous.coroutineContext.job.cancel()
        authJob = null
        retryAuth = null
        triedWebCookies = null
        uploadCall = null
        unsent = null
        unsentCheck = null
        scope.launch {
            var cleared = false
            try {
                // Await cancellation before clearing state: an old response must not restore an account.
                bounded("stopping earlier work", 5_000) {
                    previous.coroutineContext.job.join()
                    watcher?.join()
                    receipts?.join()
                }
                if (target != null) bounded("server sign-out", 5_000) { graph.api.logout(target) }
                cleared = bounded("clearing the session", 10_000) { graph.forgetSession() }
                if (!cleared) {
                    // One failed step must not keep the steps after it from running.
                    graph.api.credentials = null
                    bounded("clearing the password", 5_000) {
                        withContext(graph.ioDispatcher) { graph.secrets.forgetCredentialOnly() }
                    }
                    bounded("clearing the saved queue", 5_000) { graph.snapshot.clearAsync() }
                    bounded("clearing waiting documents", 5_000) { graph.pendingUploads.clear() }
                }
                // A provider that is missing, updating or silent must not pin the app here.
                bounded("clearing the web session", 3_000) { forgetWebSession() }
            } finally {
                settings = null
                savedJobsPage = null
                printerChosen = false
                _uploadFraction.value = 0f
                _uploadBytes.value = 0L
                val host = target?.displayHost ?: PharosTarget.parse(graph.prefs.host)?.displayHost
                _state.value = AppState(
                    phase = if (host == null) Phase.Connect else Phase.SignedOut,
                    host = host.orEmpty(),
                    apiVersion = graph.prefs.lastApiVersion,
                    notice = if (cleared) "Signed out. This phone's session, cached queue, and release receipts were cleared."
                    else "Signed out, but some saved data could not be cleared. Clear this app's storage in Android settings.",
                )
            }
        }
    }

    /** Run one clean-up step for at most [limitMs]. False if it failed or ran out of time. */
    private suspend fun bounded(what: String, limitMs: Long, step: suspend () -> Unit): Boolean = try {
        withTimeoutOrNull(limitMs) {
            step()
            true
        } ?: false.also { MpLog.warn("session", "$what took too long") }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        MpLog.warn("session", "$what failed", e)
        false
    }

    /**
     * A certificate the user has just approved: remember it and retry whatever failed, with what was
     * typed.
     *
     * The stock app's equivalent was `OnReceivedSslError → handler.Proceed()`, which approved every
     * certificate forever and silently (docs/FINDINGS.md §10 S1). Here the approval is one tap, it
     * names the fingerprint it applies to, and it can be revoked from Diagnostics.
     */
    fun trustPendingCertificate() {
        val failure = _state.value.failure as? PharosFailure.TlsNotTrusted ?: return
        val again = retryAuth
        _state.update { it.copy(failure = null) }
        // Without a real fingerprint no certificate was seen, so there is nothing to approve.
        if (failure.host.isBlank() || !failure.fingerprint.isSha256Fingerprint()) return
        graph.trusts.trust(
            TrustedCertificate(failure.host, failure.fingerprint, failure.subject, System.currentTimeMillis()),
        )
        when {
            _state.value.signedIn -> refresh()
            again == null -> Unit
            again.creds == null -> connect(again.target.savedAddress)
            else -> startSignIn(again.target, again.creds, again.restoring)
        }
    }

    fun dismissFailure() {
        // Turning a certificate down also ends the attempt that was waiting for it.
        if (_state.value.failure is PharosFailure.TlsNotTrusted) retryAuth = null
        _state.update { it.copy(failure = null) }
    }

    /** Also gives up on the files it was about; their kept copies are deleted. */
    fun dismissUploadIssue() {
        if (_state.value.upload != null) return
        unsent?.let { forgetPending(it.sources) }
        unsent = null
        _state.update {
            it.copy(
                uploadNotSent = emptyList(), uploadRetryable = emptyList(), uploadAmbiguous = false,
                uploadFailedFile = null, uploadFailure = null,
            )
        }
    }

    fun dismissNotice(expected: String? = _state.value.notice) = _state.update {
        if (it.notice == expected) it.copy(notice = null, noticeAction = null) else it
    }

    fun notify(message: String) = _state.update { it.copy(notice = message, noticeAction = null) }

    /**
     * Address of the server-hosted Print Center, for the WebView escape hatch.
     *
     * `NoHeaderMode=1` is what the stock app sent to hide the SPA's own chrome inside its WebView,
     * and the cache-buster is required: the SPA caches against a session cookie that changes on
     * every sign-in (docs/FINDINGS.md §8.2). Keeping both means the clone's fallback renders the
     * same page the vendor's does.
     */
    fun printCenterUrl(): String? {
        val target = graph.target ?: return null
        val base = settings?.printCenter?.str("Url") ?: settings?.printCenter?.str("url")
            ?: "/myprintcenter"
        return target.root.resolve(base)?.newBuilder()
            ?.setQueryParameter("NoHeaderMode", "1")
            ?.setQueryParameter("cachebuster", System.nanoTime().toString())?.build()?.toString()
    }

    /**
     * The app's live cookies as strings, ready for `CookieManager.setCookie`.
     *
     * This is the cookie handoff the stock app performed in `GetAuthWebUrl`, done against one jar
     * instead of two stacks. It is what lets the WebView fallback be a *fallback*: the SPA sees the
     * same authenticated session the native screens established, so opening it is not a second
     * sign-in. [adoptWebSession] is the way back.
     */
    fun printCenterCookies(): List<String> {
        val target = graph.target ?: return emptyList()
        return graph.cookieJar.loadForRequest(target.root).map { it.toString() }
    }

    /** Sign the user out of the SPA too, by dropping the jar the WebView was fed from. */
    private suspend fun forgetWebSession() {
        val cookies = android.webkit.CookieManager.getInstance()
        kotlinx.coroutines.suspendCancellableCoroutine<Unit> { continuation ->
            cookies.removeAllCookies {
                cookies.flush()
                if (continuation.isActive) continuation.resumeWith(Result.success(Unit))
            }
        }
        android.webkit.WebStorage.getInstance().deleteAllData()
    }
}

/**
 * Whether one job in the queue is still expected to become priced, and is therefore worth another
 * `GET /printjobs`.
 *
 * Two of the three cases are the server's own words: it said the job is `Processing`
 * ([PrintJob.isProcessing]), or it gave no price and did not say the analysis failed. The third is
 * the window that produced defect 19: a document accepted a second ago, whose `Activity` block has
 * not been written yet, so the row had nothing to say for itself and nothing ever re-read it.
 *
 * The [PrintJob.pending] guard is deliberate. A released job's price is history — it will never
 * change, however often the queue is read — and a released job with no price (GMU does have those)
 * must not hold the background watcher open every time the queue loads. `pending` is derived from
 * `PrintState: "Queued"` because the queue item carries no `Pending` key at all.
 *
 * A job carrying a cost centre GMU rejects stays `-1` forever, so this does return true for it; the
 * budget in [AnalysisPollBudgetMs], not this predicate, is what stops the requests there.
 */
internal fun stillAwaitsCosting(job: PrintJob): Boolean =
    job.pending && (job.isProcessing || (job.costUnknown && !job.analysisFailed))

/** Gap between background looks while a document is still being priced. */
private const val AnalysisPollMs = 4_000L

/**
 * How long to keep looking. GMU's conversion → page counting → costing finished in about six seconds
 * in every live probe, so this is roughly ten times the observed answer: long enough for a scan that
 * came in as images, short enough that the app eventually stops asking a question the server has
 * already answered "no" to. The refresh arrow in the queue's top bar stays the unbounded option.
 */
private const val AnalysisPollBudgetMs = 60_000L

/** The settings document only adds detail, so it never holds up a sign-in longer than this. */
private const val SettingsWaitMs = 10_000L

/** How long to look for a lost upload before offering it as unconfirmed. */
private const val ArrivalLookMs = 15_000L

/** [PharosUser.accountKey] when the server named nobody. */
private const val UnknownAccount = "unknown"
