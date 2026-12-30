# 02 — Session state machine audit

Scope: `app/src/main/java/dev/ahnafnafee/masonprint/core/Session.kt` (read in full, 1744 lines),
`core/SnapshotCache.kt`, `core/UploadBatch.kt` (helpers referenced), `data/net/PharosClient.kt`
(transport, parsing, cancellation), and the UI call sites that read `state.busy`.
Task: `session-state`. Verdict: **needs_changes**.

All line numbers refer to `main` at the time of the audit. No source code was changed. This file
only contains proposed patches.

---

## 0. Summary

`AppState.busy: String?` is used as a single global lock that nothing owns. Thirteen Session entry
points and two MainActivity paths check it and **return silently** when it is set. Nine of the
eleven launchers that set it clear it only on the happy path or the expected `ApiResult.Err`
path. They have no `try/finally`, and the scope has no `CoroutineExceptionHandler`. Any exception
that escapes them therefore does one of two things:

* **crashes the process.** This is the default on Android: an uncaught exception in a `SupervisorJob` child
  goes to the thread's uncaught-exception handler. Unguarded `toJsonObject()` calls in
  `PharosClient.nextPage` (:258) and `devices` (:357), and `RuntimeException`s thrown by an
  `UploadSource` stream, can all reach this path.
* **leaves `busy` set for good** if a handler is ever added without a `finally`. This disables all 15
  gates, so Refresh, Release, Sign in, Cancel, the printer list, shares and QR codes all stop
  responding until the process dies.

`busy` also has no owner. `uploadAll` and the private `signIn` never check it but do overwrite it,
so the first concurrent operation to finish clears the flag for the other one. A refresh that hits
the gate is **dropped**, not deferred. Uploads have no `Job` handle and cannot be cancelled. Boot
makes 4–5 sequential round trips before the queue is live.

---

## 1. Hypothesis table

| # | Hypothesis | Verdict | Evidence |
|---|---|---|---|
| H1 | An exception inside a busy-setting coroutine leaves `busy` set (or crashes) | **Confirmed** | No `try/finally` in `connect` :528, `signIn` :572, `refresh` :681, `loadMoreJobs` :826, `uploadAll` :927, `loadDevices` :1014, `resolveDeviceToken` :1089, `releaseSelected` :1237, `deleteJobs` :1493. Scope :271 has no handler. Throw sites: `PharosClient.kt:258`, `:357`. `executeRaw` :616 only catches `IOException` |
| H2 | Refresh requests are dropped while anything else is busy | **Confirmed** | `refresh()` :677 returns early. Pull-to-refresh during `loadDevices`, a release or finishing is lost. No pending flag |
| H3 | `busy` is clobbered by concurrent operations | **Confirmed** | `uploadAll` :877 gates on `upload` only and writes `busy` :924/:947/:994. Private `signIn` :569 has no gate (reached from `trustPendingCertificate` :1655 and `boot` :504). The first to finish writes `busy = null` |
| H4 | Upload cannot be cancelled, and a stall freezes the app for up to 600 s | **Confirmed** | `uploadAll` keeps no `Job`. Upload client `writeTimeout(600)`/`callTimeout(0)` (`HttpFactory.kt:105-107`). `busy` stays set throughout, so every gate is closed |
| H5 | Upload cancellation would not reach OkHttp | **Refuted** | `PharosClient.kt:712-715` `await` calls `invokeOnCancellation { call.cancel() }`, so cancelling the Job aborts the socket |
| H6 | Background watchers spin forever on a stuck `busy` | **Confirmed** | `watchQueueChanges` :302 and `pollReleaseHistory` :340 wait in unbounded `while (busy != null) delay(...)` loops |
| H7 | `watchAnalysis` burns its 60 s budget without reading | **Confirmed** | `spent += AnalysisPollMs` at :806 runs before the `busy` skip at :810. A 60 s upload or batch uses the whole budget. A failed `refresh` cancels the watcher at :680 and never restarts it (only `applyJobsPage` does) |
| H8 | Boot and sign-in are needlessly serial | **Confirmed** | boot: `restore` → `loadAsync` → `logon` → `settings` (:629) → `printJobs` → `refreshUser` (:704). `connect`: `probe` then `settings` hit the same endpoint twice in a row (:529, :533) |
| H9 | Disk and keystore work runs on Main | **Confirmed (P2)** | Scope uses `Dispatchers.Main.immediate`. `saveCredentials` :627, `loadReleaseHistory` :647 (encrypted read + JSON decode), `cachedDevicesJson` encode of up to 2000 devices :1046, `saveReleaseHistory` :323 |
| H10 | Sign-out can let an old response restore the account | **Refuted** | :1618-1625 swaps the scope, then `cancelAndJoin`s the old one and both watchers before it resets state |
| H11 | A snapshot write can corrupt the cache | **Refuted** | `SnapshotCache.save` writes temp then renames inside `runCatching`. `load` falls back to `null` |
| H12 | Release can leave `releasing = true` for good | **Confirmed** | `releaseSelected` :1234 sets it. An exception from `JobOperationResult.from`, `record()` → `saveReleaseHistory()` (keystore) or `noteDeviceUsed` skips both resets. `clearReleaseHistory` :327 then refuses as well |
| H13 | Global `failure` is overwritten by background reads | **Confirmed (P2)** | `loadDevices` :1031, `previewCost` :1602, `documentFor` :1076 and `loadMoreJobs` :841 all write the global failure slot, which is shared with the TLS trust prompt |

---

## 2. The 15 silent `busy` gates

"Silent" means the call returns, or the control is disabled, without any message. The user sees a
tap do nothing.

| # | Location | Gate | UI action that hits it | What the user sees when it is closed |
|---|---|---|---|---|
| G1 | `Session.connect` :518 | `busy != null → return` (after it has already cancelled the watchers :516-517) | **Connect** button / IME *Go* (`AuthScreens.kt:156,162`) | Button greyed out with the label "Contacting…" even when the busy op is something else |
| G2 | `Session.signIn(public)` :553 | `busy != null → return` | **Sign in** button / IME *Done* (`AuthScreens.kt:385,405`) | Button greyed out with the label "Signing in…" while, for example, "Restoring session" is still running |
| G3 | `Session.refresh` :677 | `busy != null → return` (**request dropped**) | Pull-to-refresh, top-bar refresh arrow, Account pull (`AccountScreen.kt:171`), the notification-driven refresh, the post-cancellation refresh :420 | Spinner shows briefly because `isRefreshing = busy != null`, but nothing new is fetched |
| G4 | `Session.loadMoreJobs` :824 | `busy != null → return` | Scrolling to the end of the queue (auto-paging) | The list stops at 50 and never loads more |
| G5 | `Session.loadDevices` :1012 | `busy != null → return` | Opening **Choose printer** / Retry on the printer list (`ReleaseScreen.kt:473`) | Shows "Loading printers"/the busy label from another op, with an empty or stale list |
| G6 | `Session.resolveDeviceToken` :1088 | `busy != null → return` | **Look up code** / QR scan result | The code is ignored and the picker stays as it was |
| G7 | `Session.releaseSelected` :1218 | `busy != null \|\| releasing → return` | **Release** button (`ReleaseScreen.kt:1046`) | Disabled, which happens on every queue refresh or long-poll tick |
| G8 | `Session.applyFinishing` :1360 | `busy != null → return false` | Print-options **Apply** (`JobsScreen.kt:361-364`, `ReleaseScreen.kt:857`) | The dialog stays open and nothing happens |
| G9 | `Session.deleteJobs` :1487 | `busy != null → return` | **Cancel job(s)** confirm (`JobsScreen.kt:348`), overflow "Cancel print jobs" (`QueueScaffold.kt:500`) | Disabled menu item or confirm button |
| G10 | `Session.attemptReleaseCancellation` :396 | `busy != null → return` | Released Jobs **Cancel** (`ReleasedJobsScreen.kt:51`) | The button is hidden or disabled |
| G11 | `Session.watchAnalysis` :810 | `busy != null → continue` (budget still spent) | None directly. This is the "still counting pages…" auto-update after upload | The price never appears without a manual pull |
| G12 | `Session.watchQueueChanges` :302 | `while (busy != null \|\| upload != null) delay(500)` | None directly. This is the server push → auto-refresh | The queue stops reacting to server changes (and spins forever if `busy` is stuck) |
| G13 | `Session.pollReleaseHistory` :340 | `while (busy != null) delay(250)` | None directly. This is the receipt-charge follow-up after Release | The receipt stays "awaiting charge" until the 60 s timeout |
| G14 | `MainActivity` LaunchedEffect :114 | `busy == null` required | **Share → Mason Print** and **QR deep link** | Shared files or the code wait with no indication of what they are waiting for |
| G15 | `MainActivity.submit` :235 | `busy != null → return@launch` after the providers were opened | Share/picker hand-off racing a refresh | Opened sources are discarded and re-opened later, or never if `busy` is stuck |

UI controls disabled by `busy` without a reason: `ReleaseScreen.kt:960` "Change printer" and
`QueueScaffold.kt:562` "Release selected". `QueueScaffold.kt:205` treats every busy op as
"refreshing".

---

## 3. Findings

Severity: P0 = crash, data loss or permanent lockout. P1 = feature broken or blocked for a long time
in normal use. P2 = degraded or confusing.

### S-01 (P0) — No `try/finally` and no `CoroutineExceptionHandler`. An exception crashes the app or locks every gate

* **Where:** `Session.kt:271` (scope), :528, :572, :681, :826, :927, :1014, :1089, :1237, :1493. Throw sites:
  `PharosClient.kt:258` (`nextPage`: `r.body.orEmpty().toJsonObject()` unguarded), `:357` (`devices`, same),
  `:616` (only `IOException` is mapped, so a `SecurityException`/`IllegalStateException` from a revoked
  content URI inside `UploadSource.toRequestBody` propagates), `Session.kt:323`/`:1232` (keystore
  write inside `record()`).
* **Symptom:** A captive portal that answers `nextPage` with HTML (200) makes the app crash on
  refresh or load-more. With a handler but no `finally`, every button in G1–G15 stays dead until a
  force-stop.
* **Cause:** `busy` is cleared inline in each branch, not in `finally`. `scope` is
  `SupervisorJob() + Dispatchers.Main.immediate` with no handler.
* **Patch (transport side, `PharosClient.kt`):**

```kotlin
    /** Follows `NextPageLink` verbatim — the server puts its own query string in it. */
    suspend fun nextPage(target: PharosTarget, page: Page<*>): ApiResult<Page<PrintJob>> {
        val url = target.resolve(page.absoluteNextPage)
            ?: return ApiResult.Err(PharosFailure.NotFound(page.absoluteNextPage ?: "no NextPageLink"))
        return execute(target, url).let { r ->
            when (r) {
                is ApiResult.Err -> r
                is ApiResult.Ok -> {
                    val obj = runCatching { r.body.orEmpty().toJsonObject() }.getOrNull()
                        ?: return ApiResult.Err(PharosFailure.Server(PharosError.from(r.status, r.body.orEmpty())))
                    ApiResult.Ok(Page.from(obj, PrintJob::from), r.status, r.body)
                }
            }
        }
    }

    suspend fun devices(target: PharosTarget, skip: Int = 0, pageSize: Int = 200): ApiResult<Page<Device>> {
        val url = target.apiPath("devices").newBuilder()
            .addQueryParameter("Skip", skip.toString())
            .addQueryParameter("PageSize", pageSize.toString())
            .build()
        return execute(target, url).let { r ->
            when (r) {
                is ApiResult.Err -> r
                is ApiResult.Ok -> {
                    val obj = runCatching { r.body.orEmpty().toJsonObject() }.getOrNull()
                        ?: return ApiResult.Err(PharosFailure.Server(PharosError.from(r.status, r.body.orEmpty())))
                    ApiResult.Ok(Page.from(obj, Device::from), r.status, r.body)
                }
            }
        }
    }

    private suspend fun executeRaw(
        client: OkHttpClient,
        url: HttpUrl,
        method: String,
        body: RequestBody?,
        authHeader: String?,
        upload: Boolean,
    ): RawResponse = try {
        val builder = Request.Builder().url(url)
        if (authHeader != null) {
            builder.header("Authorization", authHeader)
            builder.header("X-Authorization", authHeader)
        }
        builder.method(method, body)
        val response = client.await(builder.build())
        withContext(Dispatchers.IO) { response.use {
            RawResponse(
                status = it.code,
                body = if (method == "HEAD") null else runCatching { it.body.string() }.getOrNull(),
                headers = it.headers.map { (k, v) -> k to v },
            )
        } }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw e.toPharosFailureException(upload)
    } catch (e: RuntimeException) {
        // A revoked content URI (SecurityException), a provider that closed its pipe
        // (IllegalStateException), or a malformed header must become an answer, not a crash.
        throw PharosTransportException(PharosFailure.Unknown(e))
    }
```

  `JobOperationResult.from(r.body)` (:342) and `CostEstimate.from` (:316) should get the same
  `runCatching { … }.getOrElse { return ApiResult.Err(PharosFailure.Server(PharosError.from(r.status, r.body.orEmpty()))) }`
  guard.
* **Patch (Session side):** all launchers go through `launchOp`/`runOp` (§4.2), which clears the
  op in `finally`, plus a scope-level `CoroutineExceptionHandler` as the last line of defence:

```kotlin
    private val crashGuard = CoroutineExceptionHandler { _, error ->
        MpLog.warn("session", "uncaught ${error::class.java.simpleName}: ${error.message}")
        // Never leave a lock behind: an uncaught error means the op that set it is gone.
        _state.update { it.copy(ops = emptyMap(), releasing = false, updatingFinishing = false,
            failure = it.failure ?: PharosFailure.Unknown(error as? Exception ?: RuntimeException(error))) }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashGuard)

    private var scope = newScope()
```

  and in `signOut()` replace `scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`
  with `scope = newScope()`.

### S-02 (P0) — `releaseSelected` can leave `releasing = true` and `busy` set for good

* **Where:** `Session.kt:1234-1316`.
* **Symptom:** After one bad release response (an unparseable body, or a keystore failure in
  `saveReleaseHistory`), Release is disabled for the rest of the process and Clear history refuses.
* **Cause:** Both flags are reset only inside the two `when` branches.
* **Patch:**

```kotlin
    fun releaseSelected(jobs: List<PrintJob>) {
        val target = graph.target ?: return
        val device = _state.value.selectedDevice
        val costCenter = _state.value.costCenter
        if (jobs.isEmpty() || jobs.any { !it.pending } || device == null) return
        if (!admit(Op.Release)) return
        val names = jobs.associate { it.location to (it.name ?: it.location.substringAfterLast('/')) }
        val before = _state.value.balanceText
        val intent = _state.value.fundingLabel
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
            runCatching { saveReleaseHistory() }
                .onFailure { MpLog.warn("release", "receipt not persisted: ${it.message}") }
        }
        fun transportOutcome(failure: PharosFailure) = ReleaseOutcome(
            printer = printer,
            fundingIntent = intent,
            requested = jobs.size,
            released = emptyList(),
            refused = jobs.map { j -> RefusedJob(names[j.location] ?: j.location, null, null) },
            balanceBefore = before,
            balanceAfter = before,
            transport = failure,
        )
        _state.update { it.copy(releasing = true) }
        record(emptySet())
        launchOp(Op.Release, "Releasing ${jobs.size} job(s)", onError = { error ->
            _state.update { it.copy(outcome = transportOutcome(PharosFailure.Unknown(error))) }
        }) {
            try {
                val body = PrintRequests.release(jobs, device.location, _state.value.user?.cardId, costCenterCode = costCenter)
                when (val result = graph.api.release(target, body)) {
                    is ApiResult.Err -> {
                        record(emptySet())
                        _state.update { it.copy(outcome = transportOutcome(result.failure)) }
                    }

                    is ApiResult.Ok -> {
                        val op = result.value
                        val failedLocations = op.failures.mapNotNull { r -> r.strIn("Location", "JobLocation") }.toSet()
                        val refused = op.failures.map { row ->
                            val loc = row.strIn("Location", "JobLocation")
                            RefusedJob(
                                name = names[loc] ?: loc?.substringAfterLast('/').orEmpty().ifBlank { "A job" },
                                reason = cleanSentence(row.strIn("UserMessage", "Message")?.htmlUnescaped()),
                                status = (row.dbl("Status") ?: row.dbl("StatusCode"))?.toInt(),
                            )
                        }
                        val moved = op.actedLocations.filter { it !in failedLocations }
                        record(moved.toSet(), failedLocations)
                        val after = op.updatedUser?.let { u ->
                            _state.value.capabilities?.formats?.money(u.balance?.amount ?: u.balance?.total)
                        } ?: before
                        val account = _state.value.user?.accountKey ?: graph.prefs.lastAccount
                        if (moved.isNotEmpty() && account != null) {
                            runCatching { graph.prefs.noteDeviceUsed(account, device.location) }
                        }
                        _state.update {
                            it.copy(
                                user = op.updatedUser ?: it.user,
                                selection = emptySet(),
                                recentDevices = account?.let { a -> graph.prefs.recentDevicesFor(a) } ?: it.recentDevices,
                                outcome = ReleaseOutcome(
                                    printer = printer,
                                    fundingIntent = intent,
                                    requested = jobs.size,
                                    released = moved,
                                    releasedNames = names,
                                    refused = refused,
                                    balanceBefore = before,
                                    balanceAfter = after,
                                ),
                                notice = if (refused.isEmpty() && moved.isNotEmpty()) {
                                    "Released ${moved.size} job(s) at $printer"
                                } else {
                                    null
                                },
                            )
                        }
                    }
                }
            } finally {
                _state.update { it.copy(releasing = false) }
            }
            refresh() // never dropped: coalesced (§4.3); also runs after a transport timeout
        }
    }
```

### S-03 (P1) — A refresh that hits the gate is dropped, not deferred

* **Where:** `Session.kt:675-736`.
* **Symptom:** Pulling to refresh while the printer list loads, while finishing is being verified,
  or during a receipt cancellation does nothing. A push notification that arrives during a release
  waits, then calls `refresh()` again, which may be dropped again. After a release that ended with a
  transport error, nothing refreshes at all (the `Err` branch :1240 never calls `refresh()`).
* **Cause:** `if (busy != null) return`, with no pending flag and no single-flight Job.
* **Patch:** replace `refresh` with the coalesced version in §4.3. Remove the `busy` waits from
  `watchQueueChanges` :302 (the coalescer absorbs bursts):

```kotlin
    suspend fun watchQueueChanges() {
        val target = graph.target ?: return
        val account = _state.value.user?.accountKey ?: return
        val watcher = kotlinx.coroutines.currentCoroutineContext().job
        notificationJob?.cancelAndJoin()
        notificationJob = watcher
        try {
            graph.api.watchQueueChanges(target) {
                delay(700)
                // No busy-wait: refresh() is coalesced, so a change during an upload or release is
                // queued and runs once that work's own refresh lands.
                if (_state.value.signedIn && graph.target === target && _state.value.user?.accountKey == account) refresh()
            }
        } finally {
            if (notificationJob === watcher) notificationJob = null
        }
    }
```

### S-04 (P1) — `busy` has no owner, so concurrent operations clobber each other

* **Where:** `uploadAll` :877/:924/:947/:994 (never checks `busy`). Private `signIn` :569/:573 (no
  gate). `trustPendingCertificate` :1655. `applyFinishing` finally :1478 (`busy = null`
  unconditionally).
* **Symptom:** A share arriving during a refresh starts an upload. The refresh finishes and
  writes `busy = null` while the upload continues, which re-enables gates mid-upload. The reverse
  also happens: the finishing `finally` clears an upload's label. Tapping Trust on the certificate
  prompt during a refresh runs a second `logon` in parallel.
* **Cause:** One `String?` written by every op and cleared by whichever op finishes first.
* **Patch:** replace `busy: String?` with an op map (§4.1). Each op only removes its own key.
  Add a private `signIn` single-flight:

```kotlin
    private var signInJob: Job? = null

    private fun signIn(target: PharosTarget, creds: Credentials, announce: Boolean) {
        notificationJob?.cancel()
        receiptWatcher?.cancel()
        // One logon at a time: a newer request (Trust tapped, the user re-typing) supersedes the old.
        signInJob?.cancel()
        refreshJob?.cancel()
        signInJob = launchOp(Op.SignIn, if (announce) "Signing in" else "Restoring session", force = true) {
            _state.update { it.copy(phase = Phase.Working, failure = null) }
            signInBody(target, creds, announce)   // body of the current :574-:666, minus every `busy = …`
        }
    }
```

### S-05 (P1) — Upload cannot be cancelled and holds every gate while it runs

* **Where:** `Session.kt:875-1007`. `HttpFactory.kt:105-107` (600 s write timeout, no call timeout).
* **Symptom:** On a stalled Wi-Fi link the progress bar freezes and Release, Refresh, printer
  lookup and Cancel are all disabled for up to 10 minutes. The only way out is force-stop.
* **Cause:** No `Job` is retained. The upload writes `busy`. There is no `cancelUpload()`.
* **Patch:** §4.4 (Job handle, `cancelUpload()`, `NonCancellable` summary, upload no longer
  sets `busy`). A stall watchdog belongs in `PharosClient.upload` and is covered by the upload-ux
  report (#30). The Session side only needs to treat a `PharosFailure.Timeout` from the watchdog
  like any other `stopsBatch` failure, which it already does.

### S-06 (P1) — `watchAnalysis` spends its budget while skipping, and is not restarted after a failed refresh

* **Where:** `Session.kt:800-819`, :680.
* **Symptom:** After a multi-file upload longer than 60 s, "still counting pages" never turns into
  a price. After one failed refresh, the auto-price watcher is gone until the next successful
  refresh.
* **Cause:** `spent += AnalysisPollMs` runs before `if (busy != null) continue`. `refresh()`
  cancels the watcher and only `applyJobsPage` restarts it.
* **Patch:**

```kotlin
    private fun watchAnalysis() {
        if (analysisWatcher?.isActive == true) return
        analysisWatcher = scope.launch {
            var spent = 0L
            while (isActive && spent < AnalysisPollBudgetMs && _state.value.jobs.any { stillAwaitsCosting(it) }) {
                delay(AnalysisPollMs)
                val target = graph.target ?: return@launch
                // A deliberate refresh or an upload owns the queue read: wait for it, but do not
                // charge the wait against the budget — the budget is for reads, not for patience.
                if (refreshJob?.isActive == true || _state.value.upload != null) continue
                spent += AnalysisPollMs
                when (val jobs = readLoadedQueue(target)) {
                    is ApiResult.Ok -> applyJobsPage(jobs.value, restartWatcher = false)
                    is ApiResult.Err -> _state.update { it.copy(stale = it.jobs.isNotEmpty()) }
                }
            }
        }
    }

    private fun applyJobsPage(page: Page<PrintJob>, restartWatcher: Boolean = true) {
        savedJobsPage = page
        _state.update {
            it.copy(
                jobs = page.items.distinctBy { it.location },
                selection = it.selection.intersect(page.items.map { job -> job.location }.toSet()),
                jobsCount = page.count,
                nextJobsPage = if (page.hasMoreAfter(page.items.size)) page else null,
                loadedAt = System.currentTimeMillis(),
                // A successful queue read clears a *read* failure; it must not clear the trust prompt.
                failure = it.failure?.takeIf { f -> f is PharosFailure.TlsNotTrusted },
                stale = false,
            )
        }
        if (restartWatcher) watchAnalysis()
    }
```

  The coalesced `refresh()` (§4.3) calls `watchAnalysis()` in its `finally`, so the watcher also
  restarts after a failed refresh.

### S-07 (P1) — Background watchers busy-wait without a bound

* **Where:** `watchQueueChanges` :302, `pollReleaseHistory` :340.
* **Symptom:** If `busy` sticks, these loops wake every 250–500 ms for the life of the foreground
  session, draining battery and never doing their work.
* **Cause:** `while (busy != null) delay(…)`.
* **Patch:** S-03 removes the first loop. For the second:

```kotlin
    suspend fun pollReleaseHistory() {
        val watcher = kotlinx.coroutines.currentCoroutineContext().job
        receiptWatcher?.cancelAndJoin()
        receiptWatcher = watcher
        try { withTimeoutOrNull(60_000) {
            for (pause in listOf(0L, 1_500L, 3_500L, 7_000L, 15_000L)) {
                delay(pause)
                // Only a release or sign-in in flight matters here; a refresh does not conflict with
                // a read of /transactions. Bounded by the outer 60 s timeout either way.
                while (Op.Release in _state.value.ops || Op.SignIn in _state.value.ops) delay(250)
                val now = System.currentTimeMillis()
                if (!_state.value.signedIn || _state.value.releaseHistory.none {
                        it.charge == null && it.requestedAt in (now - 120_000)..now
                    }) break
                checkReleaseHistory()
            }
        } } finally { if (receiptWatcher === watcher) receiptWatcher = null }
    }
```

### S-08 (P1) — Boot, sign-in and connect run sequentially

* **Where:** `boot` :450-506, `signIn` :572-667, `refresh` :684-704, `connect` :528-547.
* **Symptom:** A cold start on campus Wi-Fi waits for 4–5 round trips (logon → settings → jobs →
  [next pages] → user) before the queue is live and the gates open. Connect asks `/settings` twice.
* **Cause:** Independent requests are awaited one after the other.
* **Patch:** §4.5. Run `settings` in parallel with `logon`. Run `printJobs` and `refreshUser` in
  parallel inside a refresh (the first needs `userUri`, which `logon` has already captured). Connect
  makes one `settings?expanded` call and derives the probe from the same body.

### S-09 (P1) — Silent gates: rejected actions give no feedback

* **Where:** G1–G15.
* **Symptom:** A tap does nothing, with no message.
* **Cause:** `return` with no notice. UI `enabled = busy == null` gives no reason.
* **Patch:** `admit(op)` (§4.2) posts a notice naming the conflicting op. The UI keys on
  `state.blockingLabel` (only mutating ops) rather than `busy`:

```kotlin
    /** True if [op] may start now; otherwise says why, once, instead of ignoring the tap. */
    private fun admit(op: Op): Boolean {
        val s = _state.value
        if (op in s.ops) return false                       // same op already running: a double tap
        val blocker = s.ops.keys.firstOrNull { it in op.conflictsWith }
        if (blocker == null) return true
        _state.update { it.copy(notice = "Wait for \"${s.ops.getValue(blocker)}\" to finish.", noticeAction = null) }
        return false
    }
```

### S-10 (P1) — Background reads gate primary actions

* **Where:** `loadDevices` :1015, `refresh` :682, `loadMoreJobs` :827. UI `ReleaseScreen.kt:1046`,
  `QueueScaffold.kt:562`.
* **Symptom:** Release and Choose printer flicker to disabled on every refresh or long-poll tick.
  Opening the printer list blocks Release (this matches queue-release-ux #35).
* **Cause:** Reads and writes share one flag.
* **Patch:** §4.1. `Refresh`, `LoadMore`, `Devices` and `ResolveCode` have no conflicts with
  `Release`. Only `SignIn`, `Connect` and `SignOut` conflict with everything.

### S-11 (P2) — `connect` has side effects before its gate

* **Where:** `Session.kt:516-518`.
* **Symptom:** A Connect tap rejected by the gate still kills the notification watcher and the
  receipt poller.
* **Cause:** `cancel()` runs before `if (busy != null) return`.
* **Patch:**

```kotlin
    fun connect(input: String) {
        val target = PharosTarget.parse(input.trim())
        if (target == null) {
            _state.update { it.copy(failure = PharosFailure.NotAPharosServer("\"$input\" is not a hostname or URL")) }
            return
        }
        if (!admit(Op.Connect)) return
        notificationJob?.cancel()
        receiptWatcher?.cancel()
        refreshJob?.cancel()
        graph.useTarget(target)
        launchOp(Op.Connect, "Contacting ${target.displayHost}") {
            when (val result = graph.api.settings(target)) {   // one call: §4.5
                is ApiResult.Err -> _state.update { it.copy(failure = result.failure) }
                is ApiResult.Ok -> {
                    val doc = result.value
                    settings = doc
                    val version = graph.api.apiVersion ?: target.headerApiVersion
                    _state.update {
                        it.copy(
                            phase = Phase.SignedOut,
                            host = target.displayHost,
                            apiVersion = version ?: graph.prefs.lastApiVersion,
                            capabilities = doc.capabilities(version, null),
                            failure = null,
                        )
                    }
                }
            }
        }
    }
```

  Note: `probe()` adds a "this is Pharos" heuristic. If that has to stay, call
  `probe` and `settings` with `async` (§4.5) instead of dropping the probe.

### S-12 (P2) — Background reads write the global `failure` slot

* **Where:** `loadDevices` :1031, `loadMoreJobs` :841, `previewCost` :1602, `documentFor` :1076.
* **Symptom:** A failed printer-list or price read replaces the queue with a full failure card.
  It can also overwrite a pending `TlsNotTrusted` prompt, so the user can no longer approve the
  certificate.
* **Cause:** There is one shared `failure` field.
* **Patch:** give the reads their own slots and never overwrite a trust prompt:

```kotlin
    // AppState
    val devicesFailure: PharosFailure? = null,
    val loadMoreFailure: PharosFailure? = null,

    // Session
    private fun publishReadFailure(f: PharosFailure, slot: (AppState, PharosFailure) -> AppState) =
        _state.update { s ->
            if (f is PharosFailure.TlsNotTrusted) s.copy(failure = f)  // trust prompt is global by design
            else slot(s, f)
        }
    // loadDevices:  publishReadFailure(result.failure) { s, f -> s.copy(devicesFailure = f) }
    // loadMoreJobs: publishReadFailure(more.failure)   { s, f -> s.copy(loadMoreFailure = f) }
    // previewCost:  onResult(CostPreview(... failed = true, reason = null)) only; TLS goes global.
```

### S-13 (P2) — Disk and keystore I/O on `Dispatchers.Main.immediate`

* **Where:** `saveCredentials` :627, `loadReleaseHistory` :492/:647, `saveReleaseHistory` :323,
  `cachedDevicesJson` encode/write :1046, `cachedDevices()` decode in the constructor :285.
* **Symptom:** Jank or ANR risk on low-end phones, especially the 300-device JSON write and the
  EncryptedSharedPreferences reads.
* **Cause:** The whole scope runs on Main.
* **Patch:**

```kotlin
    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    // loadDevices:
    val json = io { runCatching { PharosJson.encodeToString(ListSerializer(Device.serializer()), all) }.getOrNull() }
    io { graph.prefs.cachedDevicesJson = json }
    // signIn Ok:
    io { if (creds.rememberMe) graph.secrets.saveCredentials(creds) else graph.secrets.forgetCredentialOnly() }
    val history = io { loadReleaseHistory(target.savedAddress, account) }
    // saveReleaseHistory becomes suspend and is called through io { … }
```

### S-14 (P2) — `signOut` silently does nothing without a target

* **Where:** `Session.kt:1612`.
* **Symptom:** Sign out from Diagnostics during Boot or Connect does nothing.
* **Cause:** `graph.target ?: return`.
* **Patch:**

```kotlin
    fun signOut() {
        if (Op.SignOut in _state.value.ops) return
        val target = graph.target
        val watcher = notificationJob; watcher?.cancel()
        val receipts = receiptWatcher; receipts?.cancel()
        val previous = scope
        scope = newScope()
        uploadJob = null; refreshJob = null; signInJob = null
        _state.update { it.copy(phase = Phase.Working, ops = mapOf(Op.SignOut to "Signing out"), user = null) }
        scope.launch {
            previous.coroutineContext.job.cancelAndJoin()
            watcher?.join()
            receipts?.join()
            if (target != null) withTimeoutOrNull(5_000) { graph.api.logout(target) }
            graph.forgetSession()
            forgetWebSession()
            settings = null
            savedJobsPage = null
            _state.value = AppState(
                phase = Phase.SignedOut,
                host = target?.displayHost ?: graph.prefs.host,
                apiVersion = graph.prefs.lastApiVersion,
                notice = "Signed out. This phone's session, cached queue, and release receipts were cleared.",
            )
        }
    }
```

  `AppRoot.kt:152` must switch from `state.busy == "Signing out"` to `Op.SignOut in state.ops`.

### S-15 (P2) — An `applyFinishing` failure leaves the dialog open with no message

* **Where:** `Session.kt:1360-1361` (`return false`). `JobsScreen.kt:364`.
* **Symptom:** Apply does nothing while a refresh runs.
* **Cause:** G8, plus `refresh` holding `busy`.
* **Patch:** with §4.1, `Refresh` does not conflict with `Finishing`, so G8 closes only during
  real mutations, and `admit()` explains why. Replace the gate line with:

```kotlin
        if (!before.signedIn || before.upload != null || before.updatingFinishing ||
            before.capabilities?.finishingUpdateAllowed == false) return false
        if (!admit(Op.Finishing)) return false
```

  and the `finally` at :1478 with `_state.update { it.copy(updatingFinishing = false) }`. `launchOp`
  removes the op key.

---

## 4. Redesign sketch

### 4.1 Split `busy` into independent ops

```kotlin
/** Every piece of work that used to share `busy`. Each owns exactly one key in [AppState.ops]. */
enum class Op(val blocking: Boolean) {
    Connect(true), SignIn(true), SignOut(true),
    Release(true), Finishing(true), Delete(true), CancelRelease(true),
    Refresh(false), LoadMore(false), Devices(false), ResolveCode(false);

    /** Ops that must not run at the same time as this one. Reads conflict only with session changes. */
    val conflictsWith: Set<Op> get() = when (this) {
        Connect, SignIn, SignOut -> Op.values().toSet() - this
        Release, Finishing, Delete, CancelRelease -> setOf(Connect, SignIn, SignOut, Release, Finishing, Delete, CancelRelease)
        Refresh, LoadMore, Devices, ResolveCode -> setOf(Connect, SignIn, SignOut)
    }
}

data class AppState(
    // ... unchanged fields ...
    /** Work in flight, with its user-facing label. Replaces the single `busy: String?`. */
    val ops: Map<Op, String> = emptyMap(),
    // ... unchanged fields ...
) {
    /** Compatibility: the label of the first *blocking* op, for strips and spinners. */
    val busy: String? get() = ops.entries.firstOrNull { it.key.blocking }?.value
    /** Only what should disable mutating buttons. Background reads never appear here. */
    val blockingLabel: String? get() = busy
    val refreshing: Boolean get() = Op.Refresh in ops
    val loadingDevices: Boolean get() = Op.Devices in ops
    val loadingMore: Boolean get() = Op.LoadMore in ops
    val resolvingCode: Boolean get() = Op.ResolveCode in ops
    // ... existing members ...
}
```

UI changes: `QueueScaffold.kt:205` should use `state.refreshing`. `ReleaseScreen.kt:473` should
use `state.loadingDevices`. `AccountScreen.kt:171` should use `state.refreshing`. All
`enabled = state.busy == null` checks keep compiling and now mean "no blocking op", so refresh,
long-poll and device loads no longer disable Release. `MainActivity.kt:114/235` should use
`state.blockingLabel == null`.

### 4.2 `launchOp` / `runOp` helpers (try/finally plus CoroutineExceptionHandler)

```kotlin
    private val crashGuard = CoroutineExceptionHandler { _, error ->
        MpLog.warn("session", "uncaught ${error::class.java.simpleName}: ${error.message}")
        _state.update {
            it.copy(
                ops = emptyMap(), releasing = false, updatingFinishing = false, cancellingReleaseId = null,
                failure = it.failure ?: PharosFailure.Unknown(error as? Exception ?: RuntimeException(error)),
            )
        }
    }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashGuard)

    private var scope = newScope()

    /**
     * Reserve [op] synchronously (so a double tap cannot start two), then run [block] and release
     * the reservation in `finally` — whatever happens: success, ApiResult.Err, an exception, or
     * cancellation by sign-out. Returns null if [op] was refused.
     *
     * Exceptions are turned into a failure here rather than escaping to [crashGuard], so the op's
     * own [onError] can render something specific (Release builds a transport outcome).
     */
    private fun launchOp(
        op: Op,
        label: String,
        force: Boolean = false,
        onError: (Exception) -> Unit = { e -> _state.update { it.copy(failure = PharosFailure.Unknown(e)) } },
        block: suspend CoroutineScope.() -> Unit,
    ): Job? {
        if (!force && !admit(op)) return null
        _state.update { it.copy(ops = it.ops + (op to label)) }
        val job = scope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                MpLog.warn("session", "$op failed: ${e::class.java.simpleName}: ${e.message}")
                onError(e)
            } finally {
                _state.update { it.copy(ops = it.ops - op) }
            }
        }
        return job
    }

    /** The same contract for work already inside a coroutine (e.g. boot → sign-in). */
    private suspend fun <T> runOp(op: Op, label: String, block: suspend () -> T): T? {
        _state.update { it.copy(ops = it.ops + (op to label)) }
        return try {
            block()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            MpLog.warn("session", "$op failed: ${e::class.java.simpleName}: ${e.message}")
            _state.update { it.copy(failure = it.failure ?: PharosFailure.Unknown(e)) }
            null
        } finally {
            _state.update { it.copy(ops = it.ops - op) }
        }
    }

    private fun admit(op: Op): Boolean {
        val s = _state.value
        if (op in s.ops) return false
        val blocker = s.ops.keys.firstOrNull { it in op.conflictsWith } ?: return true
        _state.update { it.copy(notice = "Wait for \"${s.ops.getValue(blocker)}\" to finish.", noticeAction = null) }
        return false
    }
```

Conversions (every `busy = …` assignment is deleted from the bodies):

```kotlin
    fun loadMoreJobs() {
        val target = graph.target ?: return
        if (_state.value.nextJobsPage == null) return
        val page = savedJobsPage?.takeIf { it.hasMoreAfter(_state.value.jobs.size) } ?: return
        launchOp(Op.LoadMore, "Loading more jobs") {
            when (val more = graph.api.nextPage(target, page)) {
                is ApiResult.Ok -> {
                    savedJobsPage = more.value
                    _state.update {
                        val merged = (it.jobs + more.value.items).distinctBy { j -> j.location }
                        it.copy(
                            jobs = merged,
                            nextJobsPage = if (merged.size > it.jobs.size && more.value.hasMoreAfter(merged.size)) more.value else null,
                            jobsCount = more.value.count ?: it.jobsCount,
                            loadMoreFailure = null,
                        )
                    }
                }
                is ApiResult.Err -> publishReadFailure(more.failure) { s, f -> s.copy(loadMoreFailure = f) }
            }
        }
    }

    fun loadDevices() {
        val target = graph.target ?: return
        launchOp(Op.Devices, "Finding printers") {
            val pageSize = 200
            val cap = 2_000
            val all = mutableListOf<Device>()
            var partial: PharosFailure? = null
            while (true) {
                when (val result = graph.api.devices(target, skip = all.size, pageSize = pageSize)) {
                    is ApiResult.Err -> {
                        if (all.isEmpty()) {
                            publishReadFailure(result.failure) { s, f -> s.copy(devicesFailure = f) }
                            return@launchOp
                        }
                        partial = result.failure
                        break
                    }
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
            val json = withContext(Dispatchers.IO) {
                runCatching { PharosJson.encodeToString(ListSerializer(Device.serializer()), all) }.getOrNull()
            }
            withContext(Dispatchers.IO) { graph.prefs.cachedDevicesJson = json }
            _state.update { it.copy(devices = all, devicesFailure = partial) }
        }
    }

    fun resolveDeviceToken(token: String) {
        val target = graph.target ?: return
        if (!_state.value.signedIn) return
        _state.update { it.copy(codeResolved = false) }
        launchOp(Op.ResolveCode, "Reading printer code") {
            when (val result = graph.api.deviceById(target, token)) {
                is ApiResult.Ok -> _state.update { it.copy(selectedDevice = result.value, codeResolved = true, failure = null) }
                is ApiResult.Err -> _state.update { it.copy(failure = result.failure) }
            }
        }
    }

    fun deleteJobs(jobs: List<PrintJob>) {
        val target = graph.target ?: return
        val before = _state.value
        if (!before.signedIn || before.upload != null) return
        val locations = jobs.map { it.location }.toSet()
        val pending = before.jobs.filter { it.pending && it.location in locations }
        if (pending.isEmpty()) return
        val attemptedAt = System.currentTimeMillis()
        launchOp(Op.Delete, "Cancelling print jobs") {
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
            refresh() // coalesced; runs after Delete's key is removed because refresh does not conflict with Delete
        }
    }

    fun attemptReleaseCancellation(receiptId: String) {
        val target = graph.target ?: return
        val key = activityKey() ?: return
        val before = _state.value
        val receipt = before.releaseHistory.firstOrNull { it.id == receiptId } ?: return
        if (!before.signedIn || before.upload != null || before.cancellingReleaseId != null ||
            !canAttemptCancellation(before.releaseHistory, receipt)) return
        if (!admit(Op.CancelRelease)) return
        val attemptedAt = System.currentTimeMillis()
        fun current() = graph.target === target && activityKey() == key && _state.value.signedIn
        fun record(result: ReleaseCancellation) {
            if (!current()) return
            _state.update { state -> state.copy(releaseHistory = state.releaseHistory.map {
                if (it.id == receiptId) it.copy(cancellation = result) else it
            }) }
            runCatching { saveReleaseHistory() }
        }
        _state.update { it.copy(cancellingReleaseId = receiptId) }
        record(ReleaseCancellation(CancelVerdict.Unconfirmed, "Cancellation requested; no acknowledgement received yet.", attemptedAt))
        launchOp(Op.CancelRelease, "Requesting cancellation", force = true,
            onError = { e -> record(unconfirmedCancellation(PharosFailure.Unknown(e), attemptedAt)) }) {
            try {
                when (val result = graph.api.deleteJobs(target, PrintRequests.deleteLocations(listOf(receipt.jobLocation)))) {
                    is ApiResult.Err -> record(unconfirmedCancellation(result.failure, attemptedAt))
                    is ApiResult.Ok -> record(cancellationVerdict(result.value, receipt.jobLocation, attemptedAt))
                }
            } finally {
                if (current()) _state.update { it.copy(cancellingReleaseId = null) }
            }
            if (current()) refresh()
        }
    }
```

(`force = true` on `CancelRelease` because `admit` already ran before the optimistic `record`.)

### 4.3 Coalesced refresh that never drops a request

```kotlin
    private var refreshJob: Job? = null
    /** Set when a refresh is asked for while one is running; the running one loops once more. */
    private var refreshAgain = false

    /**
     * Single-flight, never dropped. All access is on Main.immediate, so the two fields need no lock.
     * A request during a refresh sets [refreshAgain]; the running loop then reads once more, so N
     * requests during one read cost exactly one extra read, and the last state the user sees is
     * never older than their last pull.
     */
    fun refresh(jobsFirst: Boolean = false) {
        if (!_state.value.signedIn || graph.target == null) return
        if (refreshJob?.isActive == true) { refreshAgain = true; return }
        // Refresh only conflicts with session changes; those cancel refreshJob themselves.
        if (_state.value.ops.keys.any { it in Op.Refresh.conflictsWith }) { refreshAgain = true; return }
        analysisWatcher?.cancel()
        val job = launchOp(Op.Refresh, "Refreshing", force = true, onError = { e ->
            // A crash in parsing must look like a failed refresh: keep the list, mark it stale.
            _state.update { it.copy(stale = it.jobs.isNotEmpty(), failure = if (it.jobs.isEmpty()) PharosFailure.Unknown(e) else it.failure) }
        }) {
            try {
                do {
                    refreshAgain = false
                    val target = graph.target ?: break
                    if (!_state.value.signedIn) break
                    refreshOnce(target)
                } while (refreshAgain && isActive)
            } finally {
                watchAnalysis()  // restart the pricing watcher even when the read failed
            }
        }
        refreshJob = job
        job?.invokeOnCompletion {
            if (refreshJob === job) refreshJob = null
            // A request that arrived while a conflicting op ran (sign-in) is served now.
            if (refreshAgain && it == null) scope.launch { refresh() }
        }
    }

    /** One read of the queue and the user, in parallel when the user route is already known. */
    private suspend fun refreshOnce(target: PharosTarget) = kotlinx.coroutines.coroutineScope {
        // An offline cold start has no user route yet: that one read must come first.
        val restoredUser = if (target.userUri == null) graph.api.refreshUser(target, includeBalance = true) else null
        val jobsCall = async { readLoadedQueue(target) }
        val userCall = async { restoredUser ?: graph.api.refreshUser(target, includeBalance = true) }
        val jobs = jobsCall.await()
        when (jobs) {
            is ApiResult.Ok -> applyJobsPage(jobs.value, restartWatcher = false)
            is ApiResult.Err -> _state.update {
                val keepList = it.jobs.isNotEmpty()
                it.copy(failure = if (keepList) it.failure else jobs.failure, stale = keepList)
            }
        }
        val user = userCall.await()
        val doc = settings
        _state.update {
            val fresh = (user as? ApiResult.Ok)?.value
            it.copy(
                user = fresh ?: it.user,
                capabilities = doc?.capabilities(graph.api.apiVersion, fresh ?: it.user) ?: it.capabilities,
                stale = it.stale || (user is ApiResult.Err && it.user != null),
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

`jobsFirst` becomes redundant: the jobs result is applied as soon as it arrives, while the user
read runs at the same time. Keep the parameter for source compatibility.

### 4.4 Cancellable upload with a Job handle and `cancelUpload()`

```kotlin
    private var uploadJob: Job? = null

    /** User-initiated stop. The in-flight OkHttp call is cancelled via `invokeOnCancellation`. */
    fun cancelUpload() {
        uploadJob?.cancel(kotlinx.coroutines.CancellationException("Upload cancelled"))
    }

    fun uploadAll(sources: List<UploadSource>) {
        val target = graph.target ?: return
        if (sources.isEmpty() || uploadJob?.isActive == true || _state.value.upload != null || !_state.value.signedIn) return
        // Only session changes block an upload; a refresh or a release in progress does not.
        if (_state.value.ops.keys.any { it == Op.SignIn || it == Op.SignOut || it == Op.Connect }) {
            _state.update { it.copy(notice = "Wait for \"${_state.value.busy}\" to finish, then share again.") }
            return
        }
        val caps = _state.value.capabilities
        val limit = caps?.maxUploadBytes ?: settings?.maxUploadBytes
        if (caps != null && !caps.canUpload) {
            _state.update { it.copy(notice = caps.uploadBlockReason ?: "This account cannot upload documents") }
            return
        }
        val files = sources.map(PickedFile::of)
        val plan = planUpload(sources, limit)
        if (plan.nothingToSend) {
            _state.update {
                it.copy(
                    uploadFiles = files,
                    uploadIndex = 0,
                    uploadNotSent = files.map { f -> f.name },
                    uploadFailedFile = files.singleOrNull(),
                    uploadFailure = PharosFailure.TooLarge(limit, oversizeSentence(plan.overLimit, limit), locallyGated = true),
                    failure = null,
                )
            }
            return
        }
        plan.overLimit.forEach { MpLog.warn("upload", "${it.fileName} is over the published limit and will not be sent") }
        sources.filter { MimeTypes.forExtension(it.extension) == null }
            .forEach { MpLog.warn("upload", "extension .${it.extension} is not in the vendor allowlist") }

        val sending = plan.send
        // Reserve synchronously: `upload != null` is the upload's own lock. It no longer touches ops/busy.
        _state.update {
            it.copy(
                upload = UploadProgress(),
                uploadFraction = 0f,
                uploadFiles = files,
                uploadIndex = sources.indexOf(sending.first()) + 1,
                uploadNotSent = plan.overLimit.map { s -> s.fileName },
                uploadFailedFile = null,
                uploadFailure = null,
                failure = null,
            )
        }
        val sent = mutableListOf<String>()
        val refused = mutableListOf<String>()
        var lastFailure: PharosFailure? = null
        var failedFile: PickedFile? = null
        var stopIndex = -1
        var cancelled = false
        var attempted = 0

        uploadJob = scope.launch {
            try {
                val finishing = settings?.defaultFinishing() ?: FinishingPayload.from(null)
                val body = PrintRequests.metaData(finishing, _state.value.selectedDevice?.location)
                for ((position, source) in sending.withIndex()) {
                    attempted = position + 1
                    val progress = UploadProgress()
                    _state.update {
                        it.copy(
                            upload = progress,
                            uploadFraction = 0f,
                            uploadIndex = sources.indexOf(source) + 1,
                            uploadNotSent = plan.overLimit.map { s -> s.fileName } + refused,
                            uploadFailedFile = null,
                            failure = null,
                        )
                    }
                    val result = try {
                        graph.api.upload(target, source, body) { fraction ->
                            progress.set(fraction)
                            _state.update { it.copy(uploadFraction = fraction) }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // Defence in depth until PharosClient maps RuntimeException (S-01).
                        ApiResult.Err(PharosFailure.Unknown(e))
                    }
                    when (result) {
                        is ApiResult.Err -> {
                            refused += source.fileName
                            lastFailure = result.failure
                            failedFile = PickedFile.of(source)
                            if (result.failure.stopsBatch) { stopIndex = position; break }
                        }
                        is ApiResult.Ok -> sent += source.fileName
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                // The file in flight is *unconfirmed*: the server may have accepted it before the cancel.
                stopIndex = (attempted - 1).coerceAtLeast(0)
                sending.getOrNull(stopIndex)?.fileName?.let { if (it !in sent && it !in refused) refused += it }
                throw e
            } finally {
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    val notAttempted = if (stopIndex >= 0) sending.drop(stopIndex + 1).map { it.fileName } else emptyList()
                    val skippedForSize = plan.overLimit.map { it.fileName }
                    val summary = if (cancelled) {
                        "Upload cancelled. ${sent.size} of ${sending.size} sent" +
                            (if (refused.isNotEmpty()) "; check the queue for \"${refused.last()}\"." else ".")
                    } else batchSummary(sent, refused, skippedForSize, notAttempted)
                    _state.update {
                        it.copy(
                            upload = null,
                            uploadIndex = 0,
                            uploadNotSent = refused + skippedForSize + notAttempted,
                            uploadFailedFile = failedFile.takeIf { refused.size == 1 },
                            uploadFailure = when {
                                cancelled -> null
                                refused.isEmpty() -> if (plan.overLimit.isEmpty()) null else PharosFailure.TooLarge(limit, null, locallyGated = true)
                                else -> lastFailure
                            },
                            failure = (lastFailure as? PharosFailure.TlsNotTrusted) ?: it.failure,
                            notice = summary,
                            noticeAction = null,
                        )
                    }
                    uploadJob = null
                    if (lastFailure !is PharosFailure.TlsNotTrusted && _state.value.signedIn) refresh()
                }
            }
        }
    }
```

UI: the upload strip gets a **Cancel** button bound to `session.cancelUpload()` while
`state.upload != null`. `dismissUploadIssue` is unchanged.

### 4.5 Parallel boot and sign-in

```kotlin
    private fun boot() {
        scope.launch {
            // Cookie restore, stored credentials and the snapshot are independent disk reads.
            val restoreCookies = async(Dispatchers.IO) { graph.cookieJar.restore() }
            val credsCall = async(Dispatchers.IO) { graph.secrets.storedCredentials() }
            val snapshotCall = async { graph.snapshot.loadAsync() }
            val host = graph.prefs.host
            val target = host.takeIf { it.isNotBlank() }?.let { PharosTarget.parse(it) }
            if (target == null) {
                snapshotCall.cancel()
                _state.update { it.copy(phase = Phase.Connect) }
                return@launch
            }
            graph.useTarget(target)
            _state.update { it.copy(host = target.displayHost) }
            val creds = credsCall.await()
            val restored = snapshotCall.await()
            if (creds != null && restored != null && restored.snapshot.host == target.displayHost) {
                settings = restored.snapshot.settingsBody?.let { runCatching { SettingsDocument(it.toJsonObject()) }.getOrNull() }
                val history = restored.user?.let { u ->
                    withContext(Dispatchers.IO) { loadReleaseHistory(target.savedAddress, u.accountKey) }
                }.orEmpty()
                _state.update {
                    it.copy(
                        jobs = restored.jobsPage?.items.orEmpty(),
                        jobsCount = restored.jobsPage?.count,
                        nextJobsPage = null,
                        loadedAt = restored.snapshot.savedAt,
                        user = restored.user ?: it.user,
                        releaseHistory = history,
                        capabilities = restored.capabilities ?: it.capabilities,
                        apiVersion = restored.snapshot.apiVersion ?: it.apiVersion,
                        stale = true,
                    )
                }
            }
            restoreCookies.await()
            if (creds == null) {
                _state.update { it.copy(phase = Phase.SignedOut, host = target.displayHost) }
                return@launch
            }
            signIn(target, creds, announce = false)
        }
    }

    /** Body of the private signIn: logon and the anonymous settings read run concurrently. */
    private suspend fun signInBody(target: PharosTarget, creds: Credentials, announce: Boolean) = kotlinx.coroutines.coroutineScope {
        graph.api.credentials = creds
        // /settings is anonymous and does not depend on the logon; start it now unless cached.
        val settingsCall = if (settings == null) async { graph.api.settings(target).getOrNull() } else null
        when (val result = graph.api.logon(target, creds)) {
            is ApiResult.Err -> {
                val offline = result.failure is PharosFailure.Offline ||
                    (result.failure is PharosFailure.Timeout && !announce)
                if (!announce && offline && _state.value.jobs.isNotEmpty()) {
                    settingsCall?.cancel()
                    _state.update { it.copy(phase = Phase.Ready, failure = null, stale = true) }
                    return@coroutineScope
                }
                graph.api.credentials = null
                _state.update { it.copy(phase = Phase.SignedOut, failure = result.failure) }
                val doc = settingsCall?.await()
                if (doc != null) {
                    settings = doc
                    val version = graph.api.apiVersion ?: target.headerApiVersion
                    _state.update { it.copy(apiVersion = version ?: it.apiVersion, capabilities = doc.capabilities(version, null)) }
                }
            }

            is ApiResult.Ok -> {
                val account = result.value.accountKey
                // Keystore and prefs off the main thread, in parallel with the settings read.
                val persisted = async(Dispatchers.IO) {
                    if (creds.rememberMe) graph.secrets.saveCredentials(creds) else graph.secrets.forgetCredentialOnly()
                    graph.prefs.lastUserName = creds.username
                    graph.prefs.lastAccount = account
                    PerAccount(
                        costCenter = graph.prefs.costCenterFor(account),
                        favourites = graph.prefs.favouriteDevicesFor(account),
                        recents = graph.prefs.recentDevicesFor(account),
                        saved = graph.prefs.savedCostCentersFor(account),
                        history = loadReleaseHistory(target.savedAddress, account),
                    )
                }
                val doc = settings ?: settingsCall?.await()
                settings = doc
                val local = persisted.await()
                _state.update {
                    val same = it.user?.accountKey == account
                    it.copy(
                        phase = Phase.Ready,
                        user = result.value,
                        jobs = if (same) it.jobs else emptyList(),
                        selection = if (same) it.selection else emptySet(),
                        transactions = if (same) it.transactions else emptyList(),
                        outcome = null,
                        releaseHistory = local.history,
                        releaseTransactions = null,
                        releaseHistoryFailure = null,
                        checkingReleaseHistory = false,
                        costCenter = local.costCenter,
                        favouriteDevices = local.favourites,
                        recentDevices = local.recents,
                        savedCostCenters = local.saved,
                        apiVersion = graph.api.apiVersion ?: it.apiVersion,
                        capabilities = doc?.capabilities(graph.api.apiVersion, result.value),
                        failure = null,
                        notice = if (creds.rememberMe && !graph.secrets.encryptedAtRest)
                            "Signed in for this session. Secure storage is unavailable, so your password was not saved."
                        else if (announce) null else "Signed in as ${result.value.preferredName.ifBlank { creds.username }}",
                    )
                }
            }
        }
    }

    private data class PerAccount(
        val costCenter: String?,
        val favourites: Set<String>,
        val recents: List<String>,
        val saved: List<SavedCostCenter>,
        val history: List<ReleaseRecord>,
    )
```

The private `signIn` (S-04) wraps `signInBody` in `launchOp(Op.SignIn, …, force = true)`. When
that Job completes successfully it calls `refresh()`:

```kotlin
        signInJob?.invokeOnCompletion { cause ->
            if (cause == null && _state.value.signedIn) refresh(jobsFirst = true)
        }
```

Critical path after the change: `logon ‖ settings` → `printJobs ‖ refreshUser` gives **2 round-trip
depths** instead of 4–5. Connect drops from 2 sequential `/settings` calls to 1.

---

## 5. Tests to add (pair with research-tests #33)

1. `launchOp` clears its op after a thrown `IllegalStateException`, after `ApiResult.Err`, and after
   scope cancellation (use a `TestScope` and inject the dispatcher in place of `Main.immediate`).
2. 5× `refresh()` during one in-flight refresh gives exactly 2 `printJobs` calls, and the last one
   starts after the 5th request.
3. `cancelUpload()` mid-body: the MockWebServer sees the socket close, `upload == null`, the file in
   flight is listed in `uploadNotSent`, and `refresh()` runs once.
4. A refresh during `Op.Release` does not disable Release (`blockingLabel` unchanged).
5. HTML 200 on `nextPage`/`devices` gives `ApiResult.Err(Server)` with no crash and all ops clear.
6. `watchAnalysis` with an upload lasting 70 s still makes reads afterwards (budget not spent while
   skipping).
7. Boot with a 1 s `logon` and a 1 s `settings` reaches Ready in about 1 s, not 2.
