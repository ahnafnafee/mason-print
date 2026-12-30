# Mason Print audit: findings and fix plan

Date: 2026-12-30 · Tree: `main` at `1ab4cb8`, clean · OkHttp 5.3.2, coroutines 1.11.0, Compose BOM 2026.08.00, minSdk 26, targetSdk 36

This is the master plan. Six area reports sit beside it and hold every finding with its full patch:

| Report | Scope | Findings |
|---|---|---|
| [01-net-transport.md](01-net-transport.md) | OkHttp clients, timeouts, retries, failure mapping | F1–F15 |
| [02-session-state.md](02-session-state.md) | `Session.kt` state machine, the `busy` lock | S-01–S-15, redesign §4 |
| [03-login-ux.md](03-login-ux.md) | Launch, connect, sign-in, SSO, sign-out | L-01–L-19 |
| [04-upload-ux.md](04-upload-ux.md) | Picker/share → upload → queue → price | U1–U17 |
| [05-queue-release-ux.md](05-queue-release-ux.md) | Queue, printer picker, Confirm, Result, reloads | QR-01–QR-18 |
| [06-research-and-tests.md](06-research-and-tests.md) | Library research, test and CI gaps | §A, §B |

## What was verified and what was not

- **Verified by running code:** the root cause in §1.1 was reproduced with a unit test against the current tree, and the Phase 0 patch in §4 was applied, compiled and run. The reproduction passed and the full unit suite stayed green (268 tests, 0 failures). The patch was then reverted, so the tree contains only these documents.
- **Verified by reading source:** the OkHttp behaviour was read from `RealCall.kt` at tag `parent-5.3.2`.
- **Not verified:** every other patch in this plan and in the six reports is a proposal written against the code as read. None has been compiled. Nothing was tested on a device or against the GMU server. Treat line numbers as accurate for `1ab4cb8` only.

---

## 1. Why login and uploads get stuck

### 1.1 Any request that hits the 30 s limit never returns (F1, 06 §0)

`PharosClient.await()` (`data/net/PharosClient.kt:712-733`) ignores a failure when `call.isCanceled()` is true:

```kotlin
override fun onFailure(call: Call, e: IOException) {
    if (cont.isCancelled || call.isCanceled()) return   // :718
    cont.resumeWith(Result.failure(e))
}
```

OkHttp implements `callTimeout` by cancelling the call itself. In 5.3.2's `RealCall`, `timedOut()` calls `this@RealCall.cancel()`, and the failure then arrives as `InterruptedIOException("timeout")`. So the guard treats every timeout as "the caller went away" and drops it. The coroutine was never cancelled, so it waits forever.

The API client sets `callTimeout`, `connectTimeout` and `readTimeout` all to 30 s (`HttpFactory.kt:55-57`). The call timer starts first, so against a server or network that accepts the connection and then goes quiet, it is always the one that fires.

What follows from one hung request:

- `Session` set `busy` before the call and clears it only when the call returns. It never returns.
- `signIn`, `connect`, `refresh`, `loadDevices`, `resolveDeviceToken`, release, delete and print options all return silently when `busy != null`. Every later tap does nothing.
- `Session` is app-scoped, so leaving and reopening the app does not help. Only a force-stop or Sign out clears it.

This is a captive portal, a Wi-Fi network with no upstream, a stale socket after switching networks, or a slow server. It matches "login gets stuck" exactly.

### 1.2 Uploads have no stall limit and no way out (F4, U5, U6)

- The upload client uses `writeTimeout(600 s)`, `readTimeout(120 s)` and `callTimeout(0)` (`HttpFactory.kt:104-108`). OkHttp applies the write timeout per write, not to the whole body. So 600 s does not give big files more time. It means a dead connection shows a frozen bar for ten minutes.
- After the bar reaches 100% the app can wait another 120 s with no explanation.
- There is no Cancel. `uploadAll` keeps no `Job` handle (`Session.kt:927`).
- `busy` is held for the whole batch, so the rest of the app is locked for that time.
- There is no foreground service, so Android can freeze or kill the upload when the user switches apps to find the next file (U8).

### 1.3 Crashes that look like "stuck" (F5, F11, U1, U2, S-01)

`Session`'s scope is `SupervisorJob() + Dispatchers.Main.immediate` with no exception handler (`Session.kt:271`), and almost no launcher has `try/finally`. Four known ways to throw into it:

| Trigger | Where | Result |
|---|---|---|
| Non-JSON 200 body (captive portal, proxy or IIS error page) | `PharosClient.kt:258, 357, 377, 437` (`nextPage`, `devices`, `deviceById`, `transactions`) | App closes when opening the printer picker, scanning a code, paging the queue or opening Account |
| File name with non-ASCII characters | `PharosClient.kt:288-292` (`Headers.headersOf`) | App closes when the upload starts |
| Revoked or expired `content://` grant (`SecurityException`) | `PharosTarget.kt:168`, inside `writeTo` on OkHttp's thread | OkHttp rethrows it on its own thread: process dies |
| Non-ASCII `Build.MODEL` in the User-Agent | `HttpFactory.kt:32-33` | Every request throws |

### 1.4 Why the app does not flow

| Symptom | Cause | Ref |
|---|---|---|
| Buttons grey out or ignore taps for no visible reason | One global `busy` is set by background reads too. 15 gates return silently | QR-01, S-09, 02 §2 |
| Coming back to the app locks the queue again | Every foreground restarts the long-poll, whose first act is a full refresh holding `busy` | QR-04 |
| On Confirm, the price and Release button flicker off every few seconds | The price effect is keyed on `List<PrintJob>`, and `PrintJob` includes `SubmissionTimeDelta`, which changes on every read | QR-02 |
| A release that times out can be sent again and charged twice | The error branch never re-reads the queue | QR-03 |
| A red error card stays forever and shows up on other screens | A successful refresh copies `failure = it.failure`. Preview and price errors write the same global slot | QR-05 |
| Pull-to-refresh spins by itself and snaps back when pulled | The indicator is bound to any `busy`. A refresh requested while busy is dropped | QR-07, S-03 |
| Cold start shows the server-entry screen saying "Contacting…" | `Phase.Working` leaves the router on its first route, Connect. The cached queue is loaded but not shown | L-01 |
| Typed username and password vanish | Form state is lost when Help, Print Center or the certificate screen opens | L-08 |
| A dropped connection asks the user to trust a certificate | Every `SSLException` maps to `TlsNotTrusted("", "unavailable")` | F6, L-05 |
| Scroll position, search text and tabs reset on every screen change | No `SaveableStateHolder` per route | QR-08 |
| Printer list reloads 300 devices on every visit | No TTL. Also blocked by `busy` | QR-09 |
| Duplicate jobs after a flaky upload; "failed" for a release that printed | OkHttp silently re-sends POSTs whose body is replayable | F3, U4 |
| "Sign in with Mason single sign-on" does not sign the app in | The WebView session is never adopted | L-06 |

### 1.5 Hypotheses that were checked and ruled out

- **IPv6 black-holing.** OkHttp 5 has fast fallback on by default and the app does not turn it off.
- **A dropped refresh after upload.** `busy` is cleared and `refresh()` called back to back on the main thread (`Session.kt:994, 1005`).
- **An expired cookie stranding the session.** The `PHAROS-USER` header goes on every authenticated request, so the server re-authenticates silently.
- **Sign-out letting an old response restore the account.** The old scope is cancelled and joined before state is reset (`Session.kt:1618-1631`).
- **Cookie persistence blocking requests.** Saves run on IO.

---

## 2. Design decisions

The reports overlap in three places and propose different shapes. The plan uses these.

1. **`busy` becomes an owned set of operations.** Use the `Op` map and `launchOp`/`runOp` helpers from 02 §4.1–4.2. They put the reservation, the `try/finally` and the exception handling in one place. Expose 05's names as computed properties (`refreshing`, `loadingDevices`, `resolvingCode`, `loadingMoreJobs`, `mutating`) so 05's UI patches apply unchanged. Refusals use 05's `gate()` wording, so a refused tap always says why.
   Rule: **reads never gate writes.**
2. **Refresh is single-flight and never dropped.** Use 02 §4.3 (`refreshJob` + `refreshAgain`) together with 05's `queueEpoch`, which discards a read that started before a write.
3. **Sign-in is a cancellable job.** Use 03's `AuthAttempt` and `cancelAuth()`, implemented on top of `Op.Connect`/`Op.SignIn` so there is one mechanism.
4. **`await()` fix.** Use the form in §4 below (resume whenever the continuation is active, close a late response). It was the one compiled and tested.
5. **Replay protection.** Make upload, release, PATCH and gateway bodies one-shot. 01 also sets `retryOnConnectionFailure(false)` on the upload client; I recommend leaving that `true`, because a one-shot body already blocks a re-send and `false` may also disable retrying a different address before anything is sent. This needs a check against OkHttp's route planner before it ships.
6. **Uploads in the background.** Start with a `dataSync` foreground service that keeps the existing in-process upload alive (04 §5). It needs a notification, the `FOREGROUND_SERVICE_DATA_SYNC` permission and a Play Console declaration. WorkManager is the fallback only if uploads must resume after process death; the dependency is in the version catalog but not in the app.

---

## 3. Phases

Each phase is shippable on its own. Sizes: S under half a day, M one to two days, L three or more.

| Phase | Goal | Items | Size |
|---|---|---|---|
| 0 | Nothing hangs forever | F1, F2 | S, **tested** |
| 1 | Nothing crashes; no double charge | F5, U1, U2/F11, F13, S-01 guard, F6/L-05, QR-03, F3/U4 | M |
| 2 | Uploads you can see, stop and retry | F4, U5, U6, U7, U3, U10, U11, U16 | M |
| 3 | Reads stop blocking; refresh behaves | QR-01, S-03/QR-04, QR-02, QR-05, QR-07, QR-09, S-06, S-07 | L |
| 4 | Login flows | L-01, L-02, L-03, L-04, L-08, L-10, L-11, L-12, L-15, S-08 | L |
| 5 | Flow and polish | QR-08, QR-18, QR-14, QR-13, QR-10, QR-06, QR-15, L-06, L-07, U9, U8, F7 | L |
| 6 | Tests and CI | 06 §B | M, runs alongside every phase |

Order inside phase 3 matters: land the `Op` map and `launchOp` (S-01, QR-01) first, then coalesced refresh, then the UI-only items.

---

## 4. Phase 0: nothing hangs forever

Applied, compiled and tested, then reverted. This is the exact diff.

```diff
--- a/app/src/main/java/dev/ahnafnafee/masonprint/data/net/PharosClient.kt
+++ b/app/src/main/java/dev/ahnafnafee/masonprint/data/net/PharosClient.kt
@@ -715,19 +715,14 @@ private suspend fun OkHttpClient.await(request: Request): Response =
         cont.invokeOnCancellation { call.cancel() }
         call.enqueue(object : Callback {
             override fun onFailure(call: Call, e: IOException) {
-                if (cont.isCancelled || call.isCanceled()) return
-                cont.resumeWith(Result.failure(e))
+                if (cont.isActive) cont.resumeWith(Result.failure(e))
             }

             override fun onResponse(call: Call, response: Response) {
                 // `resumeWith` is the non-internal way to settle a continuation from a callback;
                 // if the caller already went away, the response body has to be closed here or the
                 // connection is held until the idle timeout.
-                if (cont.isCancelled || call.isCanceled()) {
-                    response.close()
-                    return
-                }
-                cont.resumeWith(Result.success(response))
+                cont.resume(response) { _, late, _ -> late.close() }
             }
         })
     }
--- a/app/src/main/java/dev/ahnafnafee/masonprint/data/net/PharosFailure.kt
+++ b/app/src/main/java/dev/ahnafnafee/masonprint/data/net/PharosFailure.kt
@@ -109,7 +109,7 @@ fun IOException.toPharosFailure(writePhase: Boolean): PharosFailure {
     return when (this) {
-        is SocketTimeoutException -> PharosFailure.Timeout(writePhase)
+        is SocketTimeoutException, is java.io.InterruptedIOException -> PharosFailure.Timeout(writePhase)
         is UnknownHostException, is ConnectException, is SocketException -> PharosFailure.Offline
```

The second hunk matters because the timeout that now arrives is an `InterruptedIOException`, not a `SocketTimeoutException`. Without it the user would see "Something unexpected happened", and a silent restore on a dead network would throw away the cached queue (`Session.kt:584-589` only keeps it for `Offline` and `Timeout`).

New file `app/src/test/java/dev/ahnafnafee/masonprint/data/net/TransportTimeoutTest.kt`. It fails on `1ab4cb8` and passes with the diff above:

```kotlin
package dev.ahnafnafee.masonprint.data.net

import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class TransportTimeoutTest {
    @Test fun `a call that hits callTimeout returns a timeout to the caller`() = runBlocking {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) { runCatching { server.accept().use { Thread.sleep(10_000) } } }
            val http = OkHttpClient.Builder()
                .callTimeout(500, TimeUnit.MILLISECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val client = PharosClient(http, http)
            val target = PharosTarget.parse("http://127.0.0.1:${server.localPort}")!!
            val result = withTimeoutOrNull(4_000) { client.probe(target) }
            assertNotNull("probe never returned after OkHttp's callTimeout fired", result)
            assertEquals(PharosFailure.Timeout(writePhase = false), (result as ApiResult.Err).failure)
        }
    }
}
```

Also in this phase, untested: stagger the timeouts so the specific socket timeout normally fires first and the call timeout is only a backstop (`HttpFactory.kt:55-57`).

```kotlin
            .callTimeout(45, TimeUnit.SECONDS)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
```

Side effect to expect: `jobContent()` (PDF preview) shares this client, so a large preview on a slow link will now fail at 45 s where before it hung. Give it its own longer budget (F12).

---

## 5. Phase 1: nothing crashes, no double charge

### 5.1 Guard the four unguarded parsers (F5, S-01)

Add inside `PharosClient`:

```kotlin
private inline fun <T> ApiResult.Ok<List<Pair<String, String>>>.parsed(build: (JsonObject) -> T): ApiResult<T> {
    val malformed = ApiResult.Err(PharosFailure.Server(PharosError.from(status, body.orEmpty())), body)
    val obj = runCatching { body.orEmpty().toJsonObject() }.getOrNull() ?: return malformed
    return runCatching { build(obj) }.fold({ ApiResult.Ok(it, status, body) }, { malformed })
}
```

Then replace the `Ok` branch at each site:

```kotlin
// nextPage      :257   is ApiResult.Ok -> r.parsed { Page.from(it, PrintJob::from) }
// devices       :356   is ApiResult.Ok -> r.parsed { Page.from(it, Device::from) }
// deviceById    :376   is ApiResult.Ok -> r.parsed(Device::from)
// transactions  :436   is ApiResult.Ok -> r.parsed { Page.from(it, Transaction::from) }
```

06 also reports that `release` returns `Ok` for an HTML body (`JobOperationResult.from` tolerates it), so a captive portal can report a release that never happened. Require a parseable body there too. See 06 §B.6 test 5 and 01 F9.

### 5.2 Non-ASCII file names (U1)

`PharosClient.kt:283-295`. `addFormDataPart` encodes the name; `Headers.headersOf` rejects it.

```kotlin
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("MetaData", null, metaDataJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addFormDataPart("Content", source.fileName, source.toRequestBody(onProgress))
            .build()
```

Check on the wire that GMU still accepts the part headers this produces before shipping. 04 U1 has the fallback if it does not.

### 5.3 File-read errors must be `IOException`, and the body must not replay (U2, F11, F3)

`PharosTarget.kt:155-185`:

```kotlin
        // A POST that reached the server must never be re-sent behind the user's back.
        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            val total = if (sizeBytes > 0) sizeBytes else -1L
            var written = 0L
            var lastReport = 0L
            // OkHttp rethrows anything that is not an IOException on its own thread, which kills the app.
            val pfd = try {
                opener()
            } catch (e: IOException) {
                throw e
            } catch (e: RuntimeException) {
                throw IOException("The document can no longer be read (${e.javaClass.simpleName}).", e)
            }
            pfd.use {
                FileInputStream(it.fileDescriptor).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = try { input.read(buffer) } catch (e: RuntimeException) {
                            throw IOException("Reading the document failed (${e.javaClass.simpleName}).", e)
                        }
                        if (n < 0) break
                        sink.write(buffer, 0, n)
                        written += n
                        if (total > 0 && written - lastReport >= 256 * 1024) {
                            lastReport = written
                            onProgress((written.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            onProgress(1f)
        }
```

`mimeType.toMediaType()` in `contentType()` can throw too. Use `toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()`.

Release, PATCH and the gateway POST get the same protection: wrap their bodies in the existing `singleAttempt()` and send them on a fresh-connection client, as DELETE already is. Full patch in 01 F3 (patch 2), including the `gatewayStart` crash on a body-less POST.

### 5.4 Sanitise the User-Agent (F13)

`HttpFactory.kt:32-33`:

```kotlin
    val userAgent: String =
        "MasonPrint/${BuildConfig.VERSION_NAME} (Android ${android.os.Build.VERSION.RELEASE}; ${android.os.Build.MODEL})"
            .map { if (it in ' '..'~') it else '?' }.joinToString("")
```

### 5.5 A safety net on the scope (S-01)

Interim, until phase 3 replaces `busy`. This turns an unexpected throw into a visible failure and releases every lock. `Session.kt:271`:

```kotlin
    private val crashGuard = CoroutineExceptionHandler { _, error ->
        MpLog.warn("session", "uncaught ${error::class.java.simpleName}: ${error.message}")
        _state.update {
            it.copy(
                busy = null, releasing = false, updatingFinishing = false, cancellingReleaseId = null,
                upload = null, uploadIndex = 0,
                phase = if (it.phase == Phase.Working) (if (it.user != null) Phase.Ready else Phase.SignedOut) else it.phase,
                failure = it.failure ?: PharosFailure.Unknown(error),
            )
        }
    }
    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashGuard)
    private var scope = newScope()
```

Use `newScope()` in `signOut()` (`:1619`) as well. Do not ship the handler without the state reset: a handler alone converts today's crashes into permanent lock-ups.

### 5.6 A broken TLS connection is not a certificate question (F6, L-05)

Add `data class TlsFailed(val summary: String, val detail: String?) : PharosFailure`. In `toPharosFailure`, map `SSLPeerUnverifiedException` and `SSLHandshakeException` to `TlsFailed`, and any other `SSLException` to `Offline`. Only `UntrustedCertificateException`, which is already unwrapped first, stays a trust prompt. Refuse blank approvals in `trustPendingCertificate()`:

```kotlin
        val failure = _state.value.failure as? PharosFailure.TlsNotTrusted ?: return
        if (failure.host.isBlank() || failure.fingerprint.isBlank() || failure.fingerprint == "unavailable") return
```

The new type needs branches in `FailureText.kt` and `UploadBatch.stopsBatch`, and a one-time purge of stored junk approvals. All in 01 F6.

### 5.7 A release with no answer must re-read the queue (QR-03)

`Session.kt:1240-1262`. The `Err` branch sets the outcome and stops. Add a refresh after it, so jobs that did release leave the pending list before the user can tap Release again:

```kotlin
                is ApiResult.Err -> {
                    record(emptySet())
                    // ... existing state update unchanged ...
                    refresh()   // the POST may have landed: never leave released jobs looking pending
                }
```

05 QR-03 has the fuller version: the Result screen then labels each job "still waiting, safe to retry" or "no longer waiting, probably printed", and Confirm warns when a release of the same documents is still unconfirmed.

---

## 6. Phase 2: uploads you can see, stop and retry

Full code: 04 §3 (`Session`), §4 (UI), and 01 F4 (client).

1. **Stall budget, not a ten-minute freeze (F4).** `HttpFactory.kt:104-108`:
   ```kotlin
        val upload = api.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MINUTES))   // one-shot body: never start on a stale socket
            .writeTimeout(60, TimeUnit.SECONDS)                        // 60 s with no byte accepted
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
   ```
2. **Cancel (U6, S-05).** Keep the batch's `Job` and expose `cancelUpload()`. Cancelling the coroutine already cancels the OkHttp call through `invokeOnCancellation`. Add a Cancel button to the progress card in `UploadQueueStatus.kt:35-50`.
   ```kotlin
    private var uploadJob: Job? = null

    fun cancelUpload() {
        val job = uploadJob ?: return
        uploadJob = null
        job.cancel()   // the batch's own finally publishes the result, see 04 §3
    }
   ```
3. **try/finally around the batch (U3).** Whatever happens, `upload`, `uploadIndex` and `busy` are cleared and the summary is published.
4. **Watchdog (U5).** `sendOne()` in 04 §3 cancels the call when no bytes have moved for N seconds and reports a retryable timeout.
5. **"Finishing on the server" (U7).** A separate phase after 100%, and timeouts tagged with the phase they happened in. Today every upload timeout is reported as a write timeout.
6. **Retry (U10).** `UploadSource` is re-openable by design; the failure card just lacks the button. After a read-phase timeout, check the queue for the document before offering Retry, so a retry cannot create a duplicate.
7. **Failure wording (U16).** `FailureText.kt:52-55` tells an uploader to "check the spelling of the address".

---

## 7. Phase 3: reads stop blocking, refresh behaves

Full code: 02 §4.1–4.3 and 05 QR-01, QR-02, QR-04, QR-05, QR-07, QR-09.

1. **Replace `busy` with owned operations.** The core is in 02 §4.2:
   ```kotlin
    private fun launchOp(
        op: Op,
        label: String,
        force: Boolean = false,
        onError: (Exception) -> Unit = { e -> _state.update { it.copy(failure = PharosFailure.Unknown(e)) } },
        block: suspend CoroutineScope.() -> Unit,
    ): Job? {
        if (!force && !admit(op)) return null          // refused taps get a notice saying why
        _state.update { it.copy(ops = it.ops + (op to label)) }
        return scope.launch {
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
    }
   ```
   `Refresh`, `LoadMore`, `Devices` and `ResolveCode` are non-blocking and conflict only with connect, sign-in and sign-out. Every `enabled = state.busy == null` in the UI then means "no write in flight".
2. **Coalesced refresh (S-03, QR-04).** One refresh at a time; a request made during one sets `refreshAgain`, and the running loop reads once more. Jobs and user are read in parallel. `queueEpoch` is bumped by every write, and a read that started before the bump is discarded. Refresh on foreground only when the queue is older than 30 s or the long-poll reported a change.
3. **Stable price on Confirm (QR-02).** Key the effect on what the price depends on (job location, finishing, the job's own cost, printer, cost centre), and stop clearing the preview when the effect restarts. `ReleaseScreen.kt:858-866`; patch at 05:454.
4. **Errors that clear (QR-05).** Add `readFailure`, `devicesFailure` and `codeFailure`. A successful read clears its own failure. Preview and price errors return their failure to the caller and stop writing the global slot.
5. **Pull-to-refresh (QR-07).** The indicator shows only for a pull the user made. Background reads use a thin bar under the top bar.
6. **Printer list (QR-09).** Paint the cached list at once; re-read only when older than 6 h or on request. Never gated.
7. **Watchers (S-06, S-07).** `watchAnalysis` stops spending its 60 s budget while it is skipping, and restarts after a failed refresh. The unbounded `while (busy != null) delay(...)` loops get a bound.

---

## 8. Phase 4: login flows

Full code: 03, including complete replacements for `ConnectScreen`, `SignInScreen` and the `AppRoot` gate.

1. **Show the right thing while restoring (L-01).** A full-screen wait saying "Signing you back in" with the host. When a cached queue exists, offer "Show my saved queue" from the first frame.
2. **Cancel and Back (L-02).** `cancelAuth()` cancels the request at the socket and returns to an editable form.
3. **Slow-network hints (L-03).** Elapsed time after 3 s, "taking longer than usual" at 8 s, a captive-portal hint at 20 s.
4. **Keep what was typed (L-08).** Hoist the form state and add a `SaveableStateHolder` per route. Prefill the username from `lastUserName` (L-10), which is saved today and never read.
5. **Keyboard and autofill (L-11).** Username and password content types, autocorrect off on host and username, focus the password after a rejection.
6. **Keystore and decoding off the main thread (L-12, S-13).** Keystore setup, cookie decryption and the 302-printer JSON decode all run inside `onCreate` before the first frame.
7. **Fewer round trips (S-08).** Run `logon` and `settings` in parallel; drop the duplicate settings call in `connect()`.
8. **Sign-out (L-15).** Confirm in the queue menu and name what is cleared. Bound the WebView cookie wipe, which can throw or never call back.

---

## 9. Phase 5: flow and polish

| Item | Change | Ref |
|---|---|---|
| Fewer taps to paper | Preselect the last-used printer; auto-select a single pending job after a scan. The common path goes from 5 taps and up to 6 serial requests to 3 taps and 1 request | QR-18, QR-14, 05 §4 |
| State across navigation | `SaveableStateHolder` per route for scroll, search and tabs | QR-08 |
| Selection | Drop released jobs from the selection and say so; keep refused jobs selected | QR-13 |
| Recomposition | Move `uploadFraction` out of `AppState`; it recomposes the whole tree every 256 KB | QR-10 |
| Stale card | Name the real cause and age, and stop claiming release is blocked | QR-06 |
| Accessibility | Live regions for busy and failure, a reason on disabled buttons, longer snackbars for critical text | QR-15, L-17 |
| Single sign-on | Adopt the WebView session so SSO signs the app in; honour TOFU; block mixed content | L-06, L-07 |
| Shared files | A durable pending-share queue that survives sign-in and is visible while signed out | U9, 04 §6 |
| Background uploads | `dataSync` foreground service with a notification and Cancel | U8, 04 §5 |
| Network changes | Evict the connection pool and restart the long-poll when the default network changes | F7 |

---

## 10. Phase 6: tests and CI

There are 268 unit tests today and none covers a timeout, a stall, a cancellation or a non-JSON body. `Session` cannot be unit-tested as written: it hard-codes `Dispatchers.Main.immediate` and takes a concrete `AppGraph`. Details and full test code in 06 §B.

| Test | Guards | Ready |
|---|---|---|
| A request that never answers returns `Timeout` | F1, F2 | Now. In §4 above; passes with the Phase 0 patch |
| HTML body on every endpoint yields `Err`, never a throw | F5 | Now. 06 §B.6 test 5 |
| A POST is not re-sent after the body was written | F3 | After phase 1. 01 F3 |
| A stalled upload socket fails within the stall budget | F4, U5 | After phase 2 and the `UploadSource` seam |
| An upload cancelled mid-body clears all state | U6 | After phase 2 |
| A refresh requested while busy still runs | S-03 | After phase 3; needs `kotlinx-coroutines-test` |
| A throwing launcher leaves no op held | S-01 | After phase 3 |

CI: add a minified `assembleRelease` to `ci.yml` so R8 problems with kotlinx.serialization and OkHttp show up before a release tag.

---

## 11. Risks and open questions

1. **Server tolerance of the new multipart headers (5.2).** `addFormDataPart` changes how the file name is written. It must be checked against GMU before release.
2. **`retryOnConnectionFailure(false)` on uploads** may also stop OkHttp trying a second address before anything is sent. Decision 5 in §2 keeps it `true`; confirm against the route planner.
3. **Fresh connection per write** adds one TLS handshake to each release, PATCH and upload. That is the price of never replaying them.
4. **Foreground service** needs a Play Console declaration, and `app/build.gradle.kts:114-117` notes the dependency list is deliberately bare. This is a product decision.
5. **Phase 3 is the largest change** and touches most of `Session.kt` and every screen that reads `busy`. It should land behind the phase 6 seams so it can be tested.
6. **Is a `PrintJob`'s cost-relevant state fully covered by the proposed price key?** If the server can re-price a job without changing its finishing or cost fields, Confirm would show a stale price. The release itself is still priced by the server.
