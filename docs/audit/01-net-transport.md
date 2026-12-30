# 01 — Network / transport audit

Task: `net-transport` · Verdict: **needs_changes**
Audit date: 2026-12-30 · Branch `main`, clean tree · OkHttp **5.3.2**, kotlinx-coroutines **1.11.0**, minSdk 26

Scope I read: `app/src/main/java/dev/ahnafnafee/masonprint/data/net/*.kt` (HttpBytes, HttpFactory,
PersistentCookieJar, PharosClient, PharosFailure, PharosNotifications, PharosTarget, TofuTrustManager),
`core/AppGraph.kt`, `gradle/libs.versions.toml`. I also read these where they consume the transport:
`core/Session.kt` (scope at :271, call sites), `core/UploadBatch.kt:82-88`, `ui/FailureText.kt`,
`ui/UploadQueueStatus.kt:89-99`, `ui/AppRoot.kt:131-137`, `data/prefs/AppPrefs.kt:250-289`,
`data/model/JsonExt.kt:157-172`, `AndroidManifest.xml`.

This audit made no source changes. Every patch below is a proposal. File:line references are against
the tree as audited.

---

## 0. Summary table

| ID  | Sev | Title | Primary location |
|-----|-----|-------|------------------|
| F1  | P0  | `await()` drops `onFailure` when `call.isCanceled()`. OkHttp's `callTimeout` cancels the call itself, so the coroutine never resumes: spinner and `busy` stay forever | PharosClient.kt:712-733 |
| F2  | P1  | `InterruptedIOException("timeout")` (callTimeout) maps to `Unknown`. Upload read-phase timeouts are reported as write-phase | PharosFailure.kt:111-116, PharosClient.kt:296 |
| F3  | P0  | OkHttp silently re-POSTs non-idempotent requests: upload (`isOneShot=false`), release and PATCH (plain bodies), with `retryOnConnectionFailure(true)` | PharosTarget.kt:162, PharosClient.kt:321-344, HttpFactory.kt:58 |
| F4  | P1  | Upload timeouts: `writeTimeout(600s)` is a per-write stall budget, so a dead socket freezes for 10 min. Upload also shares the API connection pool | HttpFactory.kt:104-108 |
| F5  | P0  | Unguarded `toJsonObject()` in `nextPage`/`devices`/`deviceById`/`transactions`. A non-JSON 200 (captive portal, proxy, IIS page) throws inside Session's handler-less Main scope and crashes the app | PharosClient.kt:258, 357, 377, 437; Session.kt:271 |
| F6  | P1  | Any `SSLException` (connection reset during TLS, hostname mismatch, protocol mismatch) becomes `TlsNotTrusted("", "unavailable")`. That raises a bogus "trust this certificate" prompt, stores a junk trust entry and loops the retry | PharosFailure.kt:114, Session.kt:1647-1656 |
| F7  | P1  | No connection-pool eviction or long-poll restart when the network changes. Black-holed pooled sockets hang until the timeout (then F1 hangs forever) | HttpFactory.kt, AppGraph.kt |
| F8  | P2  | `trusts.setHost()` is one process-wide mutable host set in an application interceptor. It is wrong for concurrent calls, cross-host redirects and the notification transport | HttpFactory.kt:62, TofuTrustManager.kt:40, AppPrefs.kt:256-265 |
| F9  | P1  | A failure while reading the body is swallowed by `runCatching`, giving `Ok(status, body=null)`. The truncated read is then shown as "server error", or it crashes via F5 | PharosClient.kt:607-613 |
| F10 | P2  | Response leaks on cancellation: `withContext` may never run `use{}`, and `resumeWith` on a cancelled continuation drops the Response. `close()` can also run on Main | PharosClient.kt:606-613, 522, 726-730 |
| F11 | P0  | A non-`IOException` thrown on OkHttp's thread (opener `SecurityException`, header `IllegalArgumentException`) is rethrown by `AsyncCall.run` and kills the process | PharosTarget.kt:164-184, HttpFactory.kt:59-72 |
| F12 | P2  | `jobContent()` PDF download is capped by the 30 s **total** callTimeout, so large previews always fail on slow links | PharosClient.kt:514-549 |
| F13 | P2  | The User-Agent embeds raw `Build.MODEL`. A non-ASCII model name makes OkHttp's header validation throw on **every** request (then F11 crashes) | HttpFactory.kt:32-33, 65 |
| F14 | P3  | The notification long-poll shares the Dispatcher (`maxRequestsPerHost=5`). Queued time does not count toward callTimeout | PharosNotifications.kt:19-22 |
| F15 | P3  | `logout()` uses `runCatching` around a suspend call and swallows `CancellationException` | PharosClient.kt:225-227 |

---

## 1. Hypothesis verdicts

| # | Hypothesis (from assignment) | Verdict | Basis |
|---|------------------------------|---------|-------|
| H1 | `PharosClient.await()` drops `onFailure` when `call.isCanceled()`, and callTimeout cancels the call itself, so the coroutine never resumes | **CONFIRMED** | OkHttp 5.3.2 `RealCall.timeout.timedOut()` calls `this@RealCall.cancel()`, which sets `canceled = true`. Then `AsyncCall.run` calls `responseCallback.onFailure(...)` with `InterruptedIOException("timeout")` (from `timeoutExit`). `await` returns early on `call.isCanceled()`, so `cont` is never resumed and `invokeOnCancellation` never fires because nobody cancels the coroutine. Also `readTimeout == callTimeout == 30 s`, and the call timer starts before the read timer (it starts at `AsyncCall.run`, before DNS, connect and TLS). So a stalled server **always** trips callTimeout first. |
| H2 | `InterruptedIOException` is mapped to `Unknown` | **CONFIRMED** | `toPharosFailure` only matches `SocketTimeoutException`. The callTimeout exception is a plain `InterruptedIOException("timeout")`. The same goes for `"executor rejected"`. Today that path is masked by H1 (it never arrives). Once H1 is fixed it shows as "Something unexpected happened". |
| H3 | Upload timeouts are wrong (writeTimeout 600 s, callTimeout 0) | **CONFIRMED (partly by design)** | callTimeout 0 for a large upload is correct. `writeTimeout` is applied **per write I/O operation**, not as a total, so 600 s means "10 minutes with zero progress before failing". It is a stall budget, not a size budget. `readTimeout(120s)` is per read and is fine for server-side ingest. |
| H4 | Silent re-POST because `UploadSource.isOneShot()=false` with `retryOnConnectionFailure(true)` | **CONFIRMED, and wider than stated** | `RetryAndFollowUpInterceptor.recover()`: `requestSendStarted = e !is ConnectionShutdownException` (true for almost every IOException). It refuses replay only if `requestIsOneShot` (the body's `isOneShot()` or a `FileNotFoundException`). `isRecoverable` blocks only `ProtocolException`, `InterruptedIOException` (except connect timeouts before send), cert-caused `SSLHandshakeException` and `SSLPeerUnverifiedException`. A reset or `unexpected end of stream` **after** the body was sent is therefore replayed. `RealRoutePlanner.hasNext()` returns true for a request served from a **pooled** connection (route selector uninitialised: "assume it'll have at least one route"; or `retryRoute()` when `routeFailureCount==0`, i.e. the connection had prior successes). So replay happens exactly in the common case of a warm, reused connection. 408 and `503 Retry-After: 0` follow-ups also resend non-one-shot bodies. Affected: upload, **release**, **PATCH**, gateway POST and cost (cost is harmless). DELETE is already `singleAttempt()`. |
| H5 | Unguarded `toJsonObject()` in nextPage/devices/deviceById/transactions | **CONFIRMED → crash** | `String.toJsonObject()` = `parseToJsonElement(this).jsonObject` throws `SerializationException`/`IllegalArgumentException`. Callers run in `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)` (Session.kt:271) with no `CoroutineExceptionHandler`, and the call sites (Session.kt:363, 368, 755, 828, 1026, 1091, 1341, 1414) do not catch. The exception goes to the thread's uncaught handler and the process dies. |
| H6 | `SSLException` is mapped to `TlsNotTrusted` | **CONFIRMED → bogus trust loop** | PharosFailure.kt:114 produces `TlsNotTrusted("", "unavailable", msg)`. AppRoot pushes `Route.Certificate`. `trustPendingCertificate()` stores `TrustedCertificate("", "unavailable", …)` and re-signs-in, which cannot help. A reset mid-TLS on flaky Wi-Fi, a hostname mismatch (`SSLPeerUnverifiedException`) or a protocol mismatch all land here. |
| H7 | Stale pooled connections after a network change | **CONFIRMED (no mitigation present)** | No `ConnectivityManager` callback and no `connectionPool.evictAll()` anywhere (grep). OkHttp health-checks pooled sockets (extensive checks only for non-GET), which catches a server-closed socket but **not** a black-holed one (old Wi-Fi gone, no RST). The request then waits for a read timeout. On the API client callTimeout fires first, so H1 hangs forever. On the upload client the write stall lasts up to 600 s. The long-poll sits for up to 125 s. `deleteHttp` is the only client with a fresh-connection policy. |
| H8 | `trusts.setHost` shared state | **CONFIRMED (low impact today)** | A single `@Volatile host` is written by an application interceptor (before redirects and before connection selection) and read inside the handshake. It is wrong when (a) two calls to different hosts race (server switch while old calls are in flight), (b) a redirect crosses hosts (the handshake to host B reads host A), or (c) the notification transport handshakes: it clears interceptors (PharosNotifications.kt:20), so it never sets the host and relies on whatever was set last. |

---

## 2. OkHttp / coroutines facts and how I verified them

All OkHttp facts were read from the **5.3.2 tag sources** on GitHub (`parent-5.3.2`). That is the version pinned
in `gradle/libs.versions.toml:17`.

1. **callTimeout cancels the call.** `okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/connection/RealCall.kt`:
   `private val timeout = object : AsyncTimeout() { override fun timedOut() { this@RealCall.cancel() } }`.
   `cancel()` sets `@Volatile canceled = true`, and `isCanceled()` returns it. *Verified by reading the file.*
2. **The timeout surfaces as `InterruptedIOException("timeout")`.** Same file: `timeoutExit(cause)` returns
   `InterruptedIOException("timeout")` with `initCause(cause)` when `timeout.exit()` is true. `callDone()` runs it on
   every completion path. *Verified by reading the file.*
3. **onFailure is still delivered after cancel.** Same file, `AsyncCall.run()`: `catch (e: IOException) { … responseCallback.onFailure(this@RealCall, e) }`.
   The callback cannot tell a user cancel from a timeout via `isCanceled()`, because both are true. *Verified.*
4. **Non-IOException crashes.** Same `run()`: `catch (t: Throwable) { cancel(); if (!signalledCallback) onFailure(IOException("canceled due to $t")) … throw t }`.
   The Throwable is **rethrown** on the OkHttp dispatcher thread, so the process dies. Note that `cancel()` runs first, so
   today's `await()` also discards that `onFailure`. *Verified.*
5. **The call timer starts in `run()`** (`timeout.enter()`), not at `enqueue`, so time queued in the Dispatcher is
   not bounded by callTimeout. *Verified.*
6. **Retry rules.** `okhttp3/internal/http/RetryAndFollowUpInterceptor.kt`: `recover()`, `requestIsOneShot()`,
   `isRecoverable()`, and the 408 / 503 / 421 follow-ups as quoted in H4. A one-shot follow-up body makes the
   interceptor return the response instead of replaying it (`if (followUpBody != null && followUpBody.isOneShot()) … return response`).
   *Verified by reading the file.*
7. **Pooled reuse makes replay likely.** `okhttp3/internal/connection/RealRoutePlanner.kt`: `hasNext(failedConnection)`
   returns true via `retryRoute()` when `routeFailureCount == 0 && noNewExchanges`. If the route selector was never
   initialised (the request was served from the pool), it returns true unconditionally.
   `doExtensiveHealthChecks = request.method != "GET"`. *Verified by reading the file.* (The fact that
   `RealConnection.trackFailure` increments `routeFailureCount` only when `successCount == 0`, so a previously
   successful pooled connection keeps 0, comes from my knowledge of `RealConnection.kt`. I did not re-fetch that file.)
8. **writeTimeout / readTimeout are per I/O operation**, not per call. This is documented in the
   `OkHttpClient.Builder.writeTimeout` / `readTimeout` KDoc ("applied for individual … IO operations").
   This comes from the OkHttp API docs as I know them. I did not re-fetch them in this pass.
9. **Header values must be printable ASCII.** `Headers.Builder` value check allows only `\t` and
   `\u0020..\u007e` and throws `IllegalArgumentException` otherwise. This comes from knowledge of `okhttp3.Headers`
   (`checkValue`). It is the same mechanism as the upload-ux non-ASCII filename crash.
10. **coroutines `resume(value, onCancellation)`.** kotlinx-coroutines ≥ 1.9 provides
    `CancellableContinuation.resume(value: R, onCancellation: ((Throwable, R, CoroutineContext) -> Unit)?)`. If the
    continuation is already cancelled, `onCancellation` runs with the value, which is the hook to close a late Response.
    A plain `resumeWith` on a cancelled continuation silently discards the value. This comes from library knowledge
    (1.11.0 is pinned). If the compiler asks for an opt-in, annotate with `@OptIn(ExperimentalCoroutinesApi::class)`.
11. **`withContext` is prompt-cancellable.** If the job is cancelled before the block is dispatched, the block does
    not run and `CancellationException` is thrown. That is why `withContext(IO) { response.use { … } }` can leak
    (F10).

---

## 3. Findings and patches

### F1 — P0 — `await()` never resumes when callTimeout fires

- **Where:** `data/net/PharosClient.kt:712-733` (`OkHttpClient.await`), timeouts at `HttpFactory.kt:55-57`.
- **User symptom:** On a slow or stalled server, a captive portal that black-holes the request, slow DNS, or a stale
  pooled socket after a network change, the screen spins forever. Because Session sets the global `busy` label
  without `try/finally`, Release, Choose printer, Look up code and Refresh all stay disabled until the app is killed.
  No error is ever shown.
- **Root cause:** `if (cont.isCancelled || call.isCanceled()) return`. OkHttp implements callTimeout by calling
  `RealCall.cancel()` and then delivers `onFailure(InterruptedIOException("timeout"))` (facts 1-3). The guard
  treats a timeout as a user cancellation and drops it. The coroutine itself was never cancelled, so it waits
  forever. With `readTimeout == callTimeout == 30 s`, callTimeout always wins for a stalled server (fact 5). The same
  guard also drops the `IOException("canceled due to …")` from the Throwable path (fact 4).
- **Patch (PharosClient.kt, replace the `await` function and add imports):**

```kotlin
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.ExperimentalCoroutinesApi
```

```kotlin
/**
 * OkHttp call as a cancellable continuation — a cancelled upload must stop burning radio time.
 *
 * Never gate on `call.isCanceled()`: OkHttp implements `callTimeout` by cancelling the call itself
 * (`RealCall.timeout.timedOut() -> cancel()`) and then reports `InterruptedIOException("timeout")`
 * through `onFailure`. Only the *continuation's* state says whether anyone is still waiting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun OkHttpClient.await(request: Request): Response =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                // If the caller went away between dispatch and resume, close the body here or the
                // connection is held until the idle timeout. `onCancellation` runs for exactly that case.
                cont.resume(response) { _, value, _ -> value.close() }
            }
        })
    }
```

- **Also recommended:** stagger the API timeouts so a socket-level timeout normally fires first with a
  precise `SocketTimeoutException`, and callTimeout stays the outer backstop. In `HttpFactory.kt:55-57`:

```kotlin
            .callTimeout(45, TimeUnit.SECONDS)      // outer backstop: DNS + connect + TLS + retries + body
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
```

- **Regression test (new `app/src/test/java/dev/ahnafnafee/masonprint/data/net/TransportTimeoutTest.kt`):**

```kotlin
package dev.ahnafnafee.masonprint.data.net

import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportTimeoutTest {

    @Test fun callTimeoutResumesTheCallerWithTimeout() = runBlocking {
        ServerSocket(0).use { server ->
            // Accept, read nothing, answer nothing: the shape of a black-holed or wedged server.
            thread(isDaemon = true) { runCatching { server.accept().use { Thread.sleep(10_000) } } }
            val http = OkHttpClient.Builder()
                .callTimeout(500, TimeUnit.MILLISECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val client = PharosClient(http, http)
            val target = PharosTarget.parse("http://127.0.0.1:${server.localPort}")!!
            // Before the fix this withTimeout trips: the coroutine is never resumed.
            val r = withTimeout(3_000) { client.probe(target) }
            assertTrue(r is ApiResult.Err)
            assertEquals(PharosFailure.Timeout(writePhase = false), (r as ApiResult.Err).failure)
        }
    }
}
```

(The last assertion also needs F2.)

---

### F2 — P1 — `InterruptedIOException` maps to `Unknown`; upload phase is misreported

- **Where:** `data/net/PharosFailure.kt:103-117`. The upload path passes `writePhase = upload` for the whole call
  (`PharosClient.kt:617` via `execute(... upload = true)` at :296).
- **User symptom:** After F1 is fixed, every callTimeout shows "Something unexpected happened" plus the
  `java.io.InterruptedIOException: timeout` detail, instead of "The print server took too long to answer". It is not
  marked retryable, and `stopsBatch` does not treat it as a connection failure, so a 12-file batch burns through
  every file. For uploads, a read timeout **after** the whole body was sent (the server is ingesting) says "The upload is
  taking too long", but the document may already be in the queue.
- **Root cause:** Only `SocketTimeoutException` is matched. OkHttp's call timeout and `executor rejected` are plain
  `InterruptedIOException`s. The upload phase is inferred from the call type, not from whether the body finished.
- **Patch (PharosFailure.kt, full replacement of `toPharosFailure`, together with F6):**

```kotlin
import java.io.InterruptedIOException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
```

```kotlin
fun IOException.toPharosFailure(writePhase: Boolean): PharosFailure {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is UntrustedCertificateException) {
            return PharosFailure.TlsNotTrusted(cause.host, cause.fingerprint, cause.subject)
        }
        cause = cause.cause
    }
    return when (this) {
        // SocketTimeoutException is a subclass, so this one branch covers connect/read/write socket
        // timeouts *and* OkHttp's callTimeout, which is a bare InterruptedIOException("timeout").
        is InterruptedIOException -> PharosFailure.Timeout(writePhase)
        is UnknownHostException, is ConnectException, is NoRouteToHostException,
        is PortUnreachableException, is SocketException -> PharosFailure.Offline
        // Certificate names a different host: not something a one-tap "trust" can fix.
        is SSLPeerUnverifiedException -> PharosFailure.TlsFailed(
            "The server's certificate does not name this address.", localizedMessage,
        )
        // Handshake refused for a non-certificate reason (protocol/cipher mismatch, interception).
        is SSLHandshakeException -> PharosFailure.TlsFailed(
            "A secure connection to the server could not be set up.", localizedMessage,
        )
        // Mid-stream SSLException ("Read error … Connection reset by peer", "connection closed"):
        // the transport dropped, which is a network fact, not a certificate fact.
        is SSLException -> PharosFailure.Offline
        else -> PharosFailure.Unknown(this)
    }
}
```

- **Upload phase patch (PharosClient.kt `upload`, replace lines 282-303):**

```kotlin
        val user = target.userUri ?: return ApiResult.Err(PharosFailure.NotFound("{UserUri} not yet known. Sign in first"))
        // `writeTo` reports 1f only after the last byte reached the socket; from then on a timeout
        // is the server ingesting, and the document may already be in the queue.
        val bodySent = java.util.concurrent.atomic.AtomicBoolean(false)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart(
                "MetaData", null,
                metaDataJson.toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
            .addFormDataPart(
                "Content",
                source.fileName,   // OkHttp percent-escapes quotes/CR/LF; non-ASCII is allowed here
                source.toRequestBody { fraction ->
                    if (fraction >= 1f) bodySent.set(true)
                    onProgress(fraction)
                },
            )
            .build()
        return when (val r = execute(target, uploadUrl(user), method = "POST", body = body, upload = true)) {
            is ApiResult.Err -> {
                val f = r.failure
                if (f is PharosFailure.Timeout && bodySent.get()) ApiResult.Err(PharosFailure.Timeout(writePhase = false), r.body)
                else r
            }
            is ApiResult.Ok -> ApiResult.Ok(
                UploadOutcome(r.status, r.value.firstOrNull { it.first.equals("Location", true) }?.second),
                r.status,
                r.body,
            )
        }
```

(`addFormDataPart(name, filename, body)` also fixes the upload-ux P0 where a non-ASCII filename crashed
`Headers.headersOf`. The multipart part's header is built by `MultipartBody.Part.createFormData`, which escapes
`"`, `\r`, `\n` and permits non-ASCII.)

- **FailureText for the read-phase upload timeout** (`ui/FailureText.kt:55`): the current non-write detail says
  "your document was probably not accepted". For an upload that is the wrong advice. `uploadIssueHint`
  (UploadQueueStatus.kt:90) already says "Check the queue…", which is correct for both phases. Change the
  detail to be phase-neutral:

```kotlin
    is PharosFailure.Timeout -> if (writePhase) null else "The server may be busy. Check the queue before trying again."
```

---

### F3 — P0 — Silent replay of non-idempotent requests (upload, release, PATCH)

- **Where:** `PharosTarget.kt:160-162` (`isOneShot() = false`), `PharosClient.kt:321-344` (`release`/`patchJobs` use a
  plain `toRequestBody(JSON)`; only DELETE is `singleAttempt()`), `PharosClient.kt:487-496` (gateway POST),
  `HttpFactory.kt:58` (`retryOnConnectionFailure(true)`, inherited by `upload` via `newBuilder()`).
- **User symptom:**
  - **Upload:** two identical jobs appear in the queue (the student may pay twice if both are released). OkHttp replays
    inside a single `execute()`, so the UI shows one upload while the queue gains two.
  - **Release:** the first POST reaches Pharos and the job prints, but the connection drops before the response.
    OkHttp re-POSTs, and the second attempt is refused (job already released or gone). The student sees **"release
    failed" for a job that printed**, then re-uploads and prints again.
  - **PATCH:** finishing or cost-centre edits are applied twice (mostly harmless, but it doubles the effects of the
    server's audit and notifications).
- **Root cause:** fact 6/7 above. For a request on a warm pooled connection (the normal case after browsing the
  queue), any post-send `IOException` that is not an `InterruptedIOException` (`unexpected end of stream`,
  `Connection reset`, `Broken pipe`, mid-stream `SSLException`) is recoverable. `hasNext()` is true, so OkHttp resends
  the request with the same body. 408 and `503 Retry-After: 0` also replay non-one-shot bodies.
- **Patch 1 — UploadSource is one-shot (PharosTarget.kt:155-185), also covering F11:**

```kotlin
    fun toRequestBody(onProgress: (Float) -> Unit): RequestBody = object : RequestBody() {
        override fun contentType() = mimeType.toMediaType()

        override fun contentLength(): Long = if (sizeBytes > 0) sizeBytes else -1L

        // One-shot on purpose. The source *is* re-openable, but a multipart POST that already reached
        // the server must never be replayed by OkHttp's retry-on-connection-failure: that creates a
        // second job behind the user's back. A retry is the app's decision (after checking the queue).
        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            val total = if (sizeBytes > 0) sizeBytes else -1L
            var written = 0L
            var lastReport = 0L
            // Anything the content provider throws must surface as an IOException: OkHttp rethrows
            // any other Throwable on its dispatcher thread, which kills the process (F11).
            val pfd = try {
                opener()
            } catch (e: IOException) {
                throw e
            } catch (e: RuntimeException) {   // SecurityException, IllegalStateException, IllegalArgumentException
                throw IOException("The document can no longer be read (${e.javaClass.simpleName}).", e)
            }
            pfd.use {
                FileInputStream(it.fileDescriptor).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = try {
                            input.read(buffer)
                        } catch (e: RuntimeException) {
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
    }
```

- **Patch 2 — every state-changing JSON call is single-attempt and starts on a fresh connection
  (PharosClient.kt).** A one-shot request cannot recover from a stale pooled socket (exactly why `deleteHttp`
  exists), so route release, PATCH, DELETE and gateway POST through the same fresh-connection client. Cost stays on
  the pooled client because it is idempotent.

Replace lines 68-76:

```kotlin
    /**
     * Client for every request that changes server state (release, PATCH, DELETE, gateway POST).
     *
     * Bodies sent through it are one-shot, so OkHttp never replays them — a replayed release reports
     * "failed" for a job that printed. One-shot requests cannot recover from a stale pooled socket,
     * so they always start on a fresh connection (one extra TLS handshake per user action).
     */
    private val mutatingHttp by lazy {
        http.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MINUTES))
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
```

Replace `execute`'s client selection (line 563):

```kotlin
                client = when {
                    upload -> uploadHttp
                    method != "GET" && method != "HEAD" && !idempotent -> mutatingHttp
                    else -> http
                },
```

with `execute` gaining a parameter (signature at lines 553-560):

```kotlin
    private suspend fun execute(
        target: PharosTarget,
        url: HttpUrl,
        method: String = "GET",
        body: RequestBody? = null,
        auth: Boolean = true,
        upload: Boolean = false,
        idempotent: Boolean = false,
    ): ApiResult<List<Pair<String, String>>> {
```

`cost` (line 314) marks itself idempotent:

```kotlin
        return when (val r = execute(target, url, method = "POST", body = bodyJson.toRequestBody(JSON), idempotent = true)) {
```

`postOperation` (lines 332-344):

```kotlin
    private suspend fun postOperation(
        url: HttpUrl,
        target: PharosTarget,
        bodyJson: String,
        method: String = "POST",
    ): ApiResult<dev.ahnafnafee.masonprint.data.model.JobOperationResult> =
        // Release, PATCH and DELETE all change server state: never let OkHttp send them twice.
        when (val r = execute(target, url, method = method, body = bodyJson.toRequestBody(JSON).singleAttempt())) {
            is ApiResult.Err -> r
            is ApiResult.Ok -> ApiResult.Ok(
                dev.ahnafnafee.masonprint.data.model.JobOperationResult.from(r.body), r.status, r.body,
            )
        }
```

`gatewayStart` POST (lines 492-493): an empty-body POST has `body = null` in `execute`, but `Request.Builder.method("POST", null)`
throws `IllegalArgumentException` ("method POST must have a request body"). That happens synchronously in
`executeRaw` on the caller's coroutine and is not caught (it is not an IOException), so it crashes too. Fix both:

```kotlin
        val isPost = !amount.isNullOrBlank()
        return when (val r = execute(
            target,
            if (isPost) post else get,
            method = if (isPost) "POST" else "GET",
            body = if (isPost) ByteArray(0).toRequestBody(null).singleAttempt() else null,
        )) {
```

- **Patch 3 — upload starts on a fresh connection (HttpFactory.kt, see F4).**
- **Remove the dead `deleteHttp` name.** It is replaced by `mutatingHttp`. The `method == "DELETE"` branch goes away.
- **Regression test (add to `TransportTimeoutTest`):**

```kotlin
    @Test fun aPostIsNeverReplayedAfterTheBodyWasSent() = runBlocking {
        ServerSocket(0).use { server ->
            val requests = java.util.concurrent.atomic.AtomicInteger()
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) {
                        s.use {
                            val input = it.getInputStream().bufferedReader()
                            // Serve one keep-alive GET so the POST rides a *pooled* connection, then
                            // swallow the POST and drop the socket without answering.
                            // A replay arrives on a *new* connection, so count POSTs on every socket.
                            val first = input.readLine() ?: return@use
                            if (first.startsWith("POST")) { requests.incrementAndGet(); return@use }
                            while (input.readLine()?.isNotEmpty() == true) Unit
                            it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".toByteArray())
                            it.getOutputStream().flush()
                            if (input.readLine()?.startsWith("POST") == true) requests.incrementAndGet()
                            Thread.sleep(200)   // then close without answering the POST
                        }
                    }
                }
            }
            val http = OkHttpClient.Builder().retryOnConnectionFailure(true).build()
            val client = PharosClient(http, http)
            val target = PharosTarget.parse("http://127.0.0.1:${server.localPort}")!!
            client.settings(target)                          // warms the pool
            client.release(target, "{\"PrintJobs\":[]}")    // server drops after reading
            Thread.sleep(500)
            assertEquals(1, requests.get())
        }
    }
```

---

### F4 — P1 — Upload timeouts and pool

- **Where:** `HttpFactory.kt:104-108`.
- **User symptom:** When Wi-Fi drops mid-upload (walking out of range, AP roaming without RST), progress freezes at
  N % for **10 minutes** before any error. If the student backgrounds the app, the process may die first and no
  error is ever shown. An upload that follows a queue refresh rides a pooled socket that may be stale (F7) and fails
  instantly, or after F3 it fails instead of being replayed.
- **Root cause:** `writeTimeout` is per write operation (fact 8), so 600 s is a no-progress budget, not a total size
  budget. callTimeout 0 is correct for large files, and the total duration is legitimately unbounded. The upload
  client shares the API pool (`api.newBuilder()` keeps the same `ConnectionPool`).
- **Patch (HttpFactory.kt, replace lines 103-108):**

```kotlin
        val api = base.build()
        /*
         * Uploads: no total budget (a 45 MB scan on campus Wi-Fi can legitimately take minutes), but a
         * tight *stall* budget. OkHttp's write/read timeouts apply per I/O operation, so 60 s here
         * means "60 s without the kernel accepting a single byte", not "the upload must finish in 60 s".
         * The read budget covers server-side ingest after the last byte.
         *
         * Own pool, no idle reuse: the body is one-shot (never replayed), so it must not start on a
         * pooled socket that went stale while the user was choosing a file.
         */
        val upload = api.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MINUTES))
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
```

with `import okhttp3.ConnectionPool`.

- **App-level watchdog and cancel** belong to the upload path (see upload-ux report #30: `sendOne()` watchdog, Cancel,
  FGS). The transport-side requirement is that cancelling the coroutine cancels the call. `await`'s
  `invokeOnCancellation { call.cancel() }` already does this, and the F1 patch preserves it.

---

### F5 — P0 — Unguarded JSON parse crashes the app

- **Where:** `PharosClient.kt:258` (`nextPage`), `:357` (`devices`), `:377` (`deviceById`), `:437` (`transactions`).
  The crash happens through `Session.kt:271` (`CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)`, no handler) at call
  sites `Session.kt:363, 368, 755, 828, 1026, 1091, 1341, 1414`.
- **User symptom:** The app closes when the student opens Choose printer, scans a station QR, scrolls the queue or
  opens the statement while on a captive portal ("Sign in to GMU-Guest" HTML with 200), behind a proxy error page,
  or while IIS/ARR returns an HTML 200 during maintenance. It also closes when the body read was truncated (F9 turns that
  into `body = null`, so `"".toJsonObject()` throws).
- **Root cause:** `toJsonObject()` throws `SerializationException` (an `IllegalArgumentException`) on non-JSON, and
  `IllegalArgumentException` from `.jsonObject` on a JSON array or primitive. Other endpoints in the same file wrap
  the call in `runCatching` (printJobs :242, settings :127, logon :181). These four do not.
- **Patch (PharosClient.kt):** add one helper inside the class:

```kotlin
    /**
     * Parse a 2xx body without letting a captive portal, proxy page or truncated read crash the
     * caller. Anything that is not the expected JSON becomes the same `Server` failure the other
     * endpoints already return for an unparseable body.
     */
    private inline fun <T> ApiResult.Ok<List<Pair<String, String>>>.parsed(block: (String) -> T): ApiResult<T> =
        try {
            ApiResult.Ok(block(body.orEmpty()), status, body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ApiResult.Err(PharosFailure.Server(PharosError.from(status, body.orEmpty())), body)
        }
```

`nextPage` (lines 254-261):

```kotlin
        return when (val r = execute(target, url)) {
            is ApiResult.Err -> r
            is ApiResult.Ok -> r.parsed { Page.from(it.toJsonObject(), PrintJob::from) }
        }
```

`devices` (lines 353-360):

```kotlin
        return when (val r = execute(target, url)) {
            is ApiResult.Err -> r
            is ApiResult.Ok -> r.parsed { Page.from(it.toJsonObject(), Device::from) }
        }
```

`deviceById` (lines 373-380):

```kotlin
        return when (val r = execute(target, url)) {
            is ApiResult.Err -> r
            is ApiResult.Ok -> r.parsed { Device.from(it.toJsonObject()) }
        }
```

`transactions` (lines 433-440):

```kotlin
        return when (val r = execute(target, url)) {
            is ApiResult.Err -> r
            is ApiResult.Ok -> r.parsed { Page.from(it.toJsonObject(), Transaction::from) }
        }
```

For consistency, also apply it to `printJobs` (:238-247), `settings` (:123-132), `logon` (:177-186) and `refreshUser`
(:202-216) in place of their ad-hoc `runCatching { … }.getOrNull() ?: return Err(...)`. Those are already safe, so
this is optional. Note that `runCatching` also swallows `CancellationException`, which the helper does not.

- **Defence in depth (Session.kt:271 and :1619, outside this file's ownership; snippet only):**

```kotlin
    private val crashGuard = CoroutineExceptionHandler { _, error ->
        MpLog.error("session", "Uncaught in session scope", error)
        _state.update { it.copy(busy = null, failure = PharosFailure.Unknown(error)) }
    }
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashGuard)
```

(and the same `+ crashGuard` at :1619). Use whatever logging call MpLog actually exposes.

---

### F6 — P1 — `SSLException` → `TlsNotTrusted("", "unavailable")`

- **Where:** `PharosFailure.kt:114`. Consumers: `AppRoot.kt:131-137` (pushes Route.Certificate),
  `Session.kt:1647-1656` (`trustPendingCertificate`), `UploadBatch.kt:85`, `Session.kt:1000-1005`.
- **User symptom:** On flaky Wi-Fi a TLS read error ("Connection reset by peer") opens the **certificate screen**
  with "Unrecognised certificate for " (empty host) and fingerprint "unavailable". Tapping Trust stores a junk
  `TrustedCertificate(host="", fingerprint="unavailable")`, which Diagnostics then lists, and re-signs-in. If the cause
  persists (hostname mismatch), the prompt comes back forever. This teaches students to tap "trust" on certificate
  prompts, which is the opposite of what TOFU needs.
- **Root cause:** Every `SSLException` subtype is treated as a certificate decision. Only
  `UntrustedCertificateException` (already unwrapped first) is a trust decision the user can make.
- **Patch 1 — new failure type (PharosFailure.kt, add inside the sealed interface):**

```kotlin
    /**
     * TLS failed for a reason the user cannot approve away: hostname mismatch, protocol/cipher
     * mismatch, or interception the platform refused. Never routed to the certificate prompt.
     */
    data class TlsFailed(val summary: String, val detail: String?) : PharosFailure
```

- **Patch 2:** the `toPharosFailure` replacement in F2 (`SSLPeerUnverifiedException`/`SSLHandshakeException` →
  `TlsFailed`; other `SSLException` → `Offline`).
- **Patch 3 — exhaustive `when`s (ui/FailureText.kt):**

```kotlin
    is PharosFailure.TlsFailed -> summary
```

in `headline()` (after the `TlsNotTrusted` line), and

```kotlin
    is PharosFailure.TlsFailed -> detail
```

in `detailLine()`.

- **Patch 4 — batch stop (core/UploadBatch.kt:82-88):**

```kotlin
internal val PharosFailure.stopsBatch: Boolean
    get() = this is PharosFailure.Offline ||
        this is PharosFailure.Timeout ||
        this is PharosFailure.TlsNotTrusted ||
        this is PharosFailure.TlsFailed ||
        this is PharosFailure.Unauthenticated ||
        this is PharosFailure.UploadDenied ||
        this is PharosFailure.NotAPharosServer
```

- **Patch 5 — refuse junk approvals (Session.kt:1647-1651, snippet):**

```kotlin
        val failure = _state.value.failure as? PharosFailure.TlsNotTrusted ?: return
        if (failure.host.isBlank() || failure.fingerprint.isBlank() || failure.fingerprint == "unavailable") return
```

- **Migration:** purge already-stored junk once at startup (`trusts.revoke("", "unavailable")`) or filter it in
  `PrefsTlsTrustStore` construction:

```kotlin
    @Volatile private var certs: List<TrustedCertificate> =
        prefs.trustedCertificates().filter { it.host.isNotBlank() && it.fingerprint != "unavailable" }
```

---

### F7 — P1 — Stale pooled connections after a network change

- **Where:** No network monitoring anywhere (`grep ConnectivityManager|registerDefaultNetworkCallback|evictAll`
  returns nothing). Pool shared by `api`, `upload` (until F4) and the notification transport.
  `ACCESS_NETWORK_STATE` is already declared (AndroidManifest.xml:5).
- **User symptom:** After walking from campus Wi-Fi onto cellular (or VPN on/off), the first refresh, release or
  upload stalls for 30 s and then (today) spins forever (F1). Queue push notifications go silent for up to about 2 min
  while the long-poll waits out its 125 s read timeout on the dead socket, then backs off.
- **Root cause:** Idle pooled sockets are bound to the old network. A server-side close is caught by OkHttp's health
  check, but a black-holed path (no FIN/RST) is not. GET retries happen only after an IOException, and a read on a
  black-holed socket produces a timeout, which is not retried after send (fact 6).
- **Patch 1 — new file `data/net/NetworkWatcher.kt`** (shown in full; it belongs in data/net):

```kotlin
package dev.ahnafnafee.masonprint.data.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import okhttp3.OkHttpClient

/**
 * Drops idle sockets whenever the default network changes, so the next request dials on the
 * network the phone is actually using instead of writing into a socket bound to the Wi-Fi it left.
 *
 * Only *idle* connections are evicted; in-flight calls are left to their own timeouts or to
 * [onChanged], which the caller uses to restart long-lived work (the notification long-poll).
 */
class NetworkWatcher(
    context: Context,
    private val clients: List<OkHttpClient>,
    private val onChanged: () -> Unit = {},
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    @Volatile private var current: Network? = null
    @Volatile private var started = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val previous = current
            current = network
            if (previous != null && previous != network) changed()
        }

        override fun onLost(network: Network) {
            if (network == current) {
                current = null
                changed()
            }
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            // VPN up/down keeps the same underlying Network on some OEMs but changes routing.
            if (network == current && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != lastVpn) {
                lastVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                changed()
            }
        }
    }
    @Volatile private var lastVpn = false

    private fun changed() {
        clients.distinctBy { it.connectionPool }.forEach { it.connectionPool.evictAll() }
        onChanged()
    }

    fun start() {
        if (started) return
        started = true
        runCatching { cm?.registerDefaultNetworkCallback(callback) }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { cm?.unregisterNetworkCallback(callback) }
    }
}
```

- **Patch 2 — wire it (core/AppGraph.kt, add after `val api`):**

```kotlin
    /** Evicts idle sockets on network change; Session restarts the notification long-poll on it. */
    val network: dev.ahnafnafee.masonprint.data.net.NetworkWatcher by lazy {
        dev.ahnafnafee.masonprint.data.net.NetworkWatcher(
            context = app,
            clients = listOf(http.api, http.upload),
            onChanged = { networkChanges.tryEmit(Unit) },
        )
    }
    val networkChanges = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
```

and call `graph.network.start()` from `MasonPrintApp.onCreate()` (process-lifetime callback; no stop needed).
Session collects `graph.networkChanges` and cancels and relaunches its `watchQueueChanges` job, which also fixes the 125 s
dead long-poll. `PharosNotifications.transport` derives from `http` via `newBuilder()` and shares `http.api`'s pool, so
evicting `http.api` covers it.

- **Optional:** `.pingInterval(15, TimeUnit.SECONDS)` on `base` only matters if the server negotiates HTTP/2 (a dead h2
  connection would otherwise carry every multiplexed call). This is harmless on HTTP/1.1.

---

### F8 — P2 — Shared mutable TOFU host

- **Where:** `HttpFactory.kt:59-62` (application interceptor `trusts.setHost(...)`), `TofuTrustManager.kt:40`
  (`trusts.currentHost()`), `AppPrefs.kt:256-265` / `TofuTrustManager.kt:102-113` (single `@Volatile host`).
- **User symptom:** Rare today because there is one configured host. After "change server" while old calls are still
  in flight, a cross-host redirect, or a notification handshake (whose transport never sets the host), the
  approval check or prompt is keyed to the wrong host. The result is a prompt naming the wrong server, or an approval
  stored for host A that was really presented by host B.
- **Root cause:** Per-connection information (the TLS peer host) is passed through a process-wide variable that is
  set before redirects and before connection selection.
- **Patch — read the host from the handshake itself (TofuTrustManager.kt, replace the class; minSdk 26 ≥ API 24 for
  `X509ExtendedTrustManager`):**

```kotlin
import java.net.Socket
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedTrustManager
```

```kotlin
class TofuTrustManager(
    private val delegate: X509TrustManager,
    private val trusts: TlsTrustStore,
) : X509ExtendedTrustManager() {

    private val extended = delegate as? X509ExtendedTrustManager

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        delegate.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
        extended?.checkClientTrusted(chain, authType, socket) ?: delegate.checkClientTrusted(chain, authType)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
        extended?.checkClientTrusted(chain, authType, engine) ?: delegate.checkClientTrusted(chain, authType)

    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) =
        verify(chain, trusts.currentHost()) { delegate.checkServerTrusted(chain, authType) }

    /**
     * The path OkHttp/Conscrypt actually takes. The peer host comes from the socket being handshaken
     * (OkHttp creates it with `createSocket(raw, url.host, port, true)`), so it is correct per
     * connection — across redirects, concurrent calls and transports that skip interceptors.
     */
    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
        val host = (socket as? SSLSocket)?.handshakeSession?.peerHost ?: trusts.currentHost()
        verify(chain, host) {
            if (extended != null) extended.checkServerTrusted(chain, authType, socket)
            else delegate.checkServerTrusted(chain, authType)
        }
    }

    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
        val host = engine?.peerHost ?: trusts.currentHost()
        verify(chain, host) {
            if (extended != null) extended.checkServerTrusted(chain, authType, engine)
            else delegate.checkServerTrusted(chain, authType)
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = delegate.acceptedIssuers

    private inline fun verify(chain: Array<X509Certificate>, host: String?, platformCheck: () -> Unit) {
        try {
            platformCheck()
        } catch (e: CertificateException) {
            val leaf = chain.firstOrNull() ?: throw e
            val fp = leaf.fingerprint()
            if (!host.isNullOrBlank() && trusts.isTrusted(host, fp)) return
            throw UntrustedCertificateException(
                host = host?.takeIf { it.isNotBlank() } ?: "unknown host",
                fingerprint = fp,
                subject = leaf.subjectX500Principal.name,
                cause = e,
            )
        }
    }

    companion object {
        /** SHA-256 of the DER encoding — the same notation `adb` and browsers show. */
        fun X509Certificate.fingerprint(): String = try {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(encoded)
            digest.joinToString(":") { "%02X".format(it) }
        } catch (e: CertificateEncodingException) {
            "unavailable"
        }
    }
}
```

The `setHost` interceptor line (HttpFactory.kt:62) can stay as a fallback for the non-extended path. Also refuse to
store an approval for `"unknown host"` (F6 Patch 5 guard: add `|| failure.host == "unknown host"`).

Note: the platform `X509ExtendedTrustManager.checkServerTrusted(…, socket)` additionally applies Network Security
Config per-domain rules. That is desirable, and it is what a stock `SSLContext` would do.

---

### F9 — P1 — Body-read failures become `Ok(body = null)`

- **Where:** `PharosClient.kt:607-613` (`runCatching { it.body.string() }.getOrNull()`).
- **User symptom:** When the connection dies while the body streams (or callTimeout fires mid-body), the user sees
  "The print server returned an error" (printJobs, settings, logon parse `""`), crashes (F5 endpoints), sees "no
  jobs" (costCenters → empty list), or gets an empty balance. None of these is a server error. It is a network failure and
  should say so (Timeout/Offline, retryable).
- **Root cause:** The `IOException` from the body is swallowed and the status line is trusted.
- **Patch (PharosClient.kt, replace `executeRaw` lines 592-618; also covers F10):**

```kotlin
    private suspend fun executeRaw(
        client: OkHttpClient,
        url: HttpUrl,
        method: String,
        body: RequestBody?,
        authHeader: String?,
        upload: Boolean,
    ): RawResponse = try {
        // Whole exchange on IO: `Response.close()` may discard unread bytes from the socket, which
        // must never happen on Main (NetworkOnMainThreadException), and `use` must run even when the
        // caller is cancelled between the response arriving and the body being read.
        withContext(Dispatchers.IO) {
            val builder = Request.Builder().url(url)
            if (authHeader != null) {
                builder.header("Authorization", authHeader)
                builder.header("X-Authorization", authHeader)
            }
            builder.method(method, body)
            client.await(builder.build()).use { response ->
                val text = if (method == "HEAD") null else try {
                    response.body.string()
                } catch (e: IOException) {
                    // A 2xx upload whose *response body* was cut off still created the job: the
                    // status and `Location` header already arrived. Everything else is a network
                    // failure, not an empty document.
                    if (upload && response.code in 200..299) null else throw e
                }
                RawResponse(
                    status = response.code,
                    body = text,
                    headers = response.headers.map { (k, v) -> k to v },
                )
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: IOException) {
        throw e.toPharosFailureException(upload)
    }
```

---

### F10 — P2 — Response leaks and main-thread close on cancellation

- **Where:** `PharosClient.kt:606-613` (`await` then `withContext(IO) { response.use {…} }`), `:522` (`jobContent`:
  `http.await(...).use { … withContext(IO) { copy } }`, so `use` closes on Main), `:726-730` (`resumeWith` after
  a cancel race).
- **User symptom:** None directly visible. After a burst of cancellations (leaving a screen mid-refresh) connections
  stay checked out until the idle timeout. The next requests open new sockets, and `OkHttp: A connection to … was
  leaked` warnings appear. A rare `NetworkOnMainThreadException` can occur if the close discards a body on Main.
- **Root cause:** fact 10/11. If the job is cancelled after `await` returns but before `withContext` dispatches, the
  block (and its `use`) never runs. `resumeWith(success)` on an already-cancelled continuation discards the Response
  unclosed.
- **Patch:** the F1 `await` (`resume(response) { … value.close() }`) plus the F9 `executeRaw` (await and `use` inside
  one `withContext(IO)`). For `jobContent` (replace lines 514-549; also covers F12):

```kotlin
    suspend fun jobContent(target: PharosTarget, jobLocation: String, dest: File): ApiResult<File> {
        val url = target.apiPath(jobLocation, "content")
        val builder = Request.Builder().url(url).get()
        credentials?.headerValue?.let {
            builder.header("Authorization", it)
            builder.header("X-Authorization", it)
        }
        return try {
            withContext(Dispatchers.IO) {
                contentHttp.await(builder.build()).use { response ->
                    if (response.code !in 200..299) {
                        val text = runCatching { response.body.string() }.getOrNull().orEmpty()
                        ApiResult.Err(
                            classify(
                                response.code,
                                text,
                                url,
                                expectedRoute = true,
                                hadCredentials = credentials != null,
                            ),
                            text,
                        )
                    } else {
                        response.body.byteStream().use { input ->
                            dest.outputStream().use { output -> input.copyTo(output) }
                        }
                        ApiResult.Ok(dest, response.code, null)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            ApiResult.Err(e.toPharosFailureException(upload = false).failure)
        }
    }
```

---

### F11 — P0 — Non-IOException on OkHttp's thread kills the process

- **Where:** `PharosTarget.kt:164-184` (`opener()` can throw `SecurityException` when a share grant was revoked, or
  `IllegalStateException`/`IllegalArgumentException` from a provider; `FileInputStream.read` on a revoked FD can throw
  runtime exceptions on some providers). Also `HttpFactory.kt:59-72` (any `IllegalArgumentException` from
  `header(...)`, see F13) and `PharosTarget`-built multipart headers (upload-ux non-ASCII filename).
- **User symptom:** The app crashes mid-upload (no error card). With today's `await`, the `onFailure("canceled due
  to …")` is also discarded because `cancel()` ran first (fact 4).
- **Root cause:** `AsyncCall.run` catches `Throwable`, cancels, reports, then **rethrows** on the dispatcher thread.
- **Patch:** the UploadSource `writeTo` in F3 Patch 1 (wraps opener and read `RuntimeException`s as `IOException`),
  the `addFormDataPart` change in F2, and F13 for the header. As a last-resort guard against unknown interceptors,
  add a first application interceptor in `HttpFactory.build` before everything else:

```kotlin
            .addInterceptor { chain ->
                // OkHttp rethrows any non-IOException on its own thread, which kills the process.
                // Convert programming/provider errors into a failed call the UI can show.
                try {
                    chain.proceed(chain.request())
                } catch (e: IOException) {
                    throw e
                } catch (e: RuntimeException) {
                    throw IOException("Request failed inside the app (${e.javaClass.simpleName}).", e)
                }
            }
```

A `RuntimeException` from `RequestBody.writeTo` runs inside `CallServerInterceptor`, below this interceptor, and
propagates up through `proceed`, so this guard also catches it. It must still be the **first** interceptor
(F13's header failure occurs in the interceptor that sets User-Agent). It does not replace the explicit wrapping in
`UploadSource`, which gives a precise message. Map the resulting `IOException` to `Unknown` (already the `else` branch).

---

### F12 — P2 — PDF preview capped by the 30 s total budget

- **Where:** `PharosClient.kt:522` uses `http` (callTimeout 30 s, which covers the whole body download).
- **User symptom:** Previewing a large scanned job over slow Wi-Fi or cellular always fails after 30 s with a timeout
  (today, possibly an infinite spinner via F1, since `jobContent` uses the same `await`).
- **Root cause:** A total call budget is applied to a large streaming download.
- **Patch (PharosClient.kt, add next to `mutatingHttp`):**

```kotlin
    /** Document download: stall-bounded, not size-bounded. */
    private val contentHttp by lazy {
        http.newBuilder()
            .callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }
```

This is used by the F10 `jobContent` replacement. Cancelling the preview screen cancels the call through `await`.

---

### F13 — P2 — Non-ASCII `Build.MODEL` breaks every request

- **Where:** `HttpFactory.kt:32-33` (UA string), `:65` (`.header("User-Agent", userAgent)`).
- **User symptom:** On a device whose model string contains non-ASCII characters (some regional and OEM builds), every
  request throws `IllegalArgumentException: Unexpected char … in User-Agent value`. Through F11 that crashes the app on
  launch or sign-in.
- **Root cause:** OkHttp header values must be `\t` or `\u0020..\u007e` (fact 9).
- **Patch (HttpFactory.kt, replace lines 32-33):**

```kotlin
    val userAgent: String =
        "MasonPrint/${BuildConfig.VERSION_NAME} (Android ${android.os.Build.VERSION.RELEASE}; ${android.os.Build.MODEL})"
            .asHeaderValue()

    /** OkHttp rejects header values outside printable ASCII; a device name must not break every call. */
    internal fun String.asHeaderValue(): String =
        buildString(length) { this@asHeaderValue.forEach { c -> append(if (c == '\t' || c in '\u0020'..'\u007e') c else '?') } }
```

---

### F14 — P3 — Long-poll shares the Dispatcher

- **Where:** `PharosNotifications.kt:19-22` (`http.newBuilder()` keeps `http.dispatcher`, `maxRequestsPerHost = 5`).
  `uploadHttp`, `deleteHttp` and every derived client share it too.
- **User symptom:** Under load (long-poll + upload + refresh fan-out + balance + devices paging) a sixth call to the
  host waits in the Dispatcher queue. Queue time is not bounded by callTimeout (fact 5), so the UI waits with no
  timeout until a slot frees, which can take up to 125 s behind the long-poll.
- **Patch (PharosNotifications.kt:19-22):**

```kotlin
    private val transport = http.newBuilder().apply {
        interceptors().clear(); networkInterceptors().clear()
    }.dispatcher(okhttp3.Dispatcher())   // its own slot pool: a parked long-poll never starves API calls
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(130, TimeUnit.SECONDS).readTimeout(125, TimeUnit.SECONDS).build()
```

Optionally raise `http.dispatcher.maxRequestsPerHost = 8` in `HttpFactory.build` after `base.build()`.

---

### F15 — P3 — `logout()` swallows cancellation

- **Where:** `PharosClient.kt:225-227`.
- **Root cause:** `runCatching` catches `CancellationException`, so a cancelled sign-out keeps running its caller.
  `execute` already converts every transport failure into `ApiResult.Err`, so the wrapper only hides programming
  errors and cancellation.
- **Patch:**

```kotlin
    suspend fun logout(target: PharosTarget) {
        // Best-effort: `execute` already turns every transport failure into ApiResult.Err.
        execute(target, target.apiPath("logout"), auth = true)
    }
```

---

## 4. Things checked and found OK

- `HttpBytes.awaitBytes` (used by notifications) resumes on `continuation.isActive`, not `call.isCanceled()`, so it is
  **not** affected by F1. It does run the body read inside `onResponse` and resumes with the error, which is correct.
- The network interceptor strips both `Authorization` and `X-Authorization` on cross-origin redirects
  (HttpFactory.kt:73-83). Correct.
- `deleteHttp` (fresh pool, no retry, no redirects) plus `singleAttempt()` for DELETE is the right model. F3 extends it
  to release and PATCH.
- `PersistentCookieJar`: serialised persistence, expiry pruning on read, `clearAll` marks restored, so there is no
  resurrection. No transport issue.
- HTTP logging is HEADERS-only and redacts auth and cookie headers. The notification transport clears interceptors, so
  connection tokens are not logged.
- `PharosTarget.resolve` never leaves the configured host. Off-host absolute URLs are re-rooted, so there is no SSRF to
  internal hostnames.

## 5. Suggested test additions (transport)

The JVM unit tests use plain `ServerSocket`, so no new dependency is needed (or add
`testImplementation("com.squareup.okhttp3:mockwebserver3:5.3.2")`):

1. callTimeout resumes with `Timeout` (F1 + F2). Code is in F1.
2. A POST on a pooled connection is never replayed (F3). Code is in F3.
3. A 200 `text/html` body from `devices`/`deviceById`/`nextPage`/`transactions` returns `Err(Server)` and does not throw (F5).
4. A body truncated after the headers (`Content-Length: 1000`, send 10 bytes, close) returns `Err(Offline|Timeout)`, not
   `Ok(null)` (F9).
5. The `toPharosFailure` table: `InterruptedIOException("timeout")` → Timeout; `SSLPeerUnverifiedException` → TlsFailed;
   `SSLException("Read error")` → Offline; `SSLHandshakeException(cause=UntrustedCertificateException)` → TlsNotTrusted
   with the real host (F2/F6).
6. Cancelling the caller during `await` closes the Response. Assert via `EventListener.connectionReleased` (F10).
