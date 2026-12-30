# 06: Research and test gaps (worker `research-tests`)

Scope: read-only audit of `D:\GitHub\mason-print`. This file is the only one the audit changed. No source, build or CI file was edited.

Provenance tags used on every claim:

- **[fetch: URL]**: verified this session by fetching the URL.
- **[code: path:line]**: verified by reading the repository.
- **[memory]**: from memory and **not verified**. Check it before acting on it.

No test in this document has been compiled or run. There is no shell in this audit. Every test was written against the code as read, and each test says whether it compiles **today** or only **after a named seam** (§B.3) lands.

---

## 0. Headline finding (new, P0): `await()` drops callTimeout failures, so login can hang forever

`PharosClient.await()` resolves the coroutine only when neither side is cancelled:

```kotlin
override fun onFailure(call: Call, e: IOException) {
    if (cont.isCancelled || call.isCanceled()) return      // PharosClient.kt:718
    cont.resumeWith(Result.failure(e))
}
```

In OkHttp 5.3.2, the call timeout is an `AsyncTimeout` whose `timedOut()` calls `this@RealCall.cancel()`. That sets `canceled = true`, so `isCanceled()` returns true. The failure then reaches `onFailure` as `InterruptedIOException("timeout")` from `timeoutExit()`. [fetch: https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/connection/RealCall.kt]

So whenever the **call timeout** is the first timeout to fire, `onFailure` returns early and the continuation never resumes. The coroutine stays suspended until the process dies.

- In the `api` client, `callTimeout` = `connectTimeout` = `readTimeout` = 30 s [code: app/src/main/java/dev/ahnafnafee/masonprint/data/net/HttpFactory.kt:55-57]. The call timeout starts when the call starts (before DNS, connect, TLS and the request write). The read timeout starts only after the request is written. So against a server or middlebox that accepts the connection and never answers, **the call timeout always wins and `logon()` never returns.**
- `Session.signIn` sets `busy = "Signing in"` before the call and clears it only on a result [code: app/src/main/java/dev/ahnafnafee/masonprint/core/Session.kt:573,587,597,657]. Every other entry point is gated on `busy != null`: `signIn` at line 553, `refresh` at 677, `loadDevices` at 1012, `lookUpCode` at 1088, and the upload and release gates. So one hung call freezes the whole app on "Signing in" until the user force-stops it. This matches the reported "login gets stuck".
- The same trap fires in `AsyncCall.run`'s `catch (t: Throwable)` branch. It calls `cancel()` and then `onFailure(...)`, and `onFailure` returns early. It then **rethrows `t` on the OkHttp dispatcher thread** [fetch: RealCall.kt above]. A `SecurityException` from a revoked `content://` grant inside `UploadSource.writeTo` therefore leaves the coroutine hung **and** crashes the process.
- OkHttp's own coroutine bridge resumes unconditionally. Its `onFailure` is just `continuation.resumeWithException(e)`, and `onResponse` closes the response if the continuation was already cancelled. [fetch: https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp-coroutines/src/main/kotlin/okhttp3/coroutines/ExecuteAsync.kt]

Required change (production code; owned by the transport worker, not by this file):

```kotlin
private suspend fun OkHttpClient.await(request: Request): Response =
    suspendCancellableCoroutine { cont ->
        val call = newCall(request)
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                cont.resumeWithException(e)          // ignored if already cancelled; never drop it
            }
            override fun onResponse(call: Call, response: Response) {
                cont.resume(response) { _, value, _ -> value.close() }
            }
        })
    }
```

You can also depend on `com.squareup.okhttp3:okhttp-coroutines:5.3.2` and use `newCall(request).executeAsync()`. Add the mapping fix from §A.1.2 alongside it, so the `InterruptedIOException("timeout")` that now arrives becomes `PharosFailure.Timeout`.

---

## Versions in use [code: gradle/libs.versions.toml, app/build.gradle.kts]

| Item | Version |
|---|---|
| AGP | 9.4.0 |
| Kotlin (and the Compose compiler plugin) | 2.4.10 |
| Compose BOM | 2026.08.00 (material3 pinned separately at 1.5.0-alpha27) |
| kotlinx-coroutines | 1.11.0 (`-android` explicit; **no `-test`**) |
| kotlinx-serialization-json | 1.11.0 |
| OkHttp / logging-interceptor | 5.3.2 |
| WorkManager | 2.11.2 is declared in the catalogue but **not** depended on (app/build.gradle.kts:114-117) |
| compileSdk / targetSdk / minSdk | 37 / 36 / 26 |
| Test dependencies | `junit:4.13.2` only; `unitTests.isReturnDefaultValues = true` |
| Manifest permissions | `INTERNET`, `ACCESS_NETWORK_STATE`, `CAMERA`. No `FOREGROUND_SERVICE*`, no `POST_NOTIFICATIONS` [code: app/src/main/AndroidManifest.xml:4-6] |

---

# Half A: best-practice guidance (version-accurate)

## A.1 OkHttp 5.3.2

### A.1.1 Timeouts and defaults

- Builder defaults: `callTimeout = 0` (no limit), `connectTimeout`, `readTimeout` and `writeTimeout` = 10 000 ms, `pingInterval = 0`, `retryOnConnectionFailure = true`, `fastFallback = true`. [fetch: https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp/src/commonJvmAndroid/kotlin/okhttp3/OkHttpClient.kt]
- The `callTimeout` KDoc: no timeout for complete calls by default, but connect, write and read each have one. For WebSockets and duplex calls it covers only the initial setup. [fetch: OkHttpClient.kt above]
- `callTimeout` covers the whole call, including DNS, connect, TLS, redirects, retries, writing the request and reading the response body. When it fires, OkHttp **cancels the call** and the failure is `InterruptedIOException("timeout")`, with the underlying exception as its cause. [fetch: RealCall.kt: `timedOut() { cancel() }`, `timeoutExit()`]
- `connectTimeout`, `readTimeout` and `writeTimeout` are per-I/O-operation inactivity timeouts, not totals. A read or write that makes no progress for the interval fails with `java.net.SocketTimeoutException` (message `"timeout"` from Okio, or `"connect timed out"` / `"Read timed out"` from the socket). A slow trickle never trips them. [memory]
- `SocketTimeoutException` **extends** `InterruptedIOException`. A mapper that wants both must test `SocketTimeoutException` first, or test the supertype. [memory; standard JDK]

What this means for the app:

- `api` client [code: HttpFactory.kt:55-58]: equal 30 s call, connect and read timeouts make the call timeout the effective limit. Because of §0, that limit currently hangs instead of failing. After fixing §0, either keep `callTimeout` (30 s) and set `readTimeout` to about 20 s so a dead server shows up as a read timeout first, or keep both and map `InterruptedIOException` to `Timeout`.
- `upload` client [code: HttpFactory.kt:104-108]: `writeTimeout` 600 s, `readTimeout` 120 s, `callTimeout` 0. A socket that stops draining sits for **10 minutes** before failing, and the UI shows a frozen progress bar the whole time. A stall needs its own watchdog: "no progress for 30–45 s" means fail with `Timeout(writePhase = true)` and offer Retry. Keep a large `writeTimeout` only as a backstop. 50 MB on a slow uplink (about 1 Mbit/s) takes about 7 minutes of steady progress, and an inactivity timeout does not trip on that. [memory for the throughput arithmetic]

### A.1.2 Exception mapping

`IOException.toPharosFailure` [code: app/src/main/java/dev/ahnafnafee/masonprint/data/net/PharosFailure.kt:111-116] maps only `SocketTimeoutException` to `Timeout`. `InterruptedIOException("timeout")` from the call timeout falls through to `Unknown`. Add this after the `SocketTimeoutException` branch:

```kotlin
is InterruptedIOException -> PharosFailure.Timeout(writePhase)   // callTimeout / AsyncTimeout
```

Also: `IOException("Canceled")` reaches `onFailure` when a call is cancelled for a reason other than coroutine cancellation (for example `AsyncCall` catching a `Throwable`). Treat it as `Unknown`, but make sure it is never swallowed. [fetch: RealCall.kt]

### A.1.3 `retryOnConnectionFailure` and non-idempotent POSTs

Verified from `RetryAndFollowUpInterceptor.recover()` in 5.3.2 [fetch: https://raw.githubusercontent.com/square/okhttp/parent-5.3.2/okhttp/src/commonJvmAndroid/kotlin/okhttp3/internal/http/RetryAndFollowUpInterceptor.kt]:

1. If `retryOnConnectionFailure` is false, OkHttp never retries.
2. If the request had **started sending** and `body.isOneShot()` is true, OkHttp does not retry.
3. OkHttp does not retry on `ProtocolException` or on `InterruptedIOException`, **except** a `SocketTimeoutException` thrown before the request started sending (a connect timeout, so it tries the next route). It also does not retry a handshake failure caused by `CertificateException`, or on `SSLPeerUnverifiedException`.
4. For any other `IOException` (reset, broken pipe, EOF on a pooled connection), it retries if the route planner has another attempt.
5. Separately from `recover()`: **408** is replayed when retries are enabled and the body is not one-shot, and **503 with `Retry-After: 0`** is replayed unless the follow-up body is one-shot.

OkHttp does **not** look at the HTTP method. A multipart `POST {UserUri}/printjobs` whose body says `isOneShot() = false` [code: app/src/main/java/dev/ahnafnafee/masonprint/data/net/PharosTarget.kt:160-162] is replayed after a connection reset. If the server had already stored the document and the reset came before the 201, the student gets **two jobs and may be charged twice at release**. The app already protects `DELETE` with `singleAttempt()` [code: PharosClient.kt:339,704-709] and a dedicated client without retries [code: PharosClient.kt:68-76]. Apply the same to upload, release and patch:

- Make the upload body `isOneShot() = true` (or wrap it with `singleAttempt()`).
- Retry at the application level instead, after re-reading the queue to check whether the job already landed (same name, size and recent submit time).

### A.1.4 `fastFallback` (Happy Eyeballs)

Available in 5.3.2 and **on by default**: `Builder.fastFallback = true`. When true, `RealCall` uses `FastFallbackExchangeFinder`; otherwise it uses `SequentialExchangeFinder`. [fetch: OkHttpClient.kt and RealCall.kt `enterNetworkInterceptorExchange`]

The app does not override it, so it gets IPv4/IPv6 racing, which matters on campus Wi-Fi with broken IPv6 [memory]. No action needed. If you ever write `Dns` or connect logic yourself, keep the call timeout above the per-attempt connect timeout so racing has room to work [memory].

### A.1.5 Connection pool, network switches, `evictAll`, `pingInterval`

- `OkHttpClient`'s own KDoc tells you to call `client.connectionPool().evictAll()` to clear the pool. Clients built with `newBuilder()` **share** the connection pool and dispatcher. [fetch: OkHttpClient.kt]
- The app's `upload` client is `api.newBuilder()`, so it shares the pool with `api` [code: HttpFactory.kt:104]. One `evictAll()` on `http.api.connectionPool` clears both. `deleteHttp` uses its own `ConnectionPool(0, 1, MINUTES)` [code: PharosClient.kt:71].
- The default pool keeps 5 idle connections for 5 minutes [memory]. After a Wi-Fi to cellular switch, a pooled socket bound to the old interface can look healthy. A GET reused on it can then hang until the read timeout (or, today, the call timeout and the §0 hang). OkHttp runs its extensive health check only for non-GET requests [memory].
- Recommendation: register `ConnectivityManager.registerDefaultNetworkCallback` (API 24+, so fine at minSdk 26; needs `ACCESS_NETWORK_STATE`, which is already declared). On `onAvailable` for a **different** `Network`, and on `onLost`, call `http.api.connectionPool.evictAll()`, then trigger a coalesced refresh (§A.5). The repo has no network callback and no `evictAll` [code: grep for `registerDefaultNetworkCallback|evictAll|NetworkCallback` in app/src/main/java: no hits].
- `pingInterval` applies only to **HTTP/2 and WebSocket** connections ("Web socket and HTTP/2 ping interval… By default pings are not sent.") [fetch: OkHttpClient.kt]. It does nothing for HTTP/1.1. Whether `mobileprint.gmu.edu` negotiates h2 is **unverified**. If it does, `pingInterval(15, SECONDS)` on the long-poll client detects dead connections. Otherwise use the network callback above.

### A.1.6 Cancelling calls from coroutines

- Use `suspendCancellableCoroutine` with `invokeOnCancellation { call.cancel() }`, resume unconditionally, and close a response that arrives after cancellation. That is exactly what `okhttp3.coroutines.executeAsync` does [fetch: ExecuteAsync.kt]. The app's `await()` gets cancellation right but drops failures (§0).
- `Call.cancel()` closes the socket, so a blocked `writeTo` on the OkHttp writer thread fails promptly with an `IOException`. `UploadSource.writeTo` has to let that propagate and close its stream in `use {}`. It does both today [code: PharosTarget.kt:168-182].
- Body reading in `executeRaw` runs in `withContext(Dispatchers.IO) { response.use { … body.string() } }` [code: PharosClient.kt:607-613]. `body.string()` is blocking and does **not** react to coroutine cancellation. Only `readTimeout` or `callTimeout` ends a body that stalls mid-stream. That is acceptable once §0 is fixed. [memory for the `string()` semantics]

## A.2 Android long uploads (targetSdk 36, minSdk 26)

| Option | What it needs | Fit for a 1–50 MB upload the user starts |
|---|---|---|
| **`dataSync` foreground service** | From Android 14 (API 34), every FGS must declare a type in the manifest **and** hold that type's permission plus `FOREGROUND_SERVICE` [fetch: https://developer.android.com/develop/background-work/services/fgs/service-types]. `dataSync` needs `FOREGROUND_SERVICE_DATA_SYNC` and `FOREGROUND_SERVICE_TYPE_DATA_SYNC` in `startForeground()`, with no runtime prerequisite. Its description explicitly covers upload or download [fetch: same]. Apps targeting 15+ get **6 h per 24 h**, after which `Service.onTimeout(int,int)` runs and the service must `stopSelf()` within seconds. The timer resets when the user brings the app to the foreground [fetch: https://developer.android.com/develop/background-work/services/fgs/timeout]. An app targeting 15+ cannot start `dataSync` from `BOOT_COMPLETED` [fetch: service-types]. Starting an FGS from the background is restricted on API 31+ [memory]. | **Good.** Start it from the tap (the app is in the foreground), so the 6 h budget is irrelevant for minutes-long uploads. The notification carries progress and **Cancel**. Simplest to bolt on to `Session`. |
| **WorkManager long-running worker** (`CoroutineWorker` + `setForeground(ForegroundInfo(id, n, FOREGROUND_SERVICE_TYPE_DATA_SYNC))`, optionally `setExpedited`) | Same `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_DATA_SYNC` permissions. Override WorkManager's `SystemForegroundService` in the manifest with `android:foregroundServiceType="dataSync"` [memory]. Expedited work on API < 31 runs as an FGS and needs `getForegroundInfo()` [memory]. Survives process death and retries with backoff [memory]. | **Best for durability.** The share-sheet queue persists across process death. This costs the `work-runtime` dependency and its extra permissions (`RECEIVE_BOOT_COMPLETED` and others), which the build file rejected on purpose [code: app/build.gradle.kts:114-117]. That decision should be revisited now that uploads are known to be lost. |
| **User-initiated data transfer (UIDT) job**, API 34+ | `RUN_USER_INITIATED_JOBS`, a `JobService` with `BIND_JOB_SERVICE`, `JobInfo.Builder.setUserInitiated(true)`, `setEstimatedNetworkBytes()` recommended, `setNotification()` while running. Must be **scheduled while the app is visible** (or under the background-activity-start exemptions). Exempt from standby-bucket quotas. The system can still stop it and retry, so persist your state [fetch: https://developer.android.com/develop/background-work/background-tasks/uidt]. **No Jetpack library supports UIDT.** The doc recommends gating on API 34 and falling back to a WorkManager FGS worker [fetch: same]. The same doc says to stay on WorkManager for short, interruptible transfers [fetch: same]. | Overkill. Two code paths (34+ vs 26–33) for transfers that take minutes. |

Recommendation: a `dataSync` FGS (or a WorkManager FGS worker if durability across process death is required) started from the upload tap. It reads from a **copied** file in `cacheDir` (§A.3), shows a determinate progress notification with Cancel, and calls `stopSelf()` in `finally` and in `onTimeout`. On API 33+, `POST_NOTIFICATIONS` is a runtime permission. If it is denied, the FGS still runs but its notification is not shown [memory]. Ask for it at the first upload, not at launch.

## A.3 `content://` grants from `ACTION_SEND` / `ACTION_OPEN_DOCUMENT` [all memory]

- A grant made with `FLAG_GRANT_READ_URI_PERMISSION` on an incoming `ACTION_SEND` or `ACTION_VIEW` intent belongs to the receiving **component instance**. It lasts until that activity (more precisely its task or stack) is finished, and it does **not** survive process death in a dependable way. A `Service` or `Worker` you start does not inherit it unless you pass the URI on with the grant flag in the intent that starts it. Even then, WorkManager `Data` cannot carry a grant.
- `ACTION_OPEN_DOCUMENT` / `ACTION_OPEN_DOCUMENT_TREE` URIs can be persisted with `contentResolver.takePersistableUriPermission(uri, FLAG_GRANT_READ_URI_PERMISSION)`, but only if the returned intent carried `FLAG_GRANT_PERSISTABLE_URI_PERMISSION`. There is a per-app cap on persisted grants (128 historically, 512 on newer releases). `ACTION_GET_CONTENT` and `ACTION_SEND` URIs are **not** persistable.
- The provider can revoke access at any moment, and reads then throw `SecurityException` (a `RuntimeException`, not an `IOException`). Inside OkHttp's `writeTo` that escapes to `AsyncCall`'s `catch (Throwable)`, which rethrows it on the dispatcher thread and crashes the process (§0).
- **When to copy:** whenever the upload might outlive the activity that got the intent: share-sheet queue, FGS, WorkManager, retry after process death. Copy to `cacheDir/uploads/<uuid>` on `Dispatchers.IO` while the grant is alive. Check size against the server's published limit during the copy, and delete the file on success, cancel, or after 24 h. For 1–50 MB that is cheap. For a picker upload started and finished in the foreground, streaming straight from the URI is fine, provided `RuntimeException` is wrapped as `IOException` in the opener.

## A.4 Connectivity awareness [memory unless noted]

- Use `registerDefaultNetworkCallback` and keep a `StateFlow<NetworkState>`. In `onCapabilitiesChanged`, read `NET_CAPABILITY_VALIDATED`, and **`NET_CAPABILITY_CAPTIVE_PORTAL`** to show "Sign in to the Wi-Fi network" instead of a server error. Unvalidated Wi-Fi is the usual cause of HTML-on-every-endpoint (§B.6 test 5).
- When the network becomes validated after being lost, call `evictAll()` (§A.1.5) and run one coalesced refresh. **Do not** gate requests on the callback. Treat it as a hint and let the request decide.
- Captive portals on HTTPS usually show up as a TLS failure, not as HTML. This app's TOFU trust manager [code: HttpFactory.kt:47-49] will then **ask the user to trust the portal's certificate**. When the active network has `NET_CAPABILITY_CAPTIVE_PORTAL` or lacks `VALIDATED`, the TLS prompt should be replaced by "This Wi-Fi needs you to sign in first".

## A.5 Compose state and refresh patterns [memory]

- Collect `Session.state` with `collectAsStateWithLifecycle()` (lifecycle-runtime-compose 2.11.0 is already a dependency [code: app/build.gradle.kts:128]).
- Split **blocking** work (sign-in, release, upload, patch) from **background reads** (refresh, long-poll, devices). Expose `isRefreshing: Boolean` for `PullToRefreshBox(isRefreshing, onRefresh)` (Material 3 1.3+, available in 1.5.0-alpha27). Never disable primary actions on a background read. (Agrees with report #35, queue-release-ux.)
- Run refresh as a **single-flight with one pending rerun**: if a refresh is running, a second request marks it dirty and the current run loops once more. Requests must never be silently dropped. Today `refresh()` returns early when `busy != null` [code: Session.kt:677], so a pull-to-refresh during any busy state does nothing.
- Refresh on resume with `LifecycleResumeEffect` / `repeatOnLifecycle(RESUMED)`, debounced and coalesced into the same single-flight.
- Keep per-route list state with `rememberSaveable` + `SaveableStateHolder` (the `LazyListState` saver) so a reload does not reset scroll.
- Show a stale banner with "Updated N min ago" instead of replacing content with a spinner. Clear the read failure on the next successful read.

## A.6 Coroutine exception handling [code + memory]

- `Session` runs everything in `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)` with **no `CoroutineExceptionHandler`** [code: Session.kt:271,1619]. With `launch` on a SupervisorJob, an uncaught exception goes to the thread's uncaught-exception handler, which on Android **kills the process** [memory].
- `PharosClient` lets `IllegalArgumentException` / `SerializationException` escape from four GET endpoints that call `toJsonObject()` without `runCatching`: `nextPage` [code: PharosClient.kt:258], `devices` [:357], `deviceById` [:377], `transactions` [:437]. `String.toJsonObject()` is `PharosJson.parseToJsonElement(this).jsonObject` [code: app/src/main/java/dev/ahnafnafee/masonprint/data/model/JsonExt.kt:157], which throws on HTML. So a captive portal or proxy error page on "Find printers" **crashes the app**.
- Rules:
  1. Make `PharosClient` total: every parse goes through `runCatching` and returns `ApiResult.Err(NotAPharosServer / Server)`.
  2. Every `busy` / `releasing` / `updatingFinishing` flag is set in a `try { … } finally { clear }`.
  3. Rethrow `CancellationException`, never swallow it (`executeRaw` and `jobContent` already do this [code: PharosClient.kt:544,614]).
  4. Add a scope-level `CoroutineExceptionHandler` that logs to `MpLog` and turns the failure into `failure = Unknown(e)` instead of crashing. This is a last line of defence, not a substitute for rule 1.
- `release`, `patchJobs` and `deleteJobs` parse with `JobOperationResult.from(body)`, which maps an unparseable body to an **empty** result [code: app/src/main/java/dev/ahnafnafee/masonprint/data/model/PharosModels.kt:1010-1023]. An empty result has `failures.isEmpty()`, so a 200 HTML page answering `POST /printjobs/release` can look like **success**. Require a parseable body (array or `Responses`) on 2xx and otherwise return `Err(NotAPharosServer)`. `cost()` has the same shape: `CostEstimate.from` runs `runCatching` and returns empty lines [code: PharosClient.kt:811-812].

---

# Half B: test and CI gap analysis

## B.1 What exists [code: app/src/test/**]

31 JVM unit-test files, all JUnit 4, plus fixture JSON in `app/src/test/resources/gmu/`. They cover parsing (`GmuLivePayloadTest`, `LiveQueueAndCostTest`, `ErrorEnvelopeTest`, `PricedJobTest`, `CostCoverageTest`), pure helpers (`UploadBatchTest`, `RouterTest`, `FailureTextTest`, …), header redaction, the cookie jar, and one real-socket transport test (`ReleaseApiTest`, which uses `com.sun.net.httpserver.HttpServer` with `runBlocking`, including a "DELETE must not replay after 503/307" guard).

There is **no** `app/src/androidTest` directory [code: glob returned nothing].

## B.2 Gaps, ordered by how often they cause "stuck"

| # | Gap | Effect today |
|---|---|---|
| G1 | No test that a request **without an answer** ends | §0 hang ships undetected |
| G2 | No test of the exception→failure mapping for `InterruptedIOException` | callTimeout shows up as `Unknown` |
| G3 | No stalled-upload test (socket stops draining) | 600 s frozen progress bar |
| G4 | No cancel-mid-body test | Cancel cannot be built safely, and there is no proof that the socket and stream close |
| G5 | No mid-body reset / no-replay test for upload | duplicate jobs possible |
| G6 | No non-JSON (captive portal) test on GET endpoints | crash on `devices` / `deviceById` / `transactions` / `nextPage`, false success on `release` |
| G7 | `Session` cannot be tested: `AppGraph(Application)`, `Dispatchers.Main.immediate`, `SecureStore`/`AppPrefs` need a `Context` | the state machine (busy gating, refresh dropping, stale handling) has zero coverage |
| G8 | No coroutines-test dependency | no virtual time, so poll, backoff and debounce cannot be tested |
| G9 | No Compose UI or instrumentation tests | reload UX regressions (#35) are invisible |
| G10 | PR CI never runs R8 (`assembleRelease` only happens at release time) | minify breakage is found on release day |

## B.3 Session testability seams (production changes, owned by other workers)

- **S1: `PharosApi` interface.** Extract the `suspend` methods `Session` calls (`logon`, `refreshUser`, `printJobs`, `nextPage`, `devices`, `deviceById`, `upload`, `cost`, `release`, `patchJobs`, `deleteJobs`, `settings`, `balance`, `transactions`, `watchQueueChanges`, plus `credentials` and `apiVersion`). `PharosClient : PharosApi`. Tests use a hand-written fake whose methods suspend on `CompletableDeferred`s, which is how "never answers" is expressed without sockets.
- **S2: `SessionDeps` + dispatcher.** Change the constructor to `Session(deps: SessionDeps, main: CoroutineDispatcher = Dispatchers.Main.immediate)`, where `SessionDeps` exposes `api: PharosApi`, `target: PharosTarget?`, `prefs: PrefsPort`, `secrets: SecretsPort`, `snapshot: SnapshotPort`. `AppGraph` implements `SessionDeps`. Tests pass `StandardTestDispatcher(testScheduler)` and in-memory ports, and call `Dispatchers.setMain` as well for code that still says `Dispatchers.Main`. Because `isReturnDefaultValues = true`, `Looper.getMainLooper()` returns null in JVM tests, so the real `Dispatchers.Main` cannot be used without `setMain` [memory].
- **S3: stream seam on `UploadSource`.** `ParcelFileDescriptor` cannot be built meaningfully in a JVM unit test (the mockable android.jar returns null from `getFileDescriptor()`). Proposed shape. It is source-compatible with existing callers, because Kotlin prefers the function-type overload over a SAM conversion [memory], and the two JVM signatures differ:

```kotlin
class UploadSource internal constructor(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    private val streams: StreamOpener,
) {
    fun interface StreamOpener { fun open(): java.io.InputStream }

    constructor(fileName: String, mimeType: String, sizeBytes: Long, opener: () -> ParcelFileDescriptor) :
        this(fileName, mimeType, sizeBytes, StreamOpener { ParcelFileDescriptor.AutoCloseInputStream(opener()) })

    // toRequestBody(): isOneShot() = true; writeTo() does
    //   val input = try { streams.open() } catch (e: RuntimeException) { throw IOException("Cannot read $fileName", e) }
    //   input.use { … same 64 KiB loop … }   // and wraps RuntimeException from read() the same way
}
```

- **S4: `SingleFlight` for refresh** (full code in §B.6 test 4). `Session.refresh()` calls `refreshFlight.request()` instead of returning when busy. The refresh body sets `isRefreshing` in `try/finally`.
- **S5: clock / delay injection** for the long-poll and the analysis watcher (`delay(700)`, `delay(500)` [code: Session.kt:301-302]). These already work under `runTest` virtual time once S2 lands, because `delay` uses the test scheduler.

## B.4 R8 / minification risks

1. **Not exercised in PR CI** [code: .github/workflows/ci.yml:61 runs `testDebugUnitTest lintDebug assembleDebug`; release.yml:167-171 runs `assembleRelease` only on manual dispatch]. Add `:app:assembleRelease` to PR CI. Without `keystore.properties` it falls back to the debug key [code: app/build.gradle.kts:61], so it needs no secrets.
2. `proguard-rules.pro` keeps `data.model.**` fields because "the plugin-generated serializer … refers to the fields by name" [code: app/proguard-rules.pro:4-11]. kotlinx-serialization's generated serializers store serial names as string constants, and the library ships consumer rules for `$serializer` and `Companion.serializer()` [memory]. The rule is harmless but stops R8 from shrinking the models. More importantly, the `@Serializable` classes in `core/ReleaseHistory.kt` [code: :8,18,21,25] fall **outside** that keep and depend entirely on the consumer rules. That is probably fine, but a minified smoke test should round-trip one `ReleaseRecord` and one cached `Device` [code: PharosModels.kt:607].
3. The enum `valueOf` keep [code: proguard-rules.pro:14-17] protects nothing: no `valueOf(` / `enumValueOf` call exists in `app/src/main/java` [code: grep]. Harmless.
4. The blanket `-dontwarn okhttp3.internal.platform.**` [code: proguard-rules.pro:20] would also hide a real missing class in OkHttp's Android platform code. OkHttp 5 ships its own R8 rules, so this line could be narrowed to the Conscrypt / BouncyCastle / OpenJSSE warnings only [memory].
5. A `-keep class com.google.mlkit.** { *; }` subtree [code: :29-31] is defensive and costs APK size. It is not a correctness risk.
6. Reflection-free transport: `PharosClient` parses with `JsonObject` lookups (`strCI`, `lngIn`), not reflective decoding, so R8 renaming does not touch the wire format for most models [code: PharosClient.kt imports; PharosModels.kt `from(JsonObject)` factories].

## B.5 Dependencies to add

`gradle/libs.versions.toml`, under `[libraries]`:

```toml
kotlinx-coroutines-test = { group = "org.jetbrains.kotlinx", name = "kotlinx-coroutines-test", version.ref = "coroutines" }
# Production fix for §0 (optional if await() is fixed by hand):
okhttp-coroutines = { group = "com.squareup.okhttp3", name = "okhttp-coroutines", version.ref = "okhttp" }
```

`app/build.gradle.kts`, under `dependencies`:

```kotlin
testImplementation(libs.junit)
testImplementation(libs.kotlinx.coroutines.test)
// implementation(libs.okhttp.coroutines)   // if executeAsync() replaces the hand-written await()
```

The tests below deliberately avoid `mockwebserver3`. Its 5.x socket-policy API has changed between releases and was not verified here. Raw `ServerSocket` plus `com.sun.net.httpserver.HttpServer` (already used by `ReleaseApiTest`) are enough and are stable JDK APIs.

## B.6 Example tests

### Test 1 + 2 + mapping guard: requests that never answer. **Compiles today.**

`app/src/test/java/dev/ahnafnafee/masonprint/data/net/StuckTransportTest.kt`

Expected status today:

- `logon … never answers` is **red**: it hangs until `withTimeoutOrNull`, and the assertion explains why (§0).
- `read timeout …` is **green**.
- `InterruptedIOException maps to Timeout` is **red** until §A.1.2 lands.

Land these tests together with the fixes.

```kotlin
package dev.ahnafnafee.masonprint.data.net

import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Accepts TCP connections and never writes a byte back. With [read] = false it also never reads, so
 * a client writing a large body fills the socket buffers and blocks: the "stalled upload" shape.
 */
internal class BlackHole(private val read: Boolean) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort
    val accepted = CopyOnWriteArrayList<Socket>()

    init {
        thread(isDaemon = true, name = "black-hole-acceptor") {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                accepted += socket
                if (read) {
                    thread(isDaemon = true, name = "black-hole-reader") {
                        try {
                            socket.getInputStream().use { input ->
                                val buffer = ByteArray(8192)
                                while (input.read(buffer) >= 0) { /* discard */ }
                            }
                        } catch (_: IOException) {
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        runCatching { server.close() }
        accepted.forEach { runCatching { it.close() } }
    }
}

class StuckTransportTest {

    @Test(timeout = 20_000)
    fun `logon to a server that accepts and never answers resolves as Timeout instead of hanging`(): Unit = runBlocking {
        BlackHole(read = true).use { hole ->
            // Same ordering as HttpFactory: the call timeout fires before the read timeout.
            // (Production: 30 s / 30 s, where callTimeout starts earlier and always wins.)
            val api = OkHttpClient.Builder()
                .callTimeout(1, TimeUnit.SECONDS)
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build()
            val client = PharosClient(api, api)
            val target = PharosTarget.parse("http://127.0.0.1:${hole.port}")!!

            val result = withTimeoutOrNull(8_000) {
                client.logon(target, Credentials("example", "example-secret"))
            }

            assertNotNull(
                "logon() never returned: await() drops the callTimeout failure because " +
                    "RealCall.timedOut() cancels the call and onFailure checks call.isCanceled()",
                result,
            )
            val failure = (result as ApiResult.Err).failure
            assertTrue("expected PharosFailure.Timeout, got $failure", failure is PharosFailure.Timeout)
            assertFalse((failure as PharosFailure.Timeout).writePhase)
        }
    }

    @Test(timeout = 20_000)
    fun `read timeout on a silent server is reported as a read-phase Timeout`(): Unit = runBlocking {
        BlackHole(read = true).use { hole ->
            val api = OkHttpClient.Builder()
                .callTimeout(0, TimeUnit.SECONDS)
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(1, TimeUnit.SECONDS)
                .build()
            val client = PharosClient(api, api)
            val target = PharosTarget.parse("http://127.0.0.1:${hole.port}")!!

            val result = withTimeoutOrNull(8_000) { client.settings(target) }

            assertNotNull("settings() never returned on a plain read timeout", result)
            assertEquals(PharosFailure.Timeout(writePhase = false), (result as ApiResult.Err).failure)
        }
    }

    @Test
    fun `InterruptedIOException from the call timeout maps to Timeout, not Unknown`() {
        val callTimeout = InterruptedIOException("timeout")
        assertEquals(PharosFailure.Timeout(writePhase = false), callTimeout.toPharosFailure(writePhase = false))
        assertEquals(PharosFailure.Timeout(writePhase = true), callTimeout.toPharosFailure(writePhase = true))
        // Guard the existing behaviour while the mapper is reordered.
        assertEquals(PharosFailure.Timeout(writePhase = true), SocketTimeoutException("timeout").toPharosFailure(writePhase = true))
    }
}
```

### Test 2b + 3 + reset/no-replay: stalled upload, cancel mid-body. **Compiles after S3.**

`app/src/test/java/dev/ahnafnafee/masonprint/data/net/UploadStallAndCancelTest.kt`

Expected status:

- `stalled` is green once S3 lands. A `SocketTimeoutException` after the send has started is not retried [fetch: RetryAndFollowUpInterceptor.kt].
- `cancel` is green once S3 lands (cancellation is already wired).
- `reset mid-body` is **red** until the upload body is one-shot (§A.1.3).

```kotlin
package dev.ahnafnafee.masonprint.data.net

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A lazily generated body of [size] bytes that records when it is closed. Allocates nothing big. */
internal class TrackingInputStream(val size: Long) : InputStream() {
    private var position = 0L
    private val closed = CountDownLatch(1)

    override fun read(): Int {
        if (position >= size) return -1
        position++
        return 0x25
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (position >= size) return -1
        val n = minOf(len.toLong(), size - position).toInt()
        java.util.Arrays.fill(b, off, off + n, 0x25.toByte())
        position += n
        return n
    }

    override fun close() {
        closed.countDown()
    }

    fun awaitClosed(timeout: Long, unit: TimeUnit): Boolean = closed.await(timeout, unit)
}

class UploadStallAndCancelTest {

    private fun targetFor(port: Int): PharosTarget =
        PharosTarget.parse("http://127.0.0.1:$port")!!.apply { setUserUriFromValue("/users/example") }

    @Test(timeout = 30_000)
    fun `an upload whose server stops reading fails as a write-phase Timeout and is not replayed`(): Unit = runBlocking {
        BlackHole(read = false).use { hole ->
            val stream = TrackingInputStream(64L * 1024 * 1024)   // far larger than loopback socket buffers
            val source = UploadSource("scan.pdf", "application/pdf", stream.size, UploadSource.StreamOpener { stream })
            // Production is writeTimeout 600 s; 2 s keeps the same code path inside a unit test.
            val http = OkHttpClient.Builder()
                .connectTimeout(2, SECONDS)
                .writeTimeout(2, SECONDS)
                .readTimeout(2, SECONDS)
                .callTimeout(0, SECONDS)
                .build()
            val client = PharosClient(http, http)

            val result = withTimeoutOrNull(20_000) { client.upload(targetFor(hole.port), source, "{}") { } }

            assertNotNull("upload never returned against a stalled socket", result)
            assertEquals(PharosFailure.Timeout(writePhase = true), (result as ApiResult.Err).failure)
            assertEquals("a stalled POST must not be silently replayed", 1, hole.accepted.size)
            assertTrue("source stream left open after the stall", stream.awaitClosed(2, SECONDS))
        }
    }

    @Test(timeout = 30_000)
    fun `cancelling the coroutine mid-body closes the socket and the source stream promptly`(): Unit = runBlocking {
        val received = AtomicLong()
        val firstBytes = CountDownLatch(1)
        val serverSawClose = CountDownLatch(1)
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true, name = "slow-reader") {
                try {
                    server.accept().use { socket ->
                        val input = socket.getInputStream()
                        val buffer = ByteArray(8192)
                        try {
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (received.addAndGet(n.toLong()) > 512 * 1024) firstBytes.countDown()
                                Thread.sleep(5)   // ~1.6 MB/s, so a 64 MB body would take ~40 s
                            }
                        } catch (_: IOException) {
                        }
                    }
                } catch (_: IOException) {
                }
                serverSawClose.countDown()
            }

            val stream = TrackingInputStream(64L * 1024 * 1024)
            val source = UploadSource("big.pdf", "application/pdf", stream.size, UploadSource.StreamOpener { stream })
            val http = OkHttpClient.Builder().writeTimeout(30, SECONDS).readTimeout(30, SECONDS).build()
            val client = PharosClient(http, http)
            val progress = AtomicReference(0f)

            val job = launch(Dispatchers.IO) {
                client.upload(targetFor(server.localPort), source, "{}") { progress.set(it) }
            }

            assertTrue("server never received the first 512 KB", firstBytes.await(10, SECONDS))
            val started = System.nanoTime()
            job.cancelAndJoin()
            val tookMs = (System.nanoTime() - started) / 1_000_000

            assertTrue("cancelAndJoin took $tookMs ms", tookMs < 2_000)
            assertTrue("server never saw the connection close after cancel", serverSawClose.await(3, SECONDS))
            assertTrue("source stream left open after cancel", stream.awaitClosed(3, SECONDS))
            val atCancel = progress.get()
            Thread.sleep(300)
            assertEquals("progress kept advancing after cancel", atCancel, progress.get())
            assertTrue("upload claimed completion although it was cancelled", progress.get() < 1f)
        }
    }

    @Test(timeout = 30_000)
    fun `a connection reset mid-body is reported once and never replayed as a second job`(): Unit = runBlocking {
        val connections = CopyOnWriteArrayList<Long>()
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true, name = "resetting-server") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    thread(isDaemon = true) {
                        var total = 0L
                        try {
                            val input = socket.getInputStream()
                            val buffer = ByteArray(8192)
                            while (total < 1024 * 1024) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                total += n
                            }
                            socket.setSoLinger(true, 0)   // RST, as a flaky middlebox would
                        } catch (_: IOException) {
                        } finally {
                            connections += total
                            runCatching { socket.close() }
                        }
                    }
                }
            }

            val stream = TrackingInputStream(8L * 1024 * 1024)
            val source = UploadSource("doc.pdf", "application/pdf", stream.size, UploadSource.StreamOpener { stream })
            val http = OkHttpClient.Builder().writeTimeout(5, SECONDS).readTimeout(5, SECONDS).build()
            val client = PharosClient(http, http)

            val result = withTimeoutOrNull(20_000) { client.upload(targetFor(server.localPort), source, "{}") { } }

            assertNotNull("upload never returned after a reset", result)
            assertTrue("a reset must surface as an error, got $result", result is ApiResult.Err)
            Thread.sleep(300)   // let a replay, if any, reach the server
            assertEquals(
                "OkHttp replayed the multipart POST (isOneShot=false + retryOnConnectionFailure): duplicate job risk",
                1,
                connections.size,
            )
        }
    }
}
```

### Test 4: refresh requested while busy. **Compiles after S4** (adds one small production class) **and §B.5** (coroutines-test).

Proposed production class `app/src/main/java/dev/ahnafnafee/masonprint/core/SingleFlight.kt`:

```kotlin
package dev.ahnafnafee.masonprint.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * At most one [block] in flight. A request that arrives while one is running is not dropped: it
 * marks the flight dirty and the running coroutine loops exactly once more. Any number of requests
 * during one run therefore collapse into a single rerun.
 */
class SingleFlight(
    private val scope: CoroutineScope,
    private val block: suspend () -> Unit,
) {
    private val lock = Any()
    private var running: Job? = null
    private var pending = false

    val isRunning: Boolean get() = synchronized(lock) { running?.isActive == true }

    fun request(): Job = synchronized(lock) {
        running?.takeIf { it.isActive }?.let { current ->
            pending = true
            return current
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            try {
                do {
                    block()
                } while (takePendingOrRetire(self))
            } finally {
                // Failure or cancellation: retire so the next request starts fresh.
                synchronized(lock) {
                    if (running === self) {
                        running = null
                        pending = false
                    }
                }
            }
        }
        running = job
        job.start()
        job
    }

    private fun takePendingOrRetire(self: Job): Boolean = synchronized(lock) {
        if (pending) {
            pending = false
            true
        } else {
            if (running === self) running = null
            false
        }
    }
}
```

Test `app/src/test/java/dev/ahnafnafee/masonprint/core/SingleFlightTest.kt`:

```kotlin
package dev.ahnafnafee.masonprint.core

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SingleFlightTest {

    @Test
    fun `refresh requested while one is in flight runs exactly once more and is never dropped`() = runTest {
        var runs = 0
        val firstRunGate = CompletableDeferred<Unit>()
        val flight = SingleFlight(this) {
            runs++
            if (runs == 1) firstRunGate.await()   // the first refresh is "busy" on the network
        }

        flight.request()
        runCurrent()
        assertTrue(flight.isRunning)

        // Pull-to-refresh, resume, and a long-poll notification all arrive while busy.
        flight.request()
        flight.request()
        flight.request()

        firstRunGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("three requests during one run must collapse into exactly one rerun", 2, runs)
        assertFalse(flight.isRunning)
    }

    @Test
    fun `a failing refresh does not leave the flight stuck busy`() = runTest {
        val errors = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(
            StandardTestDispatcher(testScheduler) + SupervisorJob() +
                CoroutineExceptionHandler { _, e -> errors += e },
        )
        var runs = 0
        val flight = SingleFlight(scope) {
            runs++
            if (runs == 1) throw IllegalArgumentException("HTML where JSON was expected")
        }

        flight.request()
        advanceUntilIdle()
        assertFalse("busy must clear after a failure", flight.isRunning)
        assertEquals(1, errors.size)

        flight.request()
        advanceUntilIdle()
        assertEquals("the next request must start a fresh run", 2, runs)
        scope.cancel()
    }

    @Test
    fun `cancelling an in-flight refresh clears busy so the next request runs`() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        var runs = 0
        val flight = SingleFlight(scope) {
            runs++
            if (runs == 1) awaitCancellation()   // a call that never answers
        }

        val first = flight.request()
        runCurrent()
        assertTrue(flight.isRunning)

        first.cancel()
        advanceUntilIdle()
        assertFalse(flight.isRunning)

        flight.request()
        advanceUntilIdle()
        assertEquals(2, runs)
        scope.cancel()
    }
}
```

Session-level follow-up once S1 and S2 land (sketch. It names the interfaces proposed in §B.3, so it **does not compile until they exist**):

```kotlin
// FakePharosApi.logonResult = CompletableDeferred<ApiResult<PharosUser>>()  // never completed
// val session = Session(FakeDeps(api = fake), main = StandardTestDispatcher(testScheduler))
// session.signIn("u", "p", remember = false); runCurrent()
// assertEquals("Signing in", session.state.value.busy)
// session.refresh(); runCurrent()                      // today: silently dropped
// fake.logonResult.complete(ApiResult.Err(PharosFailure.Timeout(false))); advanceUntilIdle()
// assertNull(session.state.value.busy)                 // busy cleared on every exit path
// assertEquals(1, fake.printJobsCalls)                 // the queued refresh ran exactly once after sign-in
```

### Test 5: captive-portal non-JSON body on every endpoint. **Compiles today.**

Expected status today: **red**, and the failure message lists every offending endpoint:

- `nextPage`, `devices`, `deviceById` and `transactions` throw.
- `clientText`, `balance`, `costCenters`, `cost`, `release` and `patchJobs` return `Ok`.

`probe`, `settings`, `logon`, `refreshUser`, `printJobs` and `deleteJobs` already return `Err`. `gatewayStart` is excluded because its body is legitimately free text, and `logout` is excluded because it is best-effort.

`app/src/test/java/dev/ahnafnafee/masonprint/data/net/CaptivePortalTest.kt`

```kotlin
package dev.ahnafnafee.masonprint.data.net

import com.sun.net.httpserver.HttpServer
import dev.ahnafnafee.masonprint.data.model.Page
import dev.ahnafnafee.masonprint.data.model.PrintJob
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptivePortalTest {

    private class Endpoint(val name: String, val call: suspend () -> ApiResult<*>)

    private val portalHtml =
        """<!DOCTYPE html><html><head><title>Wi-Fi sign-in</title></head>""" +
            """<body><form action="/portal/accept" method="post"><button>Accept terms</button></form></body></html>"""

    /**
     * [redirect] = true: every API path answers 302 to /portal/login, which answers 200 HTML (the
     * classic hotel/campus portal). [redirect] = false: every path answers 200 HTML directly (a
     * transparent proxy error page).
     */
    private fun portal(redirect: Boolean): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (redirect && !exchange.requestURI.path.startsWith("/portal")) {
                exchange.responseHeaders.add("Location", "/portal/login")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            } else {
                val body = portalHtml.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        server.start()
        return server
    }

    private fun endpoints(client: PharosClient, target: PharosTarget): List<Endpoint> = listOf(
        Endpoint("probe") { client.probe(target) },
        Endpoint("settings") { client.settings(target) },
        Endpoint("clientText") { client.clientText(target) },
        Endpoint("logon") { client.logon(target, Credentials("example", "example-secret")) },
        Endpoint("refreshUser") { client.refreshUser(target) },
        Endpoint("printJobs") { client.printJobs(target, 0) },
        Endpoint("nextPage") {
            client.nextPage(
                target,
                Page(emptyList<PrintJob>(), 100L, null, "/users/example/printjobs?Skip=50&PageSize=50"),
            )
        },
        Endpoint("devices") { client.devices(target) },
        Endpoint("deviceById") { client.deviceById(target, "PRN-0001") },
        Endpoint("balance") { client.balance(target, null) },
        Endpoint("transactions") { client.transactions(target, 0) },
        Endpoint("costCenters") { client.costCenters(target, "") },
        Endpoint("cost") { client.cost(target, """{"PrintJobs":[{"Location":"/printjobs/example"}]}""") },
        Endpoint("release") {
            client.release(target, """{"PrintJobs":[{"Location":"/printjobs/example"}],"Device":"/devices/example"}""")
        },
        Endpoint("patchJobs") { client.patchJobs(target, """{"PrintJobs":[{"Location":"/printjobs/example"}]}""") },
        Endpoint("deleteJobs") { client.deleteJobs(target, """{"PrintJobs":[{"Location":"/printjobs/example"}]}""") },
    )

    @Test(timeout = 60_000)
    fun `every endpoint turns a captive-portal HTML answer into an error, never a crash or a fake success`(): Unit =
        runBlocking {
            val problems = mutableListOf<String>()
            for (redirect in listOf(false, true)) {
                val server = portal(redirect)
                try {
                    val http = OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build()
                    val client = PharosClient(http, http).apply { credentials = Credentials("example", "example-secret") }
                    val target = PharosTarget.parse("http://127.0.0.1:${server.address.port}")!!
                    target.setUserUriFromValue("/users/example")

                    for (endpoint in endpoints(client, target)) {
                        val outcome = try {
                            endpoint.call()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            problems += "redirect=$redirect ${endpoint.name}: threw ${t::class.java.simpleName} " +
                                "(escapes into Session's SupervisorJob scope and crashes the process)"
                            continue
                        }
                        if (outcome !is ApiResult.Err) {
                            problems += "redirect=$redirect ${endpoint.name}: returned ${outcome::class.java.simpleName} " +
                                "for an HTML body"
                        }
                    }
                } finally {
                    server.stop(0)
                }
            }
            assertTrue(problems.joinToString(separator = "\n", prefix = "\n"), problems.isEmpty())
        }

    @Test(timeout = 20_000)
    fun `an HTML 200 to release is never reported as a successful release`(): Unit = runBlocking {
        val server = portal(redirect = false)
        try {
            val http = OkHttpClient()
            val client = PharosClient(http, http).apply { credentials = Credentials("example", "example-secret") }
            val target = PharosTarget.parse("http://127.0.0.1:${server.address.port}")!!
            val result = client.release(
                target,
                """{"PrintJobs":[{"Location":"/printjobs/example"}],"Device":"/devices/example"}""",
            )
            val looksReleased = result is ApiResult.Ok && result.value.failures.isEmpty()
            assertTrue(
                "JobOperationResult.from(html) is EMPTY, failures is empty, so the UI would say 'released'",
                !looksReleased,
            )
        } finally {
            server.stop(0)
        }
    }
}
```

## B.7 CI changes (`.github/workflows/ci.yml`)

1. Replace the build step [code: ci.yml:60-61] with:
   ```yaml
   - name: Unit tests + lint + debug and minified release build
     run: ./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease --stacktrace --no-daemon
   ```
   `assembleRelease` runs R8 with the debug-key fallback [code: app/build.gradle.kts:61], so it needs no secrets and catches minify breakage on every PR (G10).
2. Always upload the test report, not only on failure, and include the XML results so annotations work:
   ```yaml
   - name: Upload test report
     if: always()
     uses: actions/upload-artifact@v7
     with:
       name: test-report
       path: |
         app/build/reports/tests/
         app/build/test-results/
       if-no-files-found: ignore
   ```
3. Add a global guard against hanging tests. A new §0-style hang should fail the run in minutes, not after GitHub's 6 h default. Set `timeout-minutes: 30` on the `test` job, and in `app/build.gradle.kts`:
   ```kotlin
   testOptions {
       unitTests.isReturnDefaultValues = true
       unitTests.all { it.systemProperty("kotlinx.coroutines.test.default_timeout", "30s") }   // [memory] runTest default-timeout property
   }
   ```
4. Later: a separate nightly job runs Compose UI tests (`connectedDebugAndroidTest`) on an API 34 emulator (for example via `reactivecircus/android-emulator-runner` [memory]). It covers the pull-to-refresh, stale banner and upload-cancel flows from reports #30 and #35 (G9). It is not worth blocking PRs on.

## B.8 Order of work

1. Fix §0 `await()` and land Test 1 alongside it.
2. Map `InterruptedIOException` to `Timeout` and land the mapping test.
3. Make `PharosClient` total for HTML bodies and land Test 5.
4. Make the upload body one-shot, add the stream seam S3 and wrap `RuntimeException`, then land the stall, cancel and reset tests.
5. Add `SingleFlight`, wrap `busy` in `try/finally`, add coroutines-test, and land Test 4.
6. Add the S1/S2 seams and the Session-level tests.
7. Add the network callback with `evictAll()`, and a `dataSync` FGS with a copy-to-cache upload path.
8. Make the CI changes in §B.7.
