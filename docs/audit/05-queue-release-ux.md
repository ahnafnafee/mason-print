# 05 — Queue, release and reload UX audit (after sign-in)

Scope: everything after sign-in: queue, selection bar, printer picker (list, scan, typed code),
Confirm, Result, Released jobs, Preview, Account and Add funds. The focus is on how reloads
behave. Read-only audit of `main` (clean tree), 2026-12-30. Line numbers refer to that tree.

Files read: `ui/Router.kt`, `ui/AppRoot.kt`, `ui/QueueScaffold.kt`, `ui/JobsScreen.kt`,
`ui/ReleaseScreen.kt`, `ui/ReleasedJobsScreen.kt`, `ui/PreviewScreen.kt`, `ui/PrinterCodeScanner.kt`,
`ui/UploadQueueStatus.kt`, `ui/AccountScreen.kt`, `ui/AddFundsScreen.kt`, `ui/AuthScreens.kt`
(`FailureSummary`), `core/Session.kt`, `data/model/PharosModels.kt` (`PrintJob`),
`data/net/PharosNotifications.kt`, `data/net/PharosClient.kt:78-81`, `data/prefs/AppPrefs.kt`,
`MainActivity.kt:102-147`, `AndroidManifest.xml:35-37`.

Related: `docs/audit/02-session-state.md` covers the state machine: try/finally (S-01), the stuck
`releasing` flag (S-02) and refresh dropping (S-03). This document covers what the **user** sees.
Its patches are written so they compose with 02's `launchOp` helpers. If 02 lands first, wrap the
bodies below in `launchOp` and do not use the raw `scope.launch`.

---

## 0. Summary

The app's architecture is sound: one `StateFlow`, cache-first rendering, and honest server wording.
The poor flow comes from four mechanisms, and each one multiplies the others:

1. **A single global `busy: String?` gates every action**, and background reads set it too. These
   reads are the foreground refresh, the long-poll reconnect, the printer-list load and the refresh
   after a release. While any of them runs, *Choose printer*, *Review and release*, *Release*,
   *Change printer*, *Cancel job*, *Print options*, *Look up this code* and *Try to cancel* are all
   disabled or silently ignored.
2. **Every foreground starts a full reload.** `repeatOnLifecycle(STARTED)` restarts the long-poll
   watcher, and its first act after connecting is `onChanged()` → `refresh()`. That refresh is 2-3
   serial requests with 30 s timeouts, and it holds `busy` the whole time. If you switch apps to
   find a file, the queue locks again when you come back.
3. **The Confirm screen re-prices on every queue read.** Its effect is keyed on `List<PrintJob>`.
   `PrintJob` equality includes `SubmissionTimeDelta`, which the server re-stamps on every
   response. Each background read therefore clears the price, shows "Checking the price…", disables
   Release and sends `POST /printjobs/cost` again. The analysis watcher repeats this every 4 s for up
   to 60 s.
4. **Failures never leave.** A successful refresh copies `failure = it.failure`, and the queue's
   failure card has no Dismiss. Preview and cost errors write to the same global slot, so they
   appear later on the queue, the printer list and Confirm.

On top of these: a release that times out never re-reads the queue, so jobs that *were* released
still look pending and can be released (and charged) again. Pull-to-refresh spins on its own.
Scroll position, the search query and tabs are lost on every navigation. The printer list reloads
two 200-row pages on every visit to the picker, including the return from the filter screen.

Verdict: **needs_changes**. Ten findings are P0/P1 and have patches below.

---

## 1. Findings index

| ID | Sev | Title | Primary evidence |
|---|---|---|---|
| QR-01 | P0 | Background reads hold the global `busy` and disable primary actions | `Session.kt:677,682,1012,1015,1088,1090`; `QueueScaffold.kt:562`; `ReleaseScreen.kt:857,960,1046`; `ReleasedJobsScreen.kt:51` |
| QR-02 | P0 | Confirm re-prices and disables Release on every queue read (`SubmissionTimeDelta`) | `ReleaseScreen.kt:851-866,1045-1046`; `PharosModels.kt:356,410,485`; `Session.kt:770-781,800-818` |
| QR-03 | P0 | A release timeout never refreshes the queue, so a double release is possible | `Session.kt:1240-1262`; `ReleaseScreen.kt:1192,1245` |
| QR-04 | P1 | Refresh storm: every foreground and every reconnect does a full reload; refresh is not coalesced | `AppRoot.kt:76-80`; `PharosNotifications.kt:62-63,70`; `Session.kt:300-303,675-736` |
| QR-05 | P1 | Stale failure cards never clear and leak across screens | `Session.kt:777,1076,1602`; `JobsScreen.kt:265`; `ReleaseScreen.kt:336,1025`; `AuthScreens.kt:490-516` |
| QR-06 | P1 | The stale card misstates the cause ("No connection") and claims release is blocked when it is not | `JobsScreen.kt:242-263`; `Session.kt:712` |
| QR-07 | P1 | Pull-to-refresh indicator is tied to any `busy`, so it spins unprompted and snaps back on rejected pulls | `QueueScaffold.kt:205,346-348`; `AccountScreen.kt:170-172` |
| QR-08 | P1 | Navigation loses scroll position, search query, tabs and filters (no `SaveableStateHolder`) | `AppRoot.kt:161-241`; `JobsScreen.kt:162,218`; `ReleaseScreen.kt:218-222`; `AccountScreen.kt:128-129` |
| QR-09 | P1 | Printer list reloaded on every picker visit with no TTL; gated by `busy`; shows another operation's label | `ReleaseScreen.kt:228-230,471-481`; `Session.kt:1011-1051` |
| QR-10 | P2 | `uploadFraction` in `AppState` recomposes the whole tree on every 256 KB tick | `Session.kt:98,954`; `UploadQueueStatus.kt:39-45`; `MainActivity.kt:111` |
| QR-11 | P1 | Buttons that silently do nothing (table of 14) | §3 |
| QR-12 | P2 | Queue flashes blank or shifts while refreshing (empty state hidden, busy strip pops in) | `JobsScreen.kt:233-235,308` |
| QR-13 | P2 | Selection keeps released jobs, which disables Release with no reason; a partial refusal clears the selection | `Session.kt:773,1293`; `QueueScaffold.kt:562` |
| QR-14 | P2 | Navigation and back issues (Confirm Back skips the picker, Preview is a dead end, Router not saveable, dead `RetryRelease`) | `Router.kt:122-128`; `PreviewScreen.kt:104-184`; `MainActivity.kt:112`; `AppRoot.kt:110-111` |
| QR-15 | P2 | Accessibility: no live regions, no reason on disabled buttons, short snackbars for critical text, "—" read as "dash" | `JobsScreen.kt:398-415,903-923`; `ReleaseScreen.kt:1056-1103`; `AppRoot.kt:103` |
| QR-16 | P2 | A failed first load keeps "Refreshing" for another 30 s while the balance read runs | `Session.kt:696-711` |
| QR-17 | P3 | "read N ago" and "cached N ago" never tick on their own | `JobsScreen.kt:252,683` |
| QR-18 | P2 | Last-used printer is not preselected, so every session starts with "Choose printer" | `Session.kt:66,639-662`; `QueueScaffold.kt:570` |

---

## 2. Findings in detail

### QR-01 (P0): Background reads hold the global `busy` and disable primary actions

**What the user experiences.** You open the app, or come back to it after picking a file in
another app. The queue is on screen and you tap a job. The bottom bar's **Choose printer** button
is greyed out (`QueueScaffold.kt:562`) and the pull indicator is spinning, and you do not know why.
On a slow campus network this lasts up to 60-90 s (two or three serial requests, each with a 30 s
call timeout). The same happens on Confirm, where **Release** stays disabled
(`ReleaseScreen.kt:1046`). It also happens on Released jobs: right after a release, when the
student is racing the printer to cancel, **Try to cancel** is disabled
(`ReleasedJobsScreen.kt:51`), because `releaseSelected` itself calls `refresh()` on success
(`Session.kt:1312`) and that refresh holds `busy`.

**Cause.**
- `refresh()` sets `busy = "Refreshing"` (`Session.kt:682`) and refuses if `busy != null` (`:677`).
- `loadDevices()` sets `busy = "Finding printers"` (`:1015`) and refuses if busy (`:1012`). It runs
  every time the picker opens (`ReleaseScreen.kt:228-230`).
- `resolveDeviceToken()` sets `busy = "Reading printer code"` (`:1090`) and refuses if busy (`:1088`).
- `loadMoreJobs()` sets `busy = "Loading more jobs"` (`:827`).
- Every primary control checks `state.busy == null`: `QueueScaffold.kt:500,562`,
  `JobsScreen.kt:348,361`, `ReleaseScreen.kt:857,960,1046` and `ReleasedJobsScreen.kt:51`. So does
  `MainActivity.kt:114`, which delays handling of shared documents and QR deep links.
- The watchers also spin on `busy`: `Session.kt:302` (notifications), `:340` (receipts) and `:810`
  (analysis).

A read can never invalidate a write in this API: release, cost, PATCH and DELETE all take job
locations, and the server is the authority. So reads have no reason to gate writes at all.

**Fix.** Split `busy` by kind. Reads get their own flags that gate nothing. `busy` stays only for
writes (release, finishing, delete, cancel, upload, sign-in/out). Add one computed `mutating`
property that every write button checks.

```kotlin
// core/Session.kt — AppState: add these fields (keep existing ones unless noted)
data class AppState(
    // ... existing fields up to `savedCostCenters` unchanged ...

    /**
     * A write is in flight (release, finishing, delete, cancel, upload, sign-in/out), with the words
     * to show for it. Reads NEVER set this: see [refreshing], [loadingDevices], [resolvingCode],
     * [loadingMoreJobs].
     */
    val busy: String? = null,
    val updatingFinishing: Boolean = false,
    val releasing: Boolean = false,
    val codeResolved: Boolean = false,
    val upload: UploadProgress? = null,
    // REMOVED: val uploadFraction: Float = 0f   (see QR-10; now Session.uploadFraction)

    /** A queue + balance read is in flight. Drives a thin progress bar; gates nothing. */
    val refreshing: Boolean = false,
    /** The printer list is being re-read. Gates nothing; the cached list stays usable. */
    val loadingDevices: Boolean = false,
    /** When [devices] last came from the server, epoch ms. 0 = never (cache of unknown age). */
    val devicesLoadedAt: Long = 0L,
    /** Why the last printer-list read failed. Shown only on the printer screen. */
    val devicesFailure: PharosFailure? = null,
    /** A `GET /devices/{id}` lookup for a typed or scanned code is in flight. */
    val resolvingCode: Boolean = false,
    /** Why the last code lookup failed. Shown only beside the code entry. */
    val codeFailure: PharosFailure? = null,
    /** "Load more" is fetching the next queue page. */
    val loadingMoreJobs: Boolean = false,
    /**
     * Why the last queue/balance *read* failed. Separate from [failure] (action failures and the
     * certificate prompt) so that the next successful read can clear it without erasing a refusal
     * the user still needs to see.
     */
    val readFailure: PharosFailure? = null,
    /** The balance could not be confirmed on the last read, even if the queue could. */
    val balanceStale: Boolean = false,

    // ... remaining existing fields (uploadFiles … cancellingReleaseId) unchanged ...
) {
    // ... existing members unchanged ...

    /** True while a write is in flight. The only condition that disables another write. */
    val mutating: Boolean
        get() = busy != null || releasing || updatingFinishing || upload != null || cancellingReleaseId != null
}
```

```kotlin
// core/Session.kt — a single, explained refusal for writes (replaces silent `if (busy != null) return`)

    /**
     * The one place a write is refused, and it always says why. Reads never pass through here: a
     * refresh, a printer-list load or a code lookup cannot block a release.
     */
    private fun gate(what: String): Boolean {
        val s = _state.value
        val reason = when {
            !s.signedIn -> "Sign in first."
            s.releasing -> "A release is still in progress. $what will be available when it finishes."
            s.upload != null -> "An upload is in progress. $what will be available when it finishes."
            s.updatingFinishing -> "Print options are still being saved. $what will be available when that finishes."
            s.cancellingReleaseId != null -> "A cancellation request is still in progress."
            s.busy != null -> "${s.busy}. $what will be available when that finishes."
            else -> null
        } ?: return true
        _state.update { it.copy(notice = reason, noticeAction = null) }
        return false
    }
```

```kotlin
// core/Session.kt — resolveDeviceToken: no longer touches busy; never blocked by a refresh
    fun resolveDeviceToken(token: String) {
        val target = graph.target ?: return
        val s = _state.value
        if (!s.signedIn) {
            notify("Sign in first.")
            return
        }
        if (s.resolvingCode) return // the button shows progress; a second tap is a duplicate, not a request
        scope.launch {
            _state.update { it.copy(resolvingCode = true, codeResolved = false, codeFailure = null) }
            try {
                when (val result = graph.api.deviceById(target, token)) {
                    is ApiResult.Ok -> _state.update { it.copy(selectedDevice = result.value, codeResolved = true) }
                    is ApiResult.Err -> _state.update { it.copy(codeFailure = result.failure) }
                }
            } finally {
                _state.update { it.copy(resolvingCode = false) }
            }
        }
    }
```

```kotlin
// core/Session.kt — loadMoreJobs: own flag, no busy
    fun loadMoreJobs() {
        val target = graph.target ?: return
        val s = _state.value
        if (s.loadingMoreJobs || s.nextJobsPage == null) return
        val page = savedJobsPage?.takeIf { it.hasMoreAfter(s.jobs.size) } ?: return
        scope.launch {
            _state.update { it.copy(loadingMoreJobs = true) }
            try {
                when (val more = graph.api.nextPage(target, page)) {
                    is ApiResult.Ok -> {
                        savedJobsPage = more.value
                        _state.update {
                            val merged = (it.jobs + more.value.items).distinctBy { j -> j.location }
                            it.copy(
                                jobs = merged,
                                nextJobsPage = if (merged.size > it.jobs.size && more.value.hasMoreAfter(merged.size)) more.value else null,
                                jobsCount = more.value.count ?: it.jobsCount,
                                readFailure = null,
                            )
                        }
                    }
                    is ApiResult.Err -> _state.update { it.copy(readFailure = more.failure) }
                }
            } finally {
                _state.update { it.copy(loadingMoreJobs = false) }
            }
        }
    }
```

```kotlin
// core/Session.kt — watcher waits: wait on writes only
// line 302 (watchQueueChanges) — replaced entirely in QR-04
// line 340 (pollReleaseHistory):
                while (_state.value.releasing) delay(250)
```

```kotlin
// core/Session.kt — releaseSelected head (replaces lines 1214-1218)
    fun releaseSelected(jobs: List<PrintJob>) {
        val target = graph.target ?: return
        val device = _state.value.selectedDevice
        val costCenter = _state.value.costCenter
        if (jobs.isEmpty()) return
        if (device == null) {
            notify("Choose a printer first.")
            return
        }
        if (jobs.any { !it.pending }) {
            notify("A selected document has already been released. Refresh the queue and select again.")
            return
        }
        if (!gate("Release")) return
        queueEpoch++ // see QR-04: a read that started before this write is discarded
        // ... rest unchanged until the Err branch (patched in QR-03) ...
```

```kotlin
// core/Session.kt — attemptReleaseCancellation gate (replaces lines 396-397)
        if (!canAttemptCancellation(before.releaseHistory, receipt)) return
        if (!gate("Cancellation")) return
        queueEpoch++
```

```kotlin
// core/Session.kt — applyFinishing gate (replaces lines 1360-1361)
        if (before.capabilities?.finishingUpdateAllowed == false) {
            notify("This server does not allow print options to be changed.")
            return false
        }
        if (!gate("Changing print options")) return false
        // (after computing `jobs`, before launching:)
        queueEpoch++
```

```kotlin
// core/Session.kt — deleteJobs: returns whether the request was accepted, so the dialog closes only then
    fun deleteJobs(jobs: List<PrintJob>): Boolean {
        val target = graph.target ?: return false
        if (!gate("Cancelling jobs")) return false
        val before = _state.value
        val locations = jobs.map { it.location }.toSet()
        val pending = before.jobs.filter { it.pending && it.location in locations }
        if (pending.isEmpty()) {
            notify("Those documents are no longer waiting in the queue.")
            return false
        }
        val attemptedAt = System.currentTimeMillis()
        queueEpoch++
        _state.update { it.copy(busy = "Cancelling print jobs") }
        scope.launch {
            try {
                when (val result = graph.api.deleteJobs(target, PrintRequests.delete(pending))) {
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
            } finally {
                _state.update { if (it.busy == "Cancelling print jobs") it.copy(busy = null) else it }
            }
            refresh() // also after an error: the DELETE may have landed
        }
        return true
    }
```

```kotlin
// ui/JobsScreen.kt:345-347 — close the dialog only when the request was accepted
                TextButton(onClick = {
                    if (session.deleteJobs(jobsToCancel)) jobsToCancel = emptyList()
                }, enabled = !state.mutating) {
```

```kotlin
// ui/JobsScreen.kt:361 and QueueScaffold.kt:500 — write gates read `mutating`
            enabled = !state.mutating,
```

```kotlin
// ui/QueueScaffold.kt:560-573 — the primary button: never disabled by a read
                Button(
                    onClick = selection.onRelease,
                    enabled = !state.mutating && chosen.isNotEmpty() && chosen.all { it.pending },
                    modifier = Modifier.fillMaxWidth().semantics {
                        if (state.mutating) stateDescription = "Unavailable: ${state.busy ?: "another action is in progress"}"
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = currentMasonColors.barPill,
                        contentColor = currentMasonColors.onBarPill,
                    ),
                ) {
                    Text(
                        when {
                            state.selectedDevice == null -> "Choose printer"
                            else -> "Review and release"
                        },
                        textAlign = TextAlign.Center,
                    )
                }
```
(add `import androidx.compose.ui.semantics.stateDescription`)

```kotlin
// ui/ReleasedJobsScreen.kt:51 — cancelling is time-critical; only another write may block it
    val cancellationAvailable = state.signedIn && !state.mutating
```

```kotlin
// MainActivity.kt:113-114 — shares and QR links are handled as soon as no *write* is running
                LaunchedEffect(state.phase, state.mutating, sharedUris, pendingCode, preparingShare) {
                    if (state.signedIn && !state.mutating && !preparingShare) {
```

`ReleaseScreen.kt:857`, `:960` and `:1046` are covered in the QR-02 patch.

---

### QR-02 (P0): Confirm re-prices and disables Release on every queue read

**What the user experiences.** The student stands at the printer on Confirm. The price shows and
**Release job** turns on. A few seconds later the bar changes back to "Checking the price…" and the
button goes grey, then returns. This repeats every 4 s while any job in the queue is still awaiting
costing (for example a document GMU could not price, which stays `-1`). It also happens on every
long-poll event, every foreground and every release-history poll. A tap that lands in the grey
window does nothing.

**Cause.**
- `val chosen = state.chosen` (`ReleaseScreen.kt:851`) is `jobs.filter { location in selection }`.
- The preview is `remember(chosen, device, state.costCenter)` (`:858`). The effect is
  `LaunchedEffect(chosen, device, state.costCenter, …)` (`:860`), whose first line is
  `preview = null` (`:861`).
- `PrintJob` is a `data class` (`PharosModels.kt:356`) that includes `submissionAgeSeconds`
  (`:410`), read from `SubmissionTimeDelta` (`:485`). That is "seconds since submitted", so it is
  different on **every** response.
- Each queue read builds new `PrintJob`s (`Session.kt:772`). `chosen` is then structurally unequal,
  so the effect restarts. `canRelease` needs `preview != null` (`ReleaseScreen.kt:1045-1046`).
- The analysis watcher re-reads every 4 s for up to 60 s (`Session.kt:800-818`, `:1736`, `:1744`).
- `previewCost` also writes transport errors into the global `failure` (`Session.kt:1602`). From
  there they show on Confirm (`ReleaseScreen.kt:1025`) and later on the queue.

**Fix.** Key the price only on what the price depends on: job location, finishing, the job's own
cost (so a job that gets priced triggers a re-check), device location and cost centre. Keep the
current preview while the key is unchanged. Do not null it on every effect restart. Make
`previewCost` return its failure in the result.

```kotlin
// core/Session.kt — CostPreview gains the transport failure (no more global write)
data class CostPreview(
    val totalText: String,
    val fundingLabel: String,
    val perJob: List<String> = emptyList(),
    val failed: Boolean = false,
    val blocked: Boolean = false,
    val reason: String? = null,
    /** Set when the cost call itself failed (no answer). Rendered beside the price, not globally. */
    val failure: PharosFailure? = null,
)

// core/Session.kt — previewCost Err branch (replaces lines 1599-1604)
                is ApiResult.Err -> {
                    onResult(CostPreview("Not available", funding, emptyList(), failed = true, failure = result.failure))
                }
```

```kotlin
// core/Session.kt — defence in depth: reuse unchanged PrintJob instances across reads so every
// `remember`/`LaunchedEffect` keyed on jobs stays still, and job cards can skip recomposition.
private fun PrintJob.sameContentAs(other: PrintJob): Boolean =
    copy(submissionAgeSeconds = null) == other.copy(submissionAgeSeconds = null)

private fun reuseUnchanged(old: List<PrintJob>, fresh: List<PrintJob>): List<PrintJob> {
    val byLocation = old.associateBy { it.location }
    return fresh.map { new -> byLocation[new.location]?.takeIf { it.sameContentAs(new) } ?: new }
}
```
(`applyJobsPage` in QR-04 uses `reuseUnchanged`. The "sent N ago" line in `timingLine` should
then be computed as `submissionAgeSeconds + (now - loadedAt)/1000`, so it stays correct while
the instance is reused.)

```kotlin
// ui/ReleaseScreen.kt — new private keys (top level, near ReleaseHandoff)
/** What a price depends on. `PrintJob` itself is not a key: its equality includes SubmissionTimeDelta. */
private data class PricedJob(
    val location: String,
    val finishing: dev.ahnafnafee.masonprint.data.model.FinishingOptions?,
    val cost: Double?,
    val processing: Boolean,
)

private data class PriceKey(val jobs: List<PricedJob>, val device: String?, val costCenter: String?)
```

```kotlin
// ui/ReleaseScreen.kt — ConfirmRelease head (replaces lines 840-866)
@Composable
fun ConfirmRelease(
    state: AppState,
    session: Session,
    router: Router,
    snackbar: SnackbarHostState,
) {
    LaunchedEffect(state.outcome) {
        if (state.outcome != null) router.replaceTop(Route.Result)
    }

    val chosen = state.chosen
    val device = state.selectedDevice
    val canReview = chosen.isNotEmpty() && chosen.all { it.pending } && device != null
    val locations = remember(chosen) { chosen.map { it.location } }
    var printOptions by remember(locations) { mutableStateOf(FinishingEdits()) }
    val hasDraftOptions = printOptions != FinishingEdits()
    val canEditOptions = state.capabilities?.finishingUpdateAllowed != false
    val optionsEnabled = !state.mutating

    val priceKey = remember(chosen, device?.location, state.costCenter) {
        PriceKey(
            jobs = chosen.map { PricedJob(it.location, it.finishing, it.cost, it.isProcessing) },
            device = device?.location,
            costCenter = state.costCenter,
        )
    }
    // Survives every queue read that does not change the key; reset only when the answer could differ.
    var preview by remember(priceKey) { mutableStateOf<CostPreview?>(null) }
    var retryPrice by remember { mutableStateOf(0) }
    LaunchedEffect(priceKey, state.updatingFinishing, retryPrice) {
        if (retryPrice > 0) preview = null // an explicit "Check again" shows that it is checking
        if (canReview && !state.updatingFinishing) {
            val request = session.previewCost(chosen) { preview = it }
            try { request?.join() } finally { request?.cancel() }
        }
    }

    // A release sent with no answer, for any of these documents, in the last 15 minutes (QR-03).
    val unconfirmed = remember(state.releaseHistory, locations) {
        val now = System.currentTimeMillis()
        state.releaseHistory.filter {
            it.jobLocation in locations && !it.accepted && it.charge == null && now - it.requestedAt < 15 * 60_000L
        }
    }
    var releaseAgainConfirmed by remember(locations) { mutableStateOf(false) }
```

```kotlin
// ui/ReleaseScreen.kt — ConfirmRelease bottom bar wiring (replaces lines 871-886)
        bottomBar = {
            if (canReview) ReleaseReviewBar(
                state = state,
                preview = preview,
                hasDraftOptions = hasDraftOptions,
                canApplyOptions = canEditOptions && optionsEnabled && printOptions.changesAny(chosen),
                needsReleaseAgainConfirm = unconfirmed.isNotEmpty() && !releaseAgainConfirmed,
                onApplyOptions = {
                    if (session.applyFinishing(chosen, printOptions, onVerified = { printOptions = FinishingEdits() })) {
                        preview = null
                    }
                },
                onDiscardOptions = { printOptions = FinishingEdits() },
                onRetryPrice = { retryPrice++ },
                onRelease = {
                    if (unconfirmed.isNotEmpty() && !releaseAgainConfirmed) releaseAgainConfirmed = true
                    else session.releaseSelected(chosen)
                },
            )
        },
```

```kotlin
// ui/ReleaseScreen.kt — Confirm body: "Change printer" gate (line 960) and failure slot (line 1025)
                        TextButton(
                            onClick = { router.push(Route.Release) },
                            enabled = !hasDraftOptions && !state.mutating,
                        ) { Text("Change printer") }
// ...
            if (unconfirmed.isNotEmpty()) {
                NoteCard(
                    title = "A release of ${if (unconfirmed.size == 1) "this document" else "these documents"} got no answer",
                    body = "Sent to ${unconfirmed.first().printerName} at " +
                        java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT)
                            .format(java.util.Date(unconfirmed.first().requestedAt)) +
                        ". It may already be printing. Check that printer and Released jobs before releasing again.",
                    icon = Icons.Filled.Warning,
                    tone = MasonTone.Warn,
                )
            }
            // Only this screen's own failure: the price call. Global failures belong to the screens that caused them.
            preview?.failure?.let { failure ->
                NoteCard(
                    title = "Could not check the price",
                    body = failure.headline() + (failure.detailLine()?.let { " · $it" } ?: ""),
                    icon = Icons.Filled.Error,
                    tone = MasonTone.Error,
                    action = { TextButton(onClick = { retryPrice++ }) { Text("Check again") } },
                )
            }
            if (!hasDraftOptions && preview?.failure == null && (preview?.failed == true || preview?.blocked == true)) {
                preview?.reason?.let { NoteCard(title = "Price unavailable", body = it, tone = MasonTone.Warn) }
            }
```

```kotlin
// ui/ReleaseScreen.kt — ReleaseReviewBar (replaces lines 1033-1106)
@Composable
private fun ReleaseReviewBar(
    state: AppState,
    preview: CostPreview?,
    hasDraftOptions: Boolean,
    canApplyOptions: Boolean,
    needsReleaseAgainConfirm: Boolean,
    onApplyOptions: () -> Unit,
    onDiscardOptions: () -> Unit,
    onRetryPrice: () -> Unit,
    onRelease: () -> Unit,
) {
    val count = state.chosen.size
    val priceAvailable = preview != null && !preview.failed && !preview.blocked
    val canRelease = !state.mutating && priceAvailable
    val disabledReason = when {
        state.releasing -> "Releasing"
        state.mutating -> state.busy ?: "Another action is in progress"
        preview == null -> "Checking the price"
        !priceAvailable -> "Price unavailable"
        else -> null
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 6.dp,
    ) {
        Column(
            Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when {
                state.updatingFinishing -> {
                    Text(
                        "Applying print options…",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    return@Column
                }
                hasDraftOptions -> {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(onClick = onApplyOptions, enabled = canApplyOptions) { Text("Apply print options") }
                        TextButton(onClick = onDiscardOptions) { Text("Discard changes") }
                    }
                    return@Column
                }
                preview == null -> Text(
                    "Checking the price…",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                priceAvailable -> Row(
                    Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Estimated total", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Text(preview.totalText, style = MaterialTheme.typography.titleMedium)
                }
                else -> FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        preview.failure?.let { "Price unavailable: ${it.headline()}" } ?: "Price unavailable",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TextButton(onClick = onRetryPrice) { Text("Check again") }
                }
            }
            Button(
                onClick = onRelease,
                enabled = canRelease,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .semantics { disabledReason?.let { if (!canRelease) stateDescription = it } },
            ) {
                Text(
                    when {
                        state.releasing -> "Releasing…"
                        needsReleaseAgainConfirm -> "I checked. Release again"
                        count == 1 -> "Release job"
                        else -> "Release $count jobs"
                    },
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
```
(add imports: `androidx.compose.ui.semantics.LiveRegionMode`, `androidx.compose.ui.semantics.liveRegion`,
`androidx.compose.ui.semantics.stateDescription`)

`ui/JobsScreen.kt:185,373`: the queue's EstimateDialog should render `preview.failure?.headline()`
in the same way, because the global slot no longer receives it.

---

### QR-03 (P0): A release timeout never refreshes the queue, so a double release is possible

**What the user experiences.** You tap Release. The network stalls and the call times out
(30 s), but the server *did* release the job and it is printing. The Result screen says "No
answer from the server. Check released jobs and your balance before trying again." You tap
**Back to the queue**. The job is still listed as waiting, still selected and still releasable,
because nothing re-read the queue. You tap Release again and pay twice. The receipt recorded at
`Session.kt:1236` exists, but nothing on Confirm consults it.

**Cause.** In the `ApiResult.Err` branch (`Session.kt:1240-1262`) the code records the receipt and
sets `outcome`, but it never calls `refresh()`. The success branch does (`:1312`). The selection is
kept (no `selection = emptySet()`), so the queue offers the same jobs again. The Result screen
gives the advice in words (`ReleaseScreen.kt:1192,1245`) but has no data to support it.

**Fix.** (a) Refresh straight away after a transport failure. (b) After that refresh, show per
job whether the document is still waiting. (c) Confirm warns, and asks for a second tap, when a
receipt for the same document has no answer (patched in QR-02). (d) The selection keeps only jobs
that are still pending (QR-13), so a released job drops out of it by itself.

```kotlin
// core/Session.kt — RefusedJob keeps the location so the Result screen can look the job up again
data class RefusedJob(val name: String, val reason: String?, val status: Int?, val location: String? = null)
```

```kotlin
// core/Session.kt — releaseSelected, Err branch (replaces lines 1240-1262)
                is ApiResult.Err -> {
                    record(emptySet())
                    val failure = result.failure
                    queueEpoch++
                    _state.update {
                        it.copy(
                            busy = null,
                            releasing = false,
                            outcome = ReleaseOutcome(
                                printer = printer,
                                fundingIntent = intent,
                                requested = jobs.size,
                                released = emptyList(),
                                refused = jobs.map { j -> RefusedJob(names[j.location] ?: "Untitled document", null, null, j.location) },
                                balanceBefore = before,
                                balanceAfter = before,
                                transport = failure,
                            ),
                        )
                    }
                    /*
                     * The release may have landed: a timeout says nothing about the server's side.
                     * Re-read the queue now, so a job the server already released stops looking
                     * pending (applyJobsPage drops it from the selection), and the Result screen can
                     * say which documents are still waiting. The receipt poll matches any charge.
                     */
                    refresh()
                }
```

```kotlin
// ui/ReleaseScreen.kt — ReleaseResult refused rows (replaces lines 1234-1249)
            outcome.refused.forEach { rj ->
                val reason = transport?.headline() ?: rj.reason
                val nowInQueue = rj.location?.let { loc -> state.jobs.firstOrNull { it.location == loc } }
                ResultRow(
                    icon = Icons.Filled.Error,
                    tone = MasonTone.Error,
                    name = rj.name,
                    amount = null,
                    chip = if (transport != null) "Unconfirmed" else "Refused",
                    line = when {
                        transport == null && reason != null -> "Refused. The server said: “$reason”"
                        transport == null -> "Refused. The server gave no reason for this job. Ask the service desk."
                        state.refreshing -> "No release acknowledgement. Checking your queue…"
                        nowInQueue == null || !nowInQueue.pending ->
                            "No longer waiting in your queue, so the release probably went through. Check the printer before trying again."
                        else -> "Still waiting in your queue. The release did not take, so you can try again."
                    },
                )
            }
```

---

### QR-04 (P1): Refresh storm, with no coalescing and no ordering

**What the user experiences.** "Reload behaves badly." Concretely:
- Every time the app returns to the foreground (from the file picker, the camera permission
  settings, a notification or an app switch), the queue reloads. The pull spinner drops in, the busy
  strip appears and the actions lock (QR-01).
- If a refresh is already running when you pull, tap the refresh icon, upload or release, the new
  refresh is **dropped** (`Session.kt:677`). The queue can then show pre-release data with no
  further reload.
- A refresh that started *before* a release can land *after* it and repaint the released job as
  pending.

**Cause.**
- `AppRoot.kt:76-80`: `repeatOnLifecycle(STARTED) { session.watchQueueChanges() }` reconnects on
  every start.
- `PharosNotifications.kt:62-63`: after every (re)connect, `onChanged()` runs unconditionally. The
  long poll also returns when `D`/`T` is `1` (`:70`), which reconnects and refreshes again.
- `Session.kt:300-303`: the callback busy-waits on `busy`, then calls `refresh()`.
- `refresh()` reads the user and the jobs **serially** (`:684-704`) and has no handle, queue or
  epoch.

**Fix.** Use one refresh `Job`. A request that arrives while it runs sets `refreshAgain`, so it is
coalesced and never dropped. A queue epoch is bumped by every write, and a read that started before
a write is discarded and re-run. The jobs and user reads run in parallel. Reconnects are
rate-limited, while real queue events still refresh.

```kotlin
// core/Session.kt — fields
    private var refreshJob: Job? = null
    @Volatile private var refreshAgain = false
    /** Bumped by every write that changes the queue. A read that began before it is stale on arrival. */
    private var queueEpoch = 0L
```

```kotlin
// core/Session.kt — refresh (replaces lines 675-736)
    /**
     * Refresh the balance and the queue. Never refused because something else is running: a call
     * while a refresh is in flight schedules exactly one more pass after it. Returns whether a
     * refresh is now running or scheduled, so a pull indicator can be honest about it.
     */
    fun refresh(jobsFirst: Boolean = false): Boolean {
        val target = graph.target ?: return false
        if (!_state.value.signedIn) return false
        if (refreshJob?.isActive == true) {
            refreshAgain = true
            return true
        }
        analysisWatcher?.cancel()
        refreshJob = scope.launch {
            _state.update { it.copy(refreshing = true) }
            try {
                do {
                    refreshAgain = false
                    readQueueAndUser(target)
                } while (refreshAgain && isActive && graph.target === target && _state.value.signedIn)
            } finally {
                _state.update { it.copy(refreshing = false) }
            }
        }
        return true
    }

    /**
     * For triggers nobody asked for: a notification channel that just (re)connected. Rate-limited,
     * because a reconnect is not news, and skipped during an upload, which refreshes when it ends.
     */
    fun refreshQuietly(minGapMs: Long = 30_000L) {
        val s = _state.value
        if (!s.signedIn || s.upload != null) return
        if (!s.stale && System.currentTimeMillis() - s.loadedAt < minGapMs) return
        refresh()
    }

    private suspend fun readQueueAndUser(target: PharosTarget) = kotlinx.coroutines.coroutineScope {
        val epoch = queueEpoch
        // An offline cold start has no user route yet; restore it before asking for jobs.
        val restoredUser = if (target.userUri == null) graph.api.refreshUser(target, includeBalance = true) else null
        val jobsCall = async { readLoadedQueue(target) }
        val userCall = async { restoredUser ?: graph.api.refreshUser(target, includeBalance = true) }
        val jobs = jobsCall.await()
        val user = userCall.await()
        if (graph.target !== target || !_state.value.signedIn) return@coroutineScope
        if (epoch != queueEpoch) {
            // A release, cancel or edit landed while this read was on the wire. Its page predates
            // the write and would repaint a released job as pending. Read again instead.
            refreshAgain = true
            return@coroutineScope
        }
        if (jobs is ApiResult.Ok) applyJobsPage(jobs.value)
        val freshUser = (user as? ApiResult.Ok)?.value
        val doc = settings
        _state.update {
            it.copy(
                user = freshUser ?: it.user,
                capabilities = doc?.capabilities(graph.api.apiVersion, freshUser ?: it.user) ?: it.capabilities,
                readFailure = (jobs as? ApiResult.Err)?.failure ?: (user as? ApiResult.Err)?.failure,
                stale = if (jobs is ApiResult.Err) it.jobs.isNotEmpty() || it.loadedAt > 0L else it.stale,
                balanceStale = user is ApiResult.Err && it.user != null,
                // A read that fully succeeded proves the connection is back: retire transient action
                // failures (offline, timeout, 5xx). Refusals and the certificate prompt stay.
                failure = if (jobs is ApiResult.Ok && user is ApiResult.Ok) it.failure?.takeUnless { f -> f.retryable } else it.failure,
            )
        }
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
```
(add `import kotlinx.coroutines.async`)

```kotlin
// core/Session.kt — applyJobsPage (replaces lines 768-782)
    private fun applyJobsPage(page: Page<PrintJob>) {
        savedJobsPage = page
        _state.update {
            val items = reuseUnchanged(it.jobs, page.items.distinctBy { j -> j.location })
            val pendingLocations = items.asSequence().filter { j -> j.pending }.map { j -> j.location }.toSet()
            it.copy(
                jobs = items,
                // A job that is no longer pending cannot be released; keeping it selected silently
                // disables the Release button (QueueScaffold.kt:562). See QR-13.
                selection = it.selection.intersect(pendingLocations),
                jobsCount = page.count,
                nextJobsPage = if (page.hasMoreAfter(items.size)) page else null,
                loadedAt = System.currentTimeMillis(),
                readFailure = null,
                stale = false,
            )
        }
        watchAnalysis()
    }
```

```kotlin
// core/Session.kt — watchAnalysis (replaces lines 800-819)
    private fun watchAnalysis() {
        if (analysisWatcher?.isActive == true) return
        analysisWatcher = scope.launch {
            var spent = 0L
            while (isActive && spent < AnalysisPollBudgetMs && _state.value.jobs.any { stillAwaitsCosting(it) }) {
                delay(AnalysisPollMs)
                val s = _state.value
                // A refresh or a write owns the queue right now; skipping does not spend budget (02 S-06).
                if (s.refreshing || s.mutating) continue
                spent += AnalysisPollMs
                val target = graph.target ?: return@launch
                val epoch = queueEpoch
                when (val jobs = readLoadedQueue(target)) {
                    is ApiResult.Ok -> if (epoch == queueEpoch && graph.target === target) applyJobsPage(jobs.value)
                    is ApiResult.Err -> _state.update { it.copy(stale = it.jobs.isNotEmpty(), readFailure = jobs.failure) }
                }
            }
        }
    }
```

```kotlin
// core/Session.kt — watchQueueChanges (replaces lines 293-308)
    suspend fun watchQueueChanges() {
        val target = graph.target ?: return
        val account = _state.value.user?.accountKey ?: return
        val watcher = kotlinx.coroutines.currentCoroutineContext().job
        notificationJob?.cancelAndJoin()
        notificationJob = watcher
        try {
            graph.api.watchQueueChanges(target) { reconnected ->
                delay(700) // let a burst of hub events settle into one read
                val s = _state.value
                if (!s.signedIn || graph.target !== target || s.user?.accountKey != account) return@watchQueueChanges
                // A reconnect is not a change: rate-limit it. A real queue event always refreshes,
                // and refresh() coalesces it with anything already in flight.
                if (reconnected) refreshQuietly() else refresh()
            }
        } finally {
            if (notificationJob === watcher) notificationJob = null
        }
    }
```

```kotlin
// data/net/PharosClient.kt:78-81
    suspend fun watchQueueChanges(target: PharosTarget, onChanged: suspend (reconnected: Boolean) -> Unit) {
        val header = credentials?.headerValue ?: return
        notifications.watch(target, { header }, onChanged)
    }
```

```kotlin
// data/net/PharosNotifications.kt — signature and the two call sites (lines 24, 40, 63, 69)
    suspend fun watch(target: PharosTarget, authHeader: () -> String?, onChanged: suspend (reconnected: Boolean) -> Unit) {
// ...
    private suspend fun connect(target: PharosTarget, authHeader: () -> String?, onChanged: suspend (reconnected: Boolean) -> Unit) {
// ...
        // Catch up on anything missed while disconnected — rate-limited by the caller.
        onChanged(true)
// ...
            if (hasQueueChange(envelope)) onChanged(false)
```

Upload completion (`Session.kt:1005`) and release success (`:1312`) keep calling `refresh()`. They
are now coalesced and never dropped.

---

### QR-05 (P1): Stale failure cards never clear and leak across screens

**What the user experiences.** One dropped request leaves a red card ("The connection timed out",
for example) on the queue for the rest of the session. It stays through any number of successful
refreshes, and the queue card has **no Dismiss** (`FailureSummary`, `AuthScreens.kt:490-516`). A
preview that failed to download shows the same card on the queue, the printer list
(`ReleaseScreen.kt:336`) and Confirm (`:1025`), where it sits next to a working price and Release
button.

**Cause.** `applyJobsPage` sets `failure = it.failure` (`Session.kt:777`), which does nothing, and
the refresh success path never clears it. `documentFor` (`:1076`), `previewCost` (`:1602`),
`loadMoreJobs` (`:841`), `loadDevices` (`:1031`) and `resolveDeviceToken` (`:1095`) all write the
one global slot.

**Fix.** Reads go to `readFailure`, which `applyJobsPage` clears (QR-04). The printer list gets
`devicesFailure`, codes get `codeFailure` and pricing gets `CostPreview.failure`. A fully
successful refresh retires retryable action failures (QR-04). Preview returns its result instead
of publishing it. The queue's card becomes dismissible.

```kotlin
// core/Session.kt — documentFor returns its failure (replaces lines 1061-1083)
    suspend fun documentFor(job: PrintJob): ApiResult<java.io.File> = previewDownloads.withLock {
        val target = graph.target ?: return@withLock ApiResult.Err(PharosFailure.NotFound("No server"))
        val identity = "${target.root}|${_state.value.user?.accountKey}|${job.location}"
        val key = java.security.MessageDigest.getInstance("SHA-256").digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val dir = java.io.File(graph.app.cacheDir, "preview").apply { mkdirs() }
        val dest = java.io.File(dir, "$key.pdf")
        if (dest.exists() && dest.length() > 0L) return@withLock ApiResult.Ok(dest, 200)
        val partial = java.io.File.createTempFile("download-", ".part", dir)
        try {
            when (val result = graph.api.jobContent(target, job.location, partial)) {
                is ApiResult.Ok -> withContext(Dispatchers.IO) {
                    if (partial.length() > 0 && partial.renameTo(dest)) ApiResult.Ok(dest, result.status)
                    else ApiResult.Err(PharosFailure.NotFound(job.location))
                }
                is ApiResult.Err -> result
            }
        } finally {
            partial.delete()
        }
    }
```

```kotlin
// ui/PreviewScreen.kt — consume it locally (replaces lines 109-120 and the `failed ->` branch body text)
    var file by remember(job?.location) { mutableStateOf<File?>(null) }
    var failure by remember(job?.location) { mutableStateOf<PharosFailure?>(null) }
    var retry by remember { mutableStateOf(0) }
    LaunchedEffect(job?.location, retry) {
        file = null
        failure = null
        if (job != null) when (val r = session.documentFor(job)) {
            is ApiResult.Ok -> file = r.value
            is ApiResult.Err -> failure = r.failure
        }
    }
    val failed = failure != null
// in the `failed ->` branch:
                EmptyState(
                    title = "Could not open this document",
                    body = failure?.headline() ?: "Check your connection and try downloading the preview again.",
                )
```

```kotlin
// ui/ReleaseScreen.kt:336-338 — the printer screen shows only printer-screen failures
            (state.devicesFailure ?: state.codeFailure)?.let { failure ->
                item(key = "failure") {
                    FailureNote(failure, onDismiss = {
                        if (state.codeFailure != null) session.dismissCodeFailure() else session.loadDevices(force = true)
                    })
                }
            }
```
```kotlin
// core/Session.kt
    fun dismissCodeFailure() = _state.update { it.copy(codeFailure = null) }
```

```kotlin
// ui/JobsScreen.kt:264-266 — the queue's action-failure card can be dismissed
                    } else {
                        state.failure?.let { failure ->
                            NoteCard(
                                title = failure.headline(),
                                body = failure.detailLine() ?: if (failure.retryable) "This is usually temporary." else "No detail from the server.",
                                icon = Icons.Filled.Error,
                                tone = MasonTone.Error,
                                action = { TextButton(onClick = session::dismissFailure) { Text("Dismiss") } },
                            )
                        }
                    }
```

---

### QR-06 (P1): The stale card misstates the cause and claims release is blocked when it is not

**What the user experiences.** Suppose the queue read succeeded and only the balance read failed.
`stale` is still set (`Session.kt:712`). The queue then shows **"No connection to
gmu.edu… nothing can be released until you are back on campus Wi-Fi"** (`JobsScreen.kt:250-254`),
yet the Release button below works. A 500 from the server produces the same "No connection" text.
Students learn to ignore the card.

**Cause.** A single `stale` boolean covers queue-stale, balance-stale and every failure type. The
copy is hard-wired to "offline".

**Fix.** Use `stale` for the queue and `balanceStale` for the balance (QR-04). The words come from
`readFailure`, and the claim about release is removed.

```kotlin
// ui/JobsScreen.kt — replaces lines 242-263
                    if (state.stale) {
                        val offline = state.readFailure is PharosFailure.Offline || state.readFailure is PharosFailure.Timeout
                        val now = rememberNow()
                        NoteCard(
                            title = if (offline) "No connection to ${state.host}" else "Couldn't update the queue",
                            body = buildString {
                                append("Showing the queue from ")
                                append(humanDuration(now - state.loadedAt)).append(" ago. ")
                                if (offline) append("Jobs may have expired since. Releasing needs a connection to the print server.")
                                else state.readFailure?.headline()?.let { append(it) }
                            },
                            icon = Icons.Filled.CloudOff,
                            tone = MasonTone.Warn,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            action = {
                                TextButton(onClick = { session.refresh() }, enabled = !state.refreshing) {
                                    ButtonGlyph(Icons.Filled.CloudOff)
                                    Text(if (state.refreshing) "Retrying…" else "Retry")
                                }
                            },
                        )
                    }
```
(`NoteCard` needs a `modifier` parameter if it lacks one. `FundingVariant.Cached` at
`JobsScreen.kt:435` should read `state.balanceStale`, not `state.stale`.)

```kotlin
// ui/Components.kt — a clock for "N ago" text (also fixes QR-17)
@Composable
internal fun rememberNow(periodMs: Long = 30_000L): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) {
        while (true) {
            delay(periodMs)
            now = System.currentTimeMillis()
        }
    }
    return now
}
```

---

### QR-07 (P1): Pull-to-refresh indicator is tied to any `busy`

**What the user experiences.**
- The pull spinner drops down by itself on every foreground, every long-poll event, every
  printer-list load (*Finding printers*), every *Updating print options*, *Cancelling print jobs*
  and *Releasing*. None of these is a refresh the user asked for.
- The spinner and the in-list `BusyStrip` (`JobsScreen.kt:234`) show the same thing twice.
- During an upload, `refreshing` is false (`QueueScaffold.kt:205`), so a pull runs the gesture and
  `refresh()`, which is refused while `busy` is the upload label. The indicator snaps back and
  nothing happens.
- The Account screen uses `isRefreshing = state.busy != null` (`AccountScreen.kt:171`), so its
  indicator spins for *Finding printers* too.

**Fix.** The pull indicator answers a pull and nothing else. Background reads show a fixed-height
2 dp bar under the top bar, so the list does not shift. `refresh()` returns whether it was accepted
(QR-04), so a rejected pull never leaves an indicator hanging.

```kotlin
// ui/QueueScaffold.kt — inside QueueScaffold, replacing line 205 and the topBar/PullToRefreshBox parts
    // The pull indicator answers a pull. Anything the user did not ask for gets the thin bar below.
    var pulled by remember { mutableStateOf(false) }
    LaunchedEffect(state.refreshing) { if (!state.refreshing) pulled = false }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Column {
                TopAppBar(
                    title = { /* unchanged */ },
                    actions = {
                        IconButton(onClick = { router.push(Route.Help) }) {
                            Icon(Icons.AutoMirrored.Filled.HelpOutline, contentDescription = "How this works")
                        }
                        IconButton(onClick = { session.refresh() }) {
                            Icon(
                                Icons.Filled.Refresh,
                                contentDescription = if (state.refreshing) "Refreshing queue and balance" else "Refresh queue and balance",
                            )
                        }
                        Box {
                            IconButton(onClick = { menuOpen = true }) {
                                Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                            }
                            QueueOverflow(expanded = menuOpen, onDismiss = { menuOpen = false }, session = session, router = router)
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
                // Fixed 2 dp slot: appearing and disappearing must not move the list.
                Box(Modifier.fillMaxWidth().height(2.dp)) {
                    if (state.refreshing && !pulled) {
                        LinearProgressIndicator(
                            Modifier.fillMaxSize().semantics { contentDescription = "Updating queue" },
                        )
                    }
                }
            }
        },
        // floatingActionButton, bottomBar unchanged
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = pulled && state.refreshing,
            onRefresh = { pulled = session.refresh() },
            modifier = Modifier.fillMaxSize(),
        ) {
            content(padding)
        }
    }
```
(add imports `androidx.compose.material3.LinearProgressIndicator`, `androidx.compose.runtime.remember`)

```kotlin
// ui/AccountScreen.kt:170-172 — same rule
        var pulled by remember { mutableStateOf(false) }
        LaunchedEffect(state.refreshing) { if (!state.refreshing) pulled = false }
        PullToRefreshBox(
            isRefreshing = pulled && state.refreshing,
            onRefresh = { pulled = session.refresh() },
            modifier = Modifier.fillMaxSize().padding(contentPadding),
        ) {
```

```kotlin
// ui/JobsScreen.kt:233-235 — BusyStrip now only ever names a *write* (refresh no longer sets busy)
                    if (state.upload == null && !preparingDocuments) {
                        state.busy?.let { BusyStrip(it) }
                    }
```

---

### QR-08 (P1): Navigation loses scroll position, search query, tabs and filters

**What the user experiences.**
- Scroll to job 30 and tap **Preview**, then go Back. The queue is at the top again, and "Show all
  queue jobs" has reverted to waiting-only (`showReleased`, `JobsScreen.kt:162`).
- In the printer picker, type "Fenwick", open the building filter and go Back. The query is empty,
  the list is at the top, the tab is back to "Printers" (`ReleaseScreen.kt:218-222`) and the
  printer list reloads (QR-09).
- On Account, the History tab and the search (`AccountScreen.kt:128-129`) reset after a visit to
  Add funds.

**Cause.** `AppRoot.kt:162-241` renders `when (router.current) { … }`. When you push, the previous
branch leaves composition, and its `rememberSaveable` and `rememberLazyListState` values are
**discarded**. Saveable state only survives leaving composition inside a
`SaveableStateHolder.SaveableStateProvider`.

**Fix.** Key a `SaveableStateHolder` by route id, and drop a route's saved state once it leaves the
stack, so that a fresh push starts fresh.

```kotlin
// ui/Router.kt — expose the frames (read-only)
    /** The whole stack, root first. Snapshot-backed, so readers recompose on navigation. */
    val frames: List<Route> get() = stack
```

```kotlin
// ui/AppRoot.kt — replaces lines 161-245
    val routeStates = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
    val liveIds = router.frames.map { it.id }.toSet()
    val shownIds = remember { mutableSetOf<String>() }
    // A frame that has left the stack must not hand its scroll/query to the next push of that route.
    LaunchedEffect(liveIds) {
        (shownIds - liveIds).forEach(routeStates::removeState)
        shownIds.retainAll(liveIds)
    }

    Box(Modifier.fillMaxSize()) {
        val route = router.current
        androidx.compose.runtime.SideEffect { shownIds += route.id }
        routeStates.SaveableStateProvider(route.id) {
            when (route) {
                Route.Campus -> ConnectScreen(
                    state = state,
                    onConnect = { host ->
                        keyboard?.hide()
                        session.connect(host)
                    },
                    onOpenPrintCenter = { router.push(Route.MasonLogin) },
                    canOpenPrintCenter = session.printCenterUrl() != null,
                )

                Route.Certificate -> CertPrompt(
                    failure = state.failure ?: PharosFailure.Unknown(IllegalStateException("no failure")),
                    onTrust = {
                        session.trustPendingCertificate()
                        router.pop()
                    },
                    onDismiss = {
                        session.dismissFailure()
                        router.pop()
                    },
                )

                Route.SignIn -> SignInScreen(
                    state = state,
                    onSignIn = { user, pass, remember ->
                        keyboard?.hide()
                        session.signIn(user, pass, remember)
                    },
                    onOpenPrintCenter = { router.push(Route.MasonLogin) },
                    onHelp = { router.push(Route.Help) },
                    canOpenPrintCenter = session.printCenterUrl() != null,
                )

                Route.MasonLogin, Route.PrintCenter -> {
                    val url = session.printCenterUrl()
                    if (url == null) {
                        NotReady("This server did not report a Print Center address.", onBack = { router.pop() })
                    } else {
                        PrintCenterWebView(url = url, cookies = session.printCenterCookies(), onBack = { router.pop() })
                    }
                }

                Route.Queue -> JobsScreen(
                    state = state,
                    session = session,
                    router = router,
                    snackbar = snackbar,
                    onPickDocument = onPickDocument,
                    preparingDocuments = preparingDocuments,
                )

                Route.Diagnostics -> DiagnosticsScreen(state = state, graph = graph, session = session, onBack = { router.pop() })
                Route.Release -> ReleaseScreen(state, session, router)
                Route.PrinterFilter -> PrinterFilterScreen(state, onBack = { router.pop() })
                Route.Help -> HelpScreen(onBack = { router.pop() })
                Route.Preview -> PreviewScreen(state, session, router, onBack = { router.pop() })
                Route.Confirm -> ConfirmRelease(state, session, router, snackbar)
                Route.Result -> ReleaseResult(state, session, router)
                Route.ReleasedJobs -> ReleasedJobsScreen(state, session, router)
                Route.Account, Route.Statement -> AccountScreen(state, session, graph, router, initialHistory = route == Route.Statement)
                Route.CostCenters -> CostCentersScreen(state, session, router)
                Route.AddFunds -> AddFundsScreen(state, session, router)
            }
        }
        if (router.current != Route.Queue && router.current != Route.Confirm) {
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().imePadding())
        }
    }
```
`JobsScreen`'s `LazyColumn` uses the default `rememberLazyListState()`, which is saveable, so with
the holder in place the scroll position survives automatically. The same applies to
`ReleaseScreen`, `AccountScreen` and `ReleasedJobsScreen`.

---

### QR-09 (P1): The printer list reloads on every picker visit

**What the user experiences.** Each time the picker opens, including when you come back from the
building filter or from Confirm's "Change printer", the app re-reads the full printer list: GMU
has 302 stations, so two 200-row pages. During that time `busy` is "Finding printers", which locks
the queue's actions behind you (QR-01) and sets off the queue's pull spinner. If a refresh happens
to be running, `loadDevices()` is silently refused (`Session.kt:1012`) and the list never
refreshes that visit. On a first run with an empty cache, the empty state shows **another
operation's** label ("Refreshing", "Releasing 1 job(s)"), because it prints `state.busy`
(`ReleaseScreen.kt:473-480`).

**Cause.** `LaunchedEffect(Unit) { session.loadDevices() }` (`ReleaseScreen.kt:228-230`) runs on
every entry and there is no freshness check. The comment says printers are stable. They are, but
the code ignores that.

**Fix.** Add a TTL (6 h) with a persisted timestamp, a separate `loadingDevices` flag, a separate
`devicesFailure`, and an explicit "Refresh list" that forces a reload.

```kotlin
// data/prefs/AppPrefs.kt — next to cachedDevicesJson
    /** When [cachedDevicesJson] was last written from a live read, epoch ms; 0 = unknown. */
    var cachedDevicesAt: Long
        get() = prefs.getLong(KEY_DEVICES_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_DEVICES_AT, value).apply()
// companion object:
        private const val KEY_DEVICES_AT = "cached_devices_at"
```

```kotlin
// core/Session.kt — initial state: next to `devices = cachedDevices(),`
            devicesLoadedAt = graph.prefs.cachedDevicesAt,
```

```kotlin
// core/Session.kt — loadDevices (replaces lines 1011-1051)
    /**
     * Read the printer list unless the one on screen is fresh. Printers change on the scale of
     * semesters; re-reading 302 stations on every visit to the picker cost two round trips each time
     * and, while `busy` was shared, locked the queue behind it.
     */
    fun loadDevices(force: Boolean = false) {
        val target = graph.target ?: return
        val s = _state.value
        if (s.loadingDevices) return
        val fresh = s.devices.isNotEmpty() && System.currentTimeMillis() - s.devicesLoadedAt < DeviceListTtlMs
        if (fresh && !force) return
        scope.launch {
            _state.update { it.copy(loadingDevices = true, devicesFailure = null) }
            try {
                val pageSize = 200
                val cap = 2_000
                val all = mutableListOf<Device>()
                var failure: PharosFailure? = null
                while (true) {
                    when (val result = graph.api.devices(target, skip = all.size, pageSize = pageSize)) {
                        is ApiResult.Err -> { failure = result.failure; break }
                        is ApiResult.Ok -> {
                            val page = result.value
                            val before = all.size
                            val known = all.mapTo(HashSet()) { it.location }
                            all += page.items.filter { it.location !in known }
                            if (all.size == before) break
                            if (page.items.isEmpty() || !page.hasMoreAfter(all.size) || all.size >= cap) break
                        }
                    }
                }
                if (graph.target !== target) return@launch
                if (all.isEmpty()) {
                    // Keep the cached list on screen; say why it could not be confirmed.
                    _state.update { it.copy(devicesFailure = failure) }
                    return@launch
                }
                val now = System.currentTimeMillis()
                graph.prefs.cachedDevicesJson = runCatching {
                    PharosJson.encodeToString(ListSerializer(Device.serializer()), all)
                }.getOrNull()
                // A partial list (failure mid-paging) is shown but not stamped fresh, so the next visit retries.
                if (failure == null) graph.prefs.cachedDevicesAt = now
                _state.update {
                    it.copy(
                        devices = all,
                        devicesLoadedAt = if (failure == null) now else it.devicesLoadedAt,
                        devicesFailure = failure,
                        selectedDevice = it.selectedDevice?.let { sel -> all.firstOrNull { d -> d.location == sel.location } ?: sel },
                    )
                }
            } finally {
                _state.update { it.copy(loadingDevices = false) }
            }
        }
    }
// file bottom:
/** How long a live printer list is trusted before the picker re-reads it on its own. */
private const val DeviceListTtlMs = 6 * 60 * 60 * 1000L
```

```kotlin
// ui/ReleaseScreen.kt — printersTab empty branch (replaces lines 471-497) and a freshness row
    if (state.devices.isEmpty()) {
        item(key = "devices-empty") {
            if (state.loadingDevices) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 18.dp).semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                    },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp))
                    Text("Loading printers", style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    EmptyState(
                        icon = Icons.Filled.Print,
                        title = if (state.devicesFailure != null) "Couldn't load printers" else "No printers from this server",
                        body = state.devicesFailure?.headline()
                            ?: "The server returned no release stations. Try again, or type the code from the panel screen.",
                    )
                    OutlinedButton(onClick = { onReload(true) }, modifier = Modifier.fillMaxWidth()) { Text("Try again") }
                }
            }
        }
        return
    }
    item(key = "freshness") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    state.loadingDevices -> "Updating printer list…"
                    state.devicesLoadedAt > 0L -> "${state.devices.size} printers · updated ${humanDuration(System.currentTimeMillis() - state.devicesLoadedAt)} ago"
                    else -> "${state.devices.size} printers · saved list"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { onReload(true) }, enabled = !state.loadingDevices) { Text("Refresh list") }
        }
    }
```
(change the `onReload` parameter type to `(Boolean) -> Unit` and pass `onReload = { session.loadDevices(force = it) }` at `ReleaseScreen.kt:359`)

---

### QR-10 (P2): `uploadFraction` in `AppState` recomposes the whole tree on every tick

**What the user experiences.** List scrolling stutters during an upload. Each progress callback
(one per 256 KB, so about 160 for a 40 MB PDF) creates a new `AppState`. That recomposes
`MainActivity`'s content, `AppRoot`, `JobsScreen`, `QueueScaffold` and every visible `JobRow`.
`JobRow` takes `state: AppState`, which is unstable because it holds `List`s, so it never skips.

**Cause.** `Session.kt:954` (`_state.update { it.copy(uploadFraction = fraction) }`), read at
`UploadQueueStatus.kt:39-45`. The atomic `UploadProgress` (`UploadFactory.kt:87-91`) already holds
the value but nothing reads it.

**Fix.** Move progress to its own `StateFlow`, collected only by the progress bar, and emit in 1 %
steps.

```kotlin
// core/Session.kt — fields
    private val _uploadFraction = MutableStateFlow(0f)
    /** Byte progress of the file now uploading. Not in AppState: a tick must recompose one bar, not the app. */
    val uploadFraction: StateFlow<Float> = _uploadFraction

// core/Session.kt — uploadAll: replace each `uploadFraction = 0f,` in the copy() calls (lines 917, 941)
// by a statement before the update:
        _uploadFraction.value = 0f
// and the progress callback (lines 952-955):
                    val result = graph.api.upload(target, source, body) { fraction ->
                        progress.set(fraction)
                        val last = _uploadFraction.value
                        if (fraction >= 1f || fraction - last >= 0.01f || fraction < last) _uploadFraction.value = fraction
                    }
// (then `when (result) { … }` as before)
```

```kotlin
// ui/UploadQueueStatus.kt — signature and the progress branch (replaces lines 33-50)
@Composable
internal fun UploadQueueStatus(
    state: AppState,
    fraction: kotlinx.coroutines.flow.StateFlow<Float>,
    preparing: Boolean,
    onDismiss: () -> Unit,
) {
    if (preparing || state.upload != null) {
        val f by fraction.collectAsState()
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    if (preparing) "Opening documents…" else uploadProgressDetail(state.uploadFiles, state.uploadIndex, f),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (preparing || f <= 0f || f >= 1f) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(progress = { f.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                }
            }
        }
        return
    }
    // … rest unchanged …
```
```kotlin
// ui/JobsScreen.kt:236-240
                    UploadQueueStatus(
                        state = state,
                        fraction = session.uploadFraction,
                        preparing = preparingDocuments,
                        onDismiss = session::dismissUploadIssue,
                    )
```
Follow-up (not required for correctness): give `JobRow` only what it reads (`formats`, `selected`)
in place of `state: AppState`, so that rows skip on unrelated state changes.

---

### QR-12 (P2): The queue flashes blank or shifts while refreshing

**What the user experiences.** With an empty queue, every refresh *removes* the "Nothing waiting
to print" card and its Upload button (the condition requires `state.busy == null`,
`JobsScreen.kt:308`), leaving a blank screen with a spinner. The card then returns. With a full
queue, the busy strip at the top (`:234`) inserts and removes a row on every refresh, which pushes
the whole list down and back up.

**Fix.** The strip now shows only for writes (QR-07). The empty state stays visible during a
refresh once the queue has loaded at least once.

```kotlin
// ui/JobsScreen.kt:308
            val firstLoad = state.loadedAt == 0L && state.refreshing
            if (visible.isEmpty() && state.upload == null && !preparingDocuments && !firstLoad) {
```

---

### QR-13 (P2): Selection keeps released jobs; a partial refusal clears the selection

**What the user experiences.**
- (a) You select a job, then release it from the web portal or another phone. After the next
  refresh, the job stays selected (it is still in the response, now as released). The bottom bar
  says "1 job selected" and **Choose printer** is disabled (`chosen.all { it.pending }`,
  `QueueScaffold.kt:562`), with no reason given.
- (b) A release where 1 of 3 jobs was refused clears the selection (`Session.kt:1293`). To retry
  the refused one, you have to find it and select it again. The snackbar action
  `SnackAction.RetryRelease` exists (`AppRoot.kt:110-111`) but nothing ever sets it.

**Fix.** (a) is in QR-04's `applyJobsPage`: intersect with the *pending* locations. For (b), keep
the refused jobs selected and offer "Try again":

```kotlin
// core/Session.kt — releaseSelected success copy() (replaces `selection = emptySet(),` at line 1293 and the notice)
                            selection = refusedLocations(op).intersect(it.selection),
                            // …
                            notice = when {
                                refused.isEmpty() && moved.isNotEmpty() -> "Released ${moved.size} job(s) at $printer"
                                moved.isNotEmpty() -> "${refused.size} job(s) were refused and are still selected"
                                else -> null
                            },
                            noticeAction = if (refused.isNotEmpty() && moved.isNotEmpty()) SnackAction.RetryRelease else null,
// helper (private, in Session):
    private fun refusedLocations(op: dev.ahnafnafee.masonprint.data.model.BulkResult): Set<String> =
        op.failures.mapNotNull { r -> r.strIn("Location", "JobLocation") }.toSet()
```
(`BulkResult` stands for the type of `result.value` from `graph.api.release`. Use the actual
type name. The `op.failures.mapNotNull { … }` expression already exists inline at
`Session.kt:1274-1275`.)

---

### QR-14 (P2): Navigation and back issues

1. **Back from Confirm skips the picker.** `Router.reviewSelectedPrinter()` uses
   `replaceTop(Route.Confirm)` when it is called from the picker (`Router.kt:126`). So after
   Queue → Choose printer → (pick) → Confirm, Back returns to the **queue**, not the list. If you
   picked the wrong row, Back is the natural action, and it throws away the picker and its query.
   Fix: push, so that Back returns to the list (and with QR-08 the query and scroll are still there):
   ```kotlin
   // ui/Router.kt — replaces lines 121-128
       /** Finish the printer picker or return to the review that opened it. Back from Confirm returns to the list. */
       fun reviewSelectedPrinter() {
           when {
               current != Route.Release -> push(Route.Confirm)
               stack.getOrNull(stack.lastIndex - 1) == Route.Confirm -> pop()
               else -> push(Route.Confirm)
           }
       }
   ```
   `ConfirmRelease` already does `replaceTop(Route.Result)`, giving `[Queue, Release, Result]`. The
   Result screen's acknowledge does `reset(Queue)`, so nothing stale is left behind.

2. **Preview is a dead end.** `PreviewScreen.kt:104-184` has only Back. Students preview a
   document to decide whether to print it, and then have to go back, find the row and select it.
   Fix: add a bottom action.
   ```kotlin
   // ui/PreviewScreen.kt — signature gains router; Scaffold gains a bottomBar
   internal fun PreviewScreen(state: AppState, session: Session, router: Router, onBack: () -> Unit) {
   // ...
       Scaffold(
           topBar = { /* unchanged */ },
           bottomBar = {
               val j = job
               if (j != null && j.pending) Surface(color = MaterialTheme.colorScheme.surfaceContainer, shadowElevation = 6.dp) {
                   Row(
                       Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
                       horizontalArrangement = Arrangement.spacedBy(8.dp),
                   ) {
                       val selected = j.location in state.selection
                       OutlinedButton(onClick = { session.toggleJob(j.location) }, modifier = Modifier.weight(1f)) {
                           Text(if (selected) "Deselect" else "Select")
                       }
                       Button(
                           onClick = {
                               session.setSelection(setOf(j.location))
                               router.pop()
                               if (state.selectedDevice == null) router.push(Route.Release) else router.push(Route.Confirm)
                           },
                           modifier = Modifier.weight(1f),
                       ) { Text("Print this") }
                   }
               }
           },
       ) { bar -> /* unchanged */ }
   ```

3. **The Router is not saveable.** It is held in `remember { Router(Route.Campus) }`
   (`MainActivity.kt:112`). `configChanges` (`AndroidManifest.xml:36`) covers rotation, but
   activity recreation after process death, or a `configChanges` value not listed, throws the
   stack away. The phase effect then resets to Queue. Someone on Confirm lands on the queue with
   the selection still set (selection is in `AppState`, which is rebuilt from the snapshot cache, so
   it is actually lost too). Low priority. Fix:
   ```kotlin
   // ui/Router.kt
   companion object {
       val Saver: androidx.compose.runtime.saveable.Saver<Router, List<String>> =
           androidx.compose.runtime.saveable.Saver(
               save = { r -> r.frames.map { it.id } },
               restore = { ids ->
                   val routes = ids.mapNotNull { Route.of(it) }.ifEmpty { listOf(Route.Campus) }
                   Router(routes.first()).also { r -> routes.drop(1).forEach(r::push) }
               },
           )
   }
   // MainActivity.kt:112
                   val router = rememberSaveable(saver = Router.Saver) { Router(Route.Campus) }
   ```
   (The phase effect in `AppRoot.kt:119-128` resets the root anyway when the phase differs, so a
   restored deep stack cannot outlive a sign-out.)

4. **A resolved code with nothing selected discards context.** `AppRoot.kt:139-150` resets to
   Queue and asks the student to select documents, even when there is exactly one pending job.
   That single job is the common case at a printer. Fix (applies to `ReleaseScreen.kt:241-249`
   `pick` as well):
   ```kotlin
   // ui/AppRoot.kt — replaces lines 139-150
       LaunchedEffect(state.codeResolved) {
           if (state.codeResolved) {
               ReleaseHandoff.openedFromCode = true
               val pending = state.jobs.filter { it.pending }
               when {
                   state.chosen.any { it.pending } -> router.reviewSelectedPrinter()
                   pending.size == 1 -> {
                       session.setSelection(setOf(pending.single().location))
                       router.reset(Route.Queue)
                       router.push(Route.Confirm)
                   }
                   else -> {
                       router.reset(Route.Queue)
                       session.notify("Printer selected. Select the documents you want to print.")
                   }
               }
               session.consumeResolvedCode()
           }
       }
   ```
   ```kotlin
   // ui/ReleaseScreen.kt — pick (replaces lines 241-249)
           val pick: (Device) -> Unit = { device ->
               session.selectDevice(device)
               val pending = state.jobs.filter { it.pending }
               when {
                   state.chosen.any { it.pending } -> router.reviewSelectedPrinter()
                   pending.size == 1 -> {
                       session.setSelection(setOf(pending.single().location))
                       router.reset(Route.Queue)
                       router.push(Route.Confirm)
                   }
                   else -> {
                       router.reset(Route.Queue)
                       session.notify("Printer selected. Select the documents you want to print.")
                   }
               }
           }
   ```

5. **Dead snackbar action.** `SnackAction.RetryRelease` (`AppRoot.kt:110-111`) is handled but never
   produced. QR-13(b) gives it a producer.

---

### QR-15 (P2): Accessibility

| # | Issue | Evidence | Fix |
|---|---|---|---|
| A1 | Busy strip, "Checking the price…" and "Releasing…" change silently; TalkBack users are not told when Release becomes available | `JobsScreen.kt:398-415`; `ReleaseScreen.kt:1072,1097` | `liveRegion = Polite` (patched in QR-02 and below) |
| A2 | Disabled primary buttons give no reason | `QueueScaffold.kt:560-562`; `ReleaseScreen.kt:1090-1093` | `stateDescription` with the reason (patched in QR-01/02) |
| A3 | Critical notices use `SnackbarDuration.Short` (about 4 s): "Changes were sent, but could not be verified. Refresh the queue before releasing." | `AppRoot.kt:103`; `Session.kt:1459-1473` | Long duration when the text is long or a warning (below) |
| A4 | Unpriced jobs read "dash, calculating" | `JobsScreen.kt:903-923` | merged content description (below) |
| A5 | The Result headline is not a heading and is not announced | `ReleaseScreen.kt:1185-1189` | `heading()` + `liveRegion = Assertive` (below) |
| A6 | The queue failure card cannot be dismissed, which is a focus trap for linear navigation | `JobsScreen.kt:265` | dismissible card (QR-05) |
| A7 | Refresh icon gives no state | `QueueScaffold.kt:241-243` | description switches to "Refreshing…" (QR-07) |
| A8 | The camera viewfinder is inside a `LazyColumn` item. Scrolling it off screen disposes and rebinds the camera, and TalkBack linear navigation scrolls it away | `ReleaseScreen.kt:365-405` | Pin the scanner above the list (move `ScanTab` out of the lazy scope into a non-lazy `Column` for `mode == "qr"`) |

```kotlin
// ui/JobsScreen.kt — BusyStrip (replaces lines 398-415)
@Composable
private fun BusyStrip(label: String) {
    Surface(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}
```

```kotlin
// ui/JobsScreen.kt — JobPrice: one spoken phrase (wrap both branches of lines 911-922)
    val spoken = if (job.costUnknown) "Price: $label" else "$amount, $label"
    Box(Modifier.semantics(mergeDescendants = true) { contentDescription = spoken }) {
        /* existing if (inline) { … } else { … } */
    }
```

```kotlin
// ui/AppRoot.kt:96-104 — keep warnings on screen long enough to read
        val critical = text.length > 60 || text.contains("could not", true) || text.contains("refused", true) ||
            text.contains("before you release", true) || text.contains("before releasing", true)
        val result = snackbar.showSnackbar(
            message = text,
            actionLabel = when (action) {
                SnackAction.ViewQueue -> "View queue"
                SnackAction.RetryRelease -> "Try again"
                null -> null
            },
            withDismissAction = critical,
            duration = if (action == null && !critical) SnackbarDuration.Short else SnackbarDuration.Long,
        )
```

```kotlin
// ui/ReleaseScreen.kt:1185-1189 — the outcome is announced and navigable as a heading
                        Text(
                            transport?.headline() ?: outcome.releasedText,
                            style = MaterialTheme.typography.titleLarge,
                            color = fg,
                            modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Assertive },
                        )
```
(imports: `androidx.compose.ui.semantics.heading`, `LiveRegionMode`, `liveRegion`)

---

### QR-16 (P2): A failed first load keeps "Refreshing" for another 30 s

`Session.kt:696-701`: when the jobs read fails and no list is on screen, `busy` stays
"Refreshing" (`busy = if (keepList) null else it.busy`) and the error card appears at the same
time. The spinner keeps running until the *user* read also times out (`:704`), so the student sees
an error and a spinner together for up to 30 s. The rewrite in QR-04 fixes this because the reads
run in parallel, `refreshing` is cleared in a single `finally`, and the failure goes to
`readFailure`.

### QR-17 (P3): "read N ago" and "cached N ago" never tick on their own

`JobsScreen.kt:252,683` compute `System.currentTimeMillis()` during composition. The values only
update now because unrelated state churn (QR-10, QR-02) forces recomposition. With those fixed,
"read 2 minutes ago" would stay frozen. Use `rememberNow()` (QR-06) in `ListHeader` too:
```kotlin
// ui/JobsScreen.kt:677-691
        val now = rememberNow()
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                buildString {
                    state.jobsCount?.let { append("$it on the server") }
                    if (state.loadedAt > 0L) {
                        if (isNotEmpty()) append("  ·  ")
                        append("read ").append(humanDuration(now - state.loadedAt)).append(" ago")
                    }
                }.ifBlank { "not read yet" },
                // … unchanged …
```

### QR-18 (P2): The last-used printer is not preselected

`selectedDevice` lives only in memory (`Session.kt:66`) and is not restored at sign-in
(`:639-662`), although `recentDevices` is. So every session starts with **Choose printer** and a
trip through the picker, even for a student who uses the same machine every day. Preselect the
most recent printer from the cached list. Confirm still shows the printer prominently, so a wrong
preselection costs one tap ("Change printer"), not money. The bar must name the printer so the
choice is visible:
```kotlin
// core/Session.kt — signIn Ok copy() (add)
                            selectedDevice = it.selectedDevice ?: graph.prefs.recentDevicesFor(account).firstOrNull()
                                ?.let { loc -> it.devices.firstOrNull { d -> d.location == loc } },
```
```kotlin
// ui/QueueScaffold.kt:569-572 — the bar names the destination
                    Text(
                        state.selectedDevice?.let { d ->
                            val st = stationOf(d, state.host)
                            "Release at " + (stationRoom(st) ?: buildingName(st.building) ?: d.label)
                        } ?: "Choose printer",
                        textAlign = TextAlign.Center,
                    )
```

---

## 3. Buttons that can silently do nothing (QR-11)

"Silent" means the tap is accepted visually (ripple, dialog closes, gesture completes), no request
leaves and no message appears.

| # | Control | Where | Gate that swallows it | After fix |
|---|---|---|---|---|
| 1 | Refresh icon, overflow "Refresh", pull, stale-card "Retry", empty-state "Try again" | `QueueScaffold.kt:241,348,381`; `JobsScreen.kt:258,314` | `Session.kt:677` `busy != null` | coalesced, never refused (QR-04) |
| 2 | Account refresh icon and pull | `AccountScreen.kt:162,172` | same | same |
| 3 | Add funds "refresh" | `AddFundsScreen.kt:143-146` | same | same |
| 4 | "Load more" pill (stays enabled) | `JobsScreen.kt:322,1050` | `Session.kt:824` | own flag + spinner (QR-01) |
| 5 | Printer list "Try again" | `ReleaseScreen.kt:490` | `Session.kt:1012` | `loadDevices(force=true)` (QR-09) |
| 6 | "Look up this code" | `ReleaseScreen.kt:817-822` | `Session.kt:1088` | own flag; button shows progress, failure shown inline (QR-01/05) |
| 7 | Cancel-job dialog "Cancel job" (dialog closes regardless) | `JobsScreen.kt:345-347` | `Session.kt:1487` | returns Boolean; dialog stays open + notice (QR-01) |
| 8 | Released jobs "Try to cancel" confirm (dialog closes regardless) | `ReleasedJobsScreen.kt:174` | `Session.kt:396` | `gate()` notice; never blocked by reads (QR-01) |
| 9 | Print-options "Apply" when a write raced in | `JobsScreen.kt:363-365`; `ReleaseScreen.kt:877-881` | `Session.kt:1360` returns false | `gate()` notice |
| 10 | Confirm "Release" during the grey re-price window | `ReleaseScreen.kt:1046` | disabled, no reason | stable price + `stateDescription` (QR-02) |
| 11 | Queue "Choose printer" / "Review and release" during a background read | `QueueScaffold.kt:562` | disabled, no reason | enabled; only writes disable (QR-01) |
| 12 | Shared document / QR deep link while a refresh runs | `MainActivity.kt:113-114` | waits on `busy == null` (re-armed by each refresh) | waits on `mutating` only |
| 13 | Snackbar "Try again" (`RetryRelease`) | `AppRoot.kt:110-111` | never produced | produced on partial refusal (QR-13) |
| 14 | Release with a job released elsewhere still selected | `QueueScaffold.kt:562`; `Session.kt:773` | disabled, no reason | non-pending jobs drop out of the selection (QR-04) |

---

## 4. Tap-count analysis of the core flow

Assumptions: signed in, warm start, one job waiting, the student is standing at a printer they
have used before. "Waits" are the serial network round trips before the next primary control is
enabled. Times assume a healthy network (about 300 ms per request). The worst case uses the 30 s
call timeout.

### 4.1 Current

| Path | Taps | Sequence | Waits before Release is enabled |
|---|---|---|---|
| A. List, known printer | **5** | select job → *Choose printer* → row under "Recently used" → *Release job* → *Back to the queue* | foreground refresh (2-3 serial: user?, jobs, user) **gates Choose printer**; picker `loadDevices` (2 pages) holds `busy`; Confirm waits for `busy == null` **and** cost (1). That is ≤ 6 serial requests. Worst case ≈ 3 min. Then re-gated every 4 s by QR-02 while any job is unpriced. |
| B. Scan sticker | **5** + aim | select job → *Choose printer* → *Scan code* tab (resets to "Printers" on every visit, QR-08) → aim → *Release job* → *Back* | same as A |
| C. Typed code | **10** | select → *Choose printer* → *Type code* tab → 4 digits → *Find this printer* → *Release job* → *Back* | same as A |
| D. Change who pays, then release | A + **3** | PAY WITH strip → row → *Charge to X* | Confirm re-prices (correct) |
| E. Cancel right after a release | **3** | Result: *Released jobs and cancellation* → *Try to cancel* → confirm | **Try to cancel disabled** while the post-release refresh runs (QR-01), which is the time when cancelling could still work |
| F. Preview, then print | A + **2** | row *Preview* → Back → select (scroll lost, QR-08) → … | |

### 4.2 After the patches in this document

| Path | Taps | Sequence | Waits |
|---|---|---|---|
| A | **3** | select job → *Release at Fenwick 2010* (QR-18) → *Release job*. The Result screen's "Back to the queue" is optional; a snackbar summary is also shown | cost only (1 request). Refresh and device reads run in the background and gate nothing. |
| B | **2** + aim | queue top bar *Scan printer* (proposed in §6) → aim → single pending job auto-selected (QR-14.4) → *Release job* | cost (1) |
| C | **6** | *Choose printer* → *Type code* → 4 digits auto-submit at the 4th digit → *Release job* | cost (1) |
| E | **2** | Result: *Try to cancel* per released job (§6) → confirm | none; never gated by reads |
| F | **2** | *Preview* → *Print this* (QR-14.2) → Confirm → *Release job* (3 with Release) | cost (1) |

Net effect: the common path goes from 5 taps and up to 6 serial requests to 3 taps and 1 request.

---

## 5. Prioritised top 10

| Rank | ID | Why first | Effort |
|---|---|---|---|
| 1 | QR-03 | Money: a timed-out release can be repeated and charged twice | S |
| 2 | QR-02 | Release flickers off at the printer every 4 s; the most visible "doesn't flow" symptom | S |
| 3 | QR-01 | Reads lock every write; the root of "I tap and nothing happens" | M |
| 4 | QR-04 | Every foreground reloads; dropped refreshes; out-of-order pages | M |
| 5 | QR-05 | Permanent red cards erode trust in every other message | S |
| 6 | QR-07 | Unprompted pull spinner makes the app feel like it is always reloading | S |
| 7 | QR-08 | Lost scroll, query and tab on every round trip | S |
| 8 | QR-09 | Two-page printer reload on every picker visit | S |
| 9 | QR-11 / QR-13 | Silent no-ops and disabled-without-reason buttons | S |
| 10 | QR-18 + QR-14.4 | Takes the common path to 3 taps (preselected printer, auto-select the single job) | S |

Then: QR-06, QR-10, QR-15, QR-14 (rest), QR-12, QR-16, QR-17.

Suggested order: QR-01 + QR-04 + QR-05 form one coherent `Session` change. Land them together with
02's S-01 try/finally, then QR-02/QR-03 (UI + small `Session`), then the UI-only items.

---

## 6. Proposed ideal end-to-end flow

1. **Launch.** The queue paints from the snapshot immediately (already true). A 2 dp bar under the
   top bar shows the background refresh. Nothing is disabled. If the read fails, a single amber
   card names the actual cause and its age ("Couldn't update the queue: server error 503 · showing
   the queue from 3 min ago"), with Retry.
2. **Return to foreground.** No reload unless the queue is older than 30 s or a hub event arrived.
   Hub events refresh quietly and are coalesced.
3. **Select.** Tap a card. The bar shows the count, the total and **"Release at <last printer>"**,
   or "Choose printer" if there is none. Jobs released elsewhere drop out of the selection, and the
   snackbar says so.
4. **Printer.** Choosing or changing a printer opens the picker with the last query, tab and scroll
   intact. The cached list paints instantly. A live re-read happens only when the list is older than
   6 h or the student taps "Refresh list". The top bar gets a permanent **Scan printer** action.
   A scan, typed code or deep link with exactly one pending job goes straight to Confirm with that
   job selected. Typed codes submit on the 4th digit.
5. **Confirm.** The printer, who pays and the options are on one screen. The price is fetched once
   per (jobs, finishing, printer, cost centre) and stays put through background reads. If a
   release of these documents is still unconfirmed, an amber card names the time and printer, and
   Release asks for a second tap. Release is disabled only by another write, and TalkBack hears the
   reason.
6. **Release.** One tap. On success, Result shows per job "accepted · printing not confirmed",
   with **Try to cancel** inline per job (no detour, never gated by reads) and "Done". On a timeout,
   the queue is re-read at once. Each row then says "still waiting, safe to retry" or "no longer
   waiting, probably printed", and refused jobs stay selected with a "Try again" snackbar.
7. **Back to queue.** Scroll position and filters are as they were. The receipt poll fills in the
   charge on Released jobs when the statement shows it.
8. **Everywhere.** One rule: reads never gate writes, and every refused tap says why.

---

## 7. Verification checklist (manual + test hooks)

- Throttle the network to 3G with 5 s latency. Background the app and bring it back. *Choose
  printer* must stay enabled, and only the 2 dp bar animates.
- On Confirm, with an unpriced job elsewhere in the queue: watch for 60 s. "Checking the price…"
  must appear once only, and Release must never grey out.
- Use a proxy to drop the response to `POST /printjobs/release` while the server processes it.
  Result must show "No longer waiting… probably went through" after the automatic refresh, and
  Confirm must ask for a second tap if the job is re-selected.
- Fail one refresh with a 503, then let the next succeed. No red or amber card may remain.
- Scroll the queue to the bottom, open Preview and go Back: the position is kept. Type in the
  picker, open the filter and go Back: the query is kept and no device request is made (check
  Diagnostics).
- Upload a 40 MB file with layout inspector recomposition counts on: `JobRow` counts must not
  rise per progress tick.
- TalkBack: on Confirm, "Estimated total $0.40" is announced when the price arrives, and the
  disabled Release reads "Releasing" or "Checking the price".
- Unit tests (with 02 §5 seams): `refresh()` while a refresh is running → exactly one more pass;
  a refresh that started before `releaseSelected` → its page is discarded; `applyJobsPage` drops
  non-pending locations from the selection; `previewCost` error → no write to `state.failure`.
