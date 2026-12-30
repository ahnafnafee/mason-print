# 04 — Upload path audit: picker/share → UploadSource → Session.uploadAll → progress → result → queue → price

Read-only audit by worker `upload-ux`. This file is the only output. No source file was changed.
Verdict: **needs_changes**. There are 3 P0 issues (a crash or a permanently stuck state), 8 P1 issues (the
"stuck" and "doesn't flow" reports) and 6 P2/P3 issues.

All paths are relative to `app/src/main/java/dev/ahnafnafee/masonprint/` unless they start with `app/`.
Library versions come from `gradle/libs.versions.toml`: OkHttp **5.3.2**, WorkManager 2.11.2 (in the catalog but
**not** a dependency, see `app/build.gradle.kts:114-117`). Builds use minSdk 26 and targetSdk 36.

---

## 0. How the path works today

1. **Entry.** The picker is `MainActivity.kt:78-80` (`OpenMultipleDocuments`, `*/*`). Shares arrive through
   `MainActivity.kt:149-178` and `sharedStreams()` at `:191-217`. Both paths call `queueDocuments()` (`:219-222`),
   which calls `takePersistableUriPermission` inside `runCatching`. That call fails silently for share grants
   because they are never persistable. The URI is then added to the in-memory `sharedUris` (`:60`), which is
   saved only to `savedInstanceState` (`:86`, `:155-159`).
2. **Gate.** The `LaunchedEffect` at `MainActivity.kt:113-125` waits for
   `signedIn && busy == null && upload == null && !preparingShare` and then calls `submit()`.
3. **Resolve.** `submit()` (`:225-245`) runs `UploadFactory.fromUri(this@MainActivity, …)` on IO. It passes the
   **Activity** context, and `UploadFactory.kt:27-32` captures that context in the opener lambda. The factory
   probes once, closes the descriptor, and then calls `session.uploadAll(sources)`.
4. **Send.** `Session.uploadAll` (`core/Session.kt:875-1007`) reserves `upload = UploadProgress()` and
   `busy = "Sending …"` (`:914-926`). It then launches one coroutine in `scope` (`:927`), which is
   `SupervisorJob + Main.immediate` (`:271`) with **no exception handler**. Files are sent one at a time through
   `graph.api.upload` (`:951-956`).
5. **Wire.** `PharosClient.upload` (`data/net/PharosClient.kt:276-304`) builds the multipart body with
   `Headers.headersOf(...)` (`:283-295`) and `execute(..., upload = true)`, which uses `uploadHttp` (`:563`). The
   body comes from `UploadSource.toRequestBody` (`data/net/PharosTarget.kt:155-185`): `isOneShot = false`
   (`:162`), the opener is called inside `writeTo` (`:168`), and progress is reported every 256 KB (`:176`).
6. **Transport.** `HttpFactory.kt:104-108` sets writeTimeout to 600 s, readTimeout to 120 s and callTimeout to 0.
   `retryOnConnectionFailure(true)` and redirect following come from the base client (`HttpFactory.kt:58`).
7. **UI.** `ui/UploadQueueStatus.kt:35-50` shows the progress card with no buttons. `:51-86` shows the
   "needs attention" card with only Dismiss and Details. `ui/QueueScaffold.kt:271` hides the FAB while
   `upload != null`.
8. **After.** The final state write is at `Session.kt:986-1004`, followed by **one** `refresh()` (`:1005`).
   `refresh()` returns silently if `busy != null` (`:677`). `applyJobsPage` then starts `watchAnalysis()`
   (`:781`, `:800-819`), which polls until `stillAwaitsCosting` is false. That is the point where the price
   appears.

---

## 1. Findings index

| ID | Sev | Title | Primary evidence |
|---|---|---|---|
| U1 | **P0** | A non-ASCII file name crashes the app | `PharosClient.kt:288-292`, `UploadFactory.kt:78-80` |
| U2 | **P0** | A RuntimeException from the opener or `toMediaType` inside `writeTo` crashes the app (OkHttp rethrows it) | `PharosTarget.kt:156,164-184` |
| U3 | **P0** | The batch coroutine has no try/finally, so any unexpected throw crashes or leaves `upload != null` forever | `Session.kt:927-1006`, `:271` |
| U4 | P1 | OkHttp can silently replay the POST, which creates duplicate jobs. A redirect to a captive portal can report a false success | `PharosTarget.kt:162`, `HttpFactory.kt:58,104-108`, `PharosClient.kt:584,704-709` |
| U5 | P1 | No stall watchdog: a dead socket freezes the bar for up to 600 s, plus 120 s more after 100% | `HttpFactory.kt:105-107` |
| U6 | P1 | No Cancel anywhere | `UploadQueueStatus.kt:35-50`, `Session.kt` (no `cancelUpload`) |
| U7 | P1 | Stuck at "Finishing upload" after 100% with no explanation. Read-phase timeouts are reported as write-phase | `UploadBatch.kt:72`, `UploadQueueStatus.kt:42-43`, `PharosClient.kt:617,696-699` |
| U8 | P1 | The upload does not survive backgrounding (cached-app freezer, process death) because there is no foreground service | `AndroidManifest.xml:4-6`, `app/build.gradle.kts:114-117` |
| U9 | P1 | The share queue is not durable (memory/Bundle only, non-persistable grants) and is invisible while signed out | `MainActivity.kt:60,86,155-159,219-222,247-251` |
| U10 | P1 | A failed upload has no Retry, even though `UploadSource` was built to be re-openable | `UploadQueueStatus.kt:51-86`, `PharosTarget.kt:141-146` |
| U11 | P1 | The post-batch refresh can be skipped, so the job and its price never appear | `Session.kt:1005,677,810` |
| U12 | P2 | A file of unknown size shows "Uploading · 0%" for the whole transfer | `PharosTarget.kt:165,176`, `UploadBatch.kt:71-72` |
| U13 | P2 | `UploadSource` captures the Activity context, which leaks it and ties Retry to a dead Activity | `MainActivity.kt:231`, `UploadFactory.kt:27-32` |
| U14 | P2 | Share pickup is gated on the global `busy`, so it waits behind background refreshes | `MainActivity.kt:113-114,235` |
| U15 | P2 | `submit()` discards shared URIs even when `uploadAll` returns without doing anything | `MainActivity.kt:236-237`, `Session.kt:876-877` |
| U16 | P2 | Failure copy is wrong for uploads ("check the spelling of the address"; a read timeout says "probably not accepted") | `FailureText.kt:52-55` |
| U17 | P3 | A stale pooled socket fails the first upload after idle once the body is one-shot. Needs a dedicated pool | `PharosClient.kt:68-76` (precedent for DELETE) |

---

## 2. Findings in detail

### U1 — P0 — A non-ASCII file name crashes the app  *(item f)*

- **Where:** `data/net/PharosClient.kt:288-292`
  ```kotlin
  .addPart(
      Headers.headersOf(
          "Content-Disposition",
          "form-data; name=\"Content\"; filename=\"${source.fileName.replace("\"", "")}\"",
      ),
  ```
  `UploadFactory.sanitize` (`core/UploadFactory.kt:78-80`) strips `" \ /` and CR/LF but keeps every
  non-ASCII character.
- **What the user sees:** They share `Résumé.pdf`, `Lab 3 – Report.docx` (en dash), `Kevin’s notes.pdf` (curly
  apostrophe, which macOS, iOS and Word insert by default), or any CJK, Arabic or emoji name. The app closes
  immediately. On relaunch the share is gone, because `sharedUris` was cleared before `uploadAll` ran
  (`MainActivity.kt:236-237`).
- **Cause:** OkHttp's `Headers.headersOf` validates every value and throws `IllegalArgumentException("Unexpected char
  0x.. at .. in Content-Disposition value")` for anything outside printable ASCII. The throw happens on the Main
  thread inside the coroutine launched at `Session.kt:927`. That scope (`:271`) has a `SupervisorJob` and no
  `CoroutineExceptionHandler`, so the exception reaches the thread's default handler and the process dies.
- **Fix:** Use `MultipartBody.Builder.addFormDataPart(name, filename, body)`. OkHttp's
  `MultipartBody.Part.createFormData` quotes the name (escaping `"`, CR and LF as `%22`, `%0D`, `%0A`) and adds
  the header with `Headers.Builder().addUnsafeNonAscii(...)`, so UTF-8 names go on the wire unchanged. Browsers do
  the same thing, including GMU's own Print Center bundle, which uploads with `FormData`. The server therefore
  already accepts it.

```kotlin
// data/net/PharosClient.kt — replace lines 276-304
suspend fun upload(
    target: PharosTarget,
    source: UploadSource,
    metaDataJson: String,
    onProgress: (fraction: Float) -> Unit,
    onHeartbeat: (bytesSent: Long) -> Unit = {},
): ApiResult<UploadOutcome> {
    val user = target.userUri ?: return ApiResult.Err(PharosFailure.NotFound("{UserUri} not yet known. Sign in first"))
    val body = try {
        MultipartBody.Builder().setType(MultipartBody.FORM)
            // addFormDataPart quotes the value and uses addUnsafeNonAscii, so "Résumé – 报告.pdf"
            // is sent as UTF-8, exactly as a browser's FormData sends it, instead of throwing
            // IllegalArgumentException from Headers.headersOf on the main thread (crash, U1).
            .addFormDataPart(
                "MetaData",
                null,
                metaDataJson.toRequestBody("application/json; charset=utf-8".toMediaType()),
            )
            .addFormDataPart("Content", source.fileName, source.toRequestBody(onProgress, onHeartbeat))
            .build()
    } catch (e: IllegalArgumentException) {
        // Belt and braces: no request-building problem may escape as a RuntimeException.
        return ApiResult.Err(PharosFailure.Unknown(e))
    }
    return when (val r = execute(target, uploadUrl(user), method = "POST", body = body, upload = true)) {
        is ApiResult.Err -> r
        is ApiResult.Ok -> ApiResult.Ok(
            UploadOutcome(r.status, r.value.firstOrNull { it.first.equals("Location", true) }?.second),
            r.status,
            r.body,
        )
    }
}
```

Test (JVM, `data/net/MultipartNameTest.kt`):

```kotlin
class MultipartNameTest {
    @Test fun nonAsciiFileNameBuildsAndIsUtf8OnTheWire() {
        val name = "Résumé – 报告 Kevin’s.pdf"
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("Content", name, "x".toRequestBody("application/pdf".toMediaType()))
            .build()
        val buf = okio.Buffer().also { body.writeTo(it) }
        assertTrue(buf.readUtf8().contains("filename=\"$name\""))
    }

    @Test fun quotesAndNewlinesAreEscapedNotInjected() {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("Content", "a\"b\r\nX-Evil: 1.pdf", "x".toRequestBody(null))
            .build()
        val text = okio.Buffer().also { body.writeTo(it) }.readUtf8()
        assertFalse(text.contains("\r\nX-Evil"))
        assertTrue(text.contains("a%22b%0D%0AX-Evil"))
    }
}
```

---

### U2 — P0 — A RuntimeException inside `writeTo` crashes the app  *(item g)*

- **Where:** `data/net/PharosTarget.kt:164-184` (`opener()` at `:168`, `input.read` at `:172`) and `:156`
  (`mimeType.toMediaType()`).
- **What the user sees:** The app closes in the middle of an upload. This happens most often when Retry or a
  delayed share opens a URI whose grant has been revoked, which throws `SecurityException`. It also happens when
  a cloud provider (Drive, OneDrive) throws `IllegalStateException` or `IllegalArgumentException` from
  `openFileDescriptor`, or when a provider supplied a malformed MIME type that reaches
  `toMediaType()`.
- **Cause:** `writeTo` and `contentType()` run on OkHttp's dispatcher thread. In OkHttp 4 and 5,
  `RealCall.AsyncCall.run` catches `Throwable`, cancels the call, reports
  `IOException("canceled due to …")` to `onFailure`, and then **rethrows the original throwable**. The
  dispatcher thread has no handler, so the process crashes. Only `IOException` is safe to throw from a
  `RequestBody`.
  A second problem: an `IOException` from `input.read` (a provider pipe that broke, EIO) currently goes through
  `toPharosFailure` and is reported as **Offline** or **Unknown**, so a local file problem is described as a
  network problem.
- **Fix:** Wrap every opener and read failure, of either kind, in a dedicated `IOException` subclass. Map it to a
  new `PharosFailure.SourceUnreadable`, and never call `toMediaType()` on untrusted input.

```kotlin
// data/net/PharosTarget.kt — add above UploadSource
/** The document could not be read on this phone: revoked grant, deleted file, broken provider pipe. */
class UploadSourceUnreadable(val fileName: String, cause: Throwable) :
    IOException("Cannot read $fileName (${cause.javaClass.simpleName}: ${cause.message})", cause)
```

```kotlin
// data/net/PharosTarget.kt — replace UploadSource (lines 147-186)
class UploadSource(
    val fileName: String,
    val mimeType: String,
    val sizeBytes: Long,
    /** Set when this source is backed by a [dev.ahnafnafee.masonprint.core.PendingUploads] entry. */
    val pendingId: String? = null,
    private val opener: () -> ParcelFileDescriptor,
) {
    val extension: String get() = fileName.substringAfterLast('.', "").lowercase()

    /** Opens a fresh descriptor; every failure, checked or not, surfaces as [UploadSourceUnreadable]. */
    fun open(): ParcelFileDescriptor = try {
        opener()
    } catch (e: IOException) {
        throw UploadSourceUnreadable(fileName, e)
    } catch (e: RuntimeException) { // SecurityException, IllegalStateException, IllegalArgumentException …
        throw UploadSourceUnreadable(fileName, e)
    }

    fun toRequestBody(
        onProgress: (Float) -> Unit,
        onHeartbeat: (Long) -> Unit = {},
    ): RequestBody = object : RequestBody() {
        // toMediaType() throws IllegalArgumentException on a malformed provider type, and this runs on
        // OkHttp's thread where an unchecked throw kills the process (U2).
        private val type = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()

        override fun contentType() = type

        override fun contentLength(): Long = if (sizeBytes > 0) sizeBytes else -1L

        // ONE-SHOT ON PURPOSE (U4). The body *can* be re-read, but letting OkHttp re-send it silently
        // after the server may already have created the job is how duplicate jobs happen. Retries are
        // the user's decision (Retry button) and go through queue reconciliation first.
        override fun isOneShot(): Boolean = true

        override fun writeTo(sink: BufferedSink) {
            val total = if (sizeBytes > 0) sizeBytes else -1L
            var written = 0L
            var lastReport = 0L
            open().use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        // A read failure is the *file's* fault, not the network's. Classify it so.
                        val n = try {
                            input.read(buffer)
                        } catch (e: IOException) {
                            throw UploadSourceUnreadable(fileName, e)
                        } catch (e: RuntimeException) {
                            throw UploadSourceUnreadable(fileName, e)
                        }
                        if (n < 0) break
                        sink.write(buffer, 0, n) // network IOExceptions propagate untouched
                        written += n
                        onHeartbeat(written) // every 64 KB: drives the stall watchdog (U5)
                        if (written - lastReport >= 256 * 1024) {
                            lastReport = written
                            onProgress(if (total > 0) (written.toFloat() / total).coerceIn(0f, 0.999f) else -1f)
                        }
                    }
                }
            }
            onProgress(1f)
        }
    }
}
```

Note: `onProgress(-1f)` means "unknown total". See U12 for how the UI renders it.

```kotlin
// data/net/PharosFailure.kt — add to the sealed interface
/** This phone could not read the document (grant revoked, file deleted, provider failed). */
data class SourceUnreadable(val fileName: String, val detail: String?) : PharosFailure

/** The user pressed Cancel. [afterSend] = every byte had left the phone, so the job may exist. */
data class Cancelled(val afterSend: Boolean) : PharosFailure
```

```kotlin
// data/net/PharosFailure.kt — toPharosFailure(), insert before the `return when (this)` at line 111
if (this is UploadSourceUnreadable) return PharosFailure.SourceUnreadable(fileName, cause?.toString())
// Also unwrap: OkHttp sometimes wraps the body's exception.
generateSequence(cause) { it.cause }.filterIsInstance<UploadSourceUnreadable>().firstOrNull()
    ?.let { return PharosFailure.SourceUnreadable(it.fileName, it.cause?.toString()) }
```

```kotlin
// ui/FailureText.kt — headline(): add
is PharosFailure.SourceUnreadable -> "Couldn't read $fileName on this phone"
is PharosFailure.Cancelled -> if (afterSend) "Stopped waiting for the print server" else "Upload cancelled"
// detailLine(): add
is PharosFailure.SourceUnreadable ->
    "The app that shared it may have withdrawn access, or the file was moved. Share it again. ${detail.orEmpty()}"
is PharosFailure.Cancelled ->
    if (afterSend) "The whole file had been sent, so it may still appear in the queue." else null
```

```kotlin
// ui/UploadQueueStatus.kt — uploadIssueHint(): add
is PharosFailure.SourceUnreadable -> "That file can't be opened any more. Share it again from the original app."
is PharosFailure.Cancelled -> if (failure.afterSend) "Check the queue before sending again; it may have arrived."
    else "Nothing was added for the cancelled file. Tap Retry to send it."
```

---

### U3 — P0 — No try/finally around the batch, so a throw crashes the app or leaves it permanently stuck

- **Where:** `core/Session.kt:927-1006`. The only code that clears the state is the block at `:986-1004`, which
  runs only if the loop finishes normally. The scope at `:271` has no handler.
- **What the user sees:** Today, any non-`IOException` (U1, an unexpected exception from `PrintRequests.metaData`,
  an NPE in settings) crashes the process. If someone later adds a `CoroutineExceptionHandler` without fixing
  this, the result is worse: `upload` stays non-null forever. The FAB stays hidden (`QueueScaffold.kt:271`),
  `uploadAll` refuses every new pick (`Session.kt:877`), the share gate never opens (`MainActivity.kt:114`), and
  Release stays disabled (`ReleaseScreen.kt:1046`) until the user force-stops the app.
- **Fix:** Use the structure in §3. `try` the loop, catch `Throwable` as `PharosFailure.Unknown`, and clear the
  state in `finally` under `NonCancellable`.

---

### U4 — P1 — Silent replay can create duplicate jobs; a captive portal can report false success  *(item h)*

- **Where:** `data/net/PharosTarget.kt:160-162` (`isOneShot() = false`, with a comment saying "OkHttp may
  retry"), `HttpFactory.kt:58` (`retryOnConnectionFailure(true)`, inherited by `upload` at `:104`), redirect
  following inherited from OkHttp's default (true), and `PharosClient.kt:584` (any 2xx counts as success). The
  codebase already contains the correct pattern, `singleAttempt()` at `PharosClient.kt:704-709` and the dedicated
  `deleteHttp` at `:68-76`, but it is applied only to DELETE (`:339`).
- **What the user sees:**
  1. **Duplicate jobs.** On Wi-Fi to cellular handoff, or a reset after the last byte, Pharos has already
     created the job. OkHttp's `RetryAndFollowUpInterceptor.recover()` sees a non-one-shot body and silently
     re-POSTs it. The user ends up with two copies of the 40-page document. If they release with "select all",
     they pay twice. The same replay happens on a `408` follow-up and on `503 Retry-After: 0`, which OkHttp also
     retries when the body is not one-shot.
  2. **False success.** On a campus captive portal (eduroam re-auth, MasonGuest), the POST receives a
     `302 → GET /login`. OkHttp follows it, converts the method to GET, and drops the body. The portal page comes
     back as `200`, `execute` treats it as `ApiResult.Ok` (`:584`), and the app says "1 document added to queue"
     although nothing was uploaded. This is the stock app's famous "it said it uploaded" bug, reintroduced.
- **Fix:**
  - Set `isOneShot = true` (done in U2's patch). With a one-shot body, OkHttp still retries a connection failure
    that happens **before** the request is sent (DNS or connect to a different route), which is safe. It never
    replays after bytes have left.
  - Do not follow redirects for uploads, and require **201**. The class comment at `PharosClient.kt:267` already
    says success is 201. Treat any other 2xx as "unconfirmed" rather than "sent".
  - Use a dedicated connection pool (see U17).
  - When a failure happens after 100% (Server phase), **reconcile against the queue** before offering Retry (§3,
    `reconcile()`).

```kotlin
// data/net/HttpFactory.kt — replace lines 104-108
val upload = api.newBuilder()
    // Own pool with a short keep-alive: a one-shot body cannot be replayed onto a fresh socket when
    // a pooled one turns out to be dead (U17), so do not hand uploads a socket idle for minutes.
    .connectionPool(ConnectionPool(1, 20, TimeUnit.SECONDS))
    // Safe now that the body is one-shot: OkHttp only retries when no request byte was sent.
    .retryOnConnectionFailure(true)
    // A 30x on POST is never Pharos accepting a document; it is a captive portal or a mis-set host.
    // Following it turns the POST into a GET of a login page that answers 200 (false success, U4).
    .followRedirects(false)
    .followSslRedirects(false)
    // Backstops only. The stall watchdog in Session.sendOne() (U5) is the real detector.
    .writeTimeout(120, TimeUnit.SECONDS)
    .readTimeout(120, TimeUnit.SECONDS)
    .callTimeout(0, TimeUnit.SECONDS)
    .build()
```

```kotlin
// data/net/PharosClient.kt — inside upload(), replace the `is ApiResult.Ok ->` branch
is ApiResult.Ok -> if (r.status == 201 || r.value.any { it.first.equals("Location", true) }) {
    ApiResult.Ok(
        UploadOutcome(r.status, r.value.firstOrNull { it.first.equals("Location", true) }?.second),
        r.status,
        r.body,
    )
} else {
    // 200 without a Location is what a portal or proxy page looks like. Never call it "added".
    ApiResult.Err(PharosFailure.NotAPharosServer("Upload answered HTTP ${r.status} without a job location"), r.body)
}
```

`NotAPharosServer` is already in `stopsBatch` (`UploadBatch.kt:88`), so the rest of the batch is not sent into
the portal. Verify the 201 rule against a live GMU capture before merging. If any supported deployment answers
`200` with a `Location`, the `||` clause still accepts it.

**Duplicate avoidance after an ambiguous failure.** See `reconcile()` in §3. After a failure in the Server phase,
or a cancel after 100%, the app re-reads page 1 of the queue. A job whose `location` was not in the queue before
the batch, whose `name` equals the file name, and whose `submittedAt` is no earlier than the batch start minus
2 minutes of clock skew counts as **arrived**. That file moves to "sent". Only files with no match get Retry, and
even then the button reads "Send again anyway", next to "Check queue".

---

### U5 — P1 — No stall watchdog  *(item b)*

- **Where:** `HttpFactory.kt:105-107`. A write that makes no progress blocks for up to **600 s** before
  `SocketTimeoutException`. After the last byte, each read waits up to 120 s. `callTimeout(0)` means there is no
  overall limit. Progress callbacks come every 256 KB (`PharosTarget.kt:176`), so on a weak link the bar can sit
  still for a long time even while the upload is healthy.
- **What the user sees:** The bar freezes at, say, 37% for ten minutes. The FAB is hidden, the share gate is
  closed, and Release is disabled. Since there is no Cancel (U6), the only way out is to force-stop the app. This
  is the most likely cause of "uploads often get stuck".
- **Fix:** Add `sendOne()` (full code in §3). It wraps the call in `coroutineScope { async { … } }` with a sibling
  watchdog coroutine. The watchdog reads a heartbeat timestamp that `writeTo` updates every 64 KB chunk.
  - Sending phase: no chunk accepted by the socket for **45 s** → cancel the call and return
    `Timeout(writePhase = true)`.
  - Server phase (after 100%): no response within **100 s** → cancel and return `Timeout(writePhase = false)`,
    then reconcile (U4).
  - Cancellation reaches OkHttp through `invokeOnCancellation { call.cancel() }` (`PharosClient.kt:715`), which
    closes the socket immediately and unblocks the writer thread.

Why 45 s and 100 s: 45 s is long enough to ride out a cell handover or tunnel without false alarms, and short
enough that a student at the printer is not left waiting. 100 s covers draining a multi-megabyte kernel send
buffer on a ~1 Mbit/s uplink (`onProgress(1f)` fires when the last byte enters the socket buffer, not when it
reaches the server) and stays below the 120 s read timeout, so the user always gets the app's own message.

---

### U6 — P1 — No Cancel  *(item a)*

- **Where:** `ui/UploadQueueStatus.kt:35-50` (title and bar only). `Session` has no `cancelUpload`, and the
  launched `Job` is not kept (`Session.kt:927`). The plumbing is already cancellable
  (`PharosClient.kt:711-733`), but nothing calls it.
- **What the user sees:** They picked the wrong 80-page file, or the upload is crawling on cellular, and they
  cannot stop it. Sign-out is the only thing that cancels it (`Session.kt:1618-1623`).
- **Fix:** Keep `uploadJob`, add `cancelUpload()` that cancels it with a `UserCancelled` cause, and put a Cancel
  button on the progress card (in the Server phase it reads "Stop waiting") and on the notification (U8).
  Cancelling during Sending is clean, because the server never gets the closing boundary and creates no job.
  Cancelling during the Server phase is ambiguous, so it triggers reconciliation. Files not yet attempted are
  listed as not sent and can be retried with one tap. Full code in §3 and §4.

---

### U7 — P1 — "Finishing upload" after 100% with no explanation; wrong phase in failures  *(item c)*

- **Where:** `core/UploadBatch.kt:71-72` (`if (pct == 100) "Finishing upload · …"`) and
  `ui/UploadQueueStatus.kt:42-43` (the bar turns indeterminate at ≥ 1). `execute(..., upload = true)` passes
  `writePhase = upload` for **every** upload failure (`PharosClient.kt:617`, `:696-699`), so a timeout while
  waiting for the server's response becomes `Timeout(writePhase = true)`, which reads "The upload is taking too
  long" (`FailureText.kt:26`).
- **What the user sees:** The bar fills, then switches to an indeterminate spinner labelled "Finishing upload" for
  as long as 120 s or more. Nothing says the file has left the phone and that the app is waiting for the server.
  If it times out, the message claims the upload was slow when in fact every byte was sent and the job may
  exist.
- **Fix:** Add an explicit `UploadPhase { Opening, Sending, Server }`. Switch to `Server` when `onProgress(1f)`
  fires. The card title becomes "Finishing on server · file", with a supporting line: "Sent. Waiting for the print
  server to confirm — usually a few seconds." The button changes to "Stop waiting". `sendOne()` rewrites
  `Timeout` to `writePhase = false` whenever the Server phase had been reached.

```kotlin
// core/UploadBatch.kt — add
enum class UploadPhase { Idle, Opening, Sending, Server }

internal const val StallSendMs = 45_000L
internal const val ServerConfirmMs = 100_000L
internal const val WatchdogTickMs = 2_000L
internal const val ReconcileClockSkewMs = 120_000L

// core/UploadBatch.kt — replace uploadProgressDetail (lines 62-73)
internal fun uploadProgressDetail(
    files: List<PickedFile>,
    index: Int,
    fraction: Float,
    phase: UploadPhase = UploadPhase.Sending,
    bytesSent: Long = 0L,
): String {
    val position = batchPosition(index, files.size)
    val name = files.getOrNull(index - 1)?.name
    val which = when {
        position != null && name != null -> "file $position · $name"
        name != null -> name
        position != null -> "file $position"
        else -> "the document"
    }
    return when (phase) {
        UploadPhase.Idle, UploadPhase.Opening -> "Opening $which"
        UploadPhase.Server -> "Finishing on server · $which"
        UploadPhase.Sending -> if (fraction < 0f || (fraction == 0f && bytesSent > 0)) {
            // Size unknown (provider reported -1): show bytes, never a frozen "0%" (U12).
            "Uploading $which · ${humanBytes(bytesSent)} sent"
        } else {
            "Uploading $which · ${(fraction.coerceIn(0f, 1f) * 100).toInt()}%"
        }
    }
}

/** One line under the title explaining the phase. */
internal fun uploadPhaseHint(phase: UploadPhase): String? = when (phase) {
    UploadPhase.Server -> "Sent. Waiting for the print server to confirm. This usually takes a few seconds."
    UploadPhase.Opening -> "Reading the document on this phone…"
    else -> null
}
```

`UploadBatchTest` will need its expectation for `"Finishing upload · …"` updated to the new phase-driven strings.
Add cases for `phase = Server`, `fraction = -1f` (bytes shown), and `phase = Opening`.

---

### U8 — P1 — No foreground service, so the upload dies or freezes in the background  *(item e)*

- **Where:** The manifest declares no service (`AndroidManifest.xml:4-6,14-83`). `app/build.gradle.kts:114-117`
  deliberately leaves out `work-runtime` and `FOREGROUND_SERVICE`.
- **What the user sees:** Share-sheet use invites leaving the app. Someone shares from Gmail and goes back to
  Gmail, or locks the phone while a 30 MB scan uploads. Once no activity is visible and no service is running,
  the process drops to cached priority. On Android 12+ the cached-app freezer suspends it after a few seconds, so
  the socket stops being written and the server eventually drops it. When the user comes back, the bar has not
  moved, and with U5 it can stay frozen for another 10 minutes. Under memory pressure the process is killed
  outright, and both the upload and the in-memory share list (U9) are lost without a trace. This is the
  second-largest cause of "stuck".
- **Fix (recommended, phase 1):** Add an **in-process `dataSync` foreground service** owned by the upload. It does
  not run the upload itself. `Session` keeps doing that, as today. The service only keeps the process at
  foreground priority, shows an ongoing progress notification with a **Cancel** action, and stops when
  `upload == null`. Full code in §5.
- **Alternatives and trade-offs:**

| Option | Survives app switch / screen off | Survives process death | New deps / permissions | Play policy | Fit for this codebase |
|---|---|---|---|---|---|
| Status quo | ✗ (frozen when cached) | ✗ | none | — | broken |
| **In-process FGS `dataSync`** (recommended now) | ✓ | ✗, but PendingUploads (U9) keeps the files for one-tap Retry | `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_DATA_SYNC`, `POST_NOTIFICATIONS` | Must declare the FGS type in Play Console (targetSdk ≥ 34). Android 15 caps `dataSync` at 6 h per 24 h, irrelevant for uploads, but `onTimeout` must be handled | Small. `Session` keeps owning progress, cancel and state. No duplication |
| WorkManager long-running worker (`setForeground`, `dataSync`) | ✓ | ✓ (re-runs the worker) | `work-runtime-ktx` (already in the catalog). Merges `RECEIVE_BOOT_COMPLETED`, `WAKE_LOCK`, `FOREGROUND_SERVICE` | Same FGS declaration | Larger. Progress must move through `setProgress`/`WorkInfo`. Credentials and cookies come from `AppGraph` (fine). Automatic backoff retries **must be disabled** after the Server phase, or WorkManager itself creates duplicates (U4). Needs persisted sources, so PendingUploads is a prerequisite |
| User-initiated data transfer job (API 34+, `JobInfo.setUserInitiated(true)`) | ✓ | ✓ | `RUN_USER_INITIATED_JOBS` | Google's recommended path for user-started transfers on 14+ | Still needs an FGS or WorkManager fallback for API 26-33, so two code paths |

  **Recommendation:** Ship the in-process FGS now, together with PendingUploads. If field data shows uploads lost
  to process death, add WorkManager on top of PendingUploads (§5.4), with `setBackoffCriteria` irrelevant because
  the worker returns `Result.failure()` instead of `Result.retry()` once any byte has been sent. This partly
  reverses the "deliberately bare" policy in `build.gradle.kts:114-117`, so the comment there must be updated.

---

### U9 — P1 — The share queue is not durable and is invisible while signed out  *(item d)*

- **Where:** `MainActivity.kt:60` (`sharedUris` lives in memory), `:86` and `:155-159` (kept only in the Bundle),
  `:219-222` and `:247-251` (`takePersistableUriPermission` fails silently for `ACTION_SEND` grants because they
  never carry `FLAG_GRANT_PERSISTABLE_URI_PERMISSION`).
- **What the user sees:**
  - A student who is not signed in shares 3 PDFs, then signs in through CAS. If that takes a browser round trip,
    or the student swipes the task away, or the process is killed while in the background, the PDFs are gone. No
    message is shown.
  - While signed out, nothing on screen says "3 documents waiting — sign in to send". The share seems to have
    done nothing.
  - Retrying a shared file later fails once the temporary grant has expired, and with U2 that failure is a crash.
- **Fix:** Add `PendingUploads`, an app-scoped and persisted queue. It is written **at receipt time**, while the
  grant is certainly valid:
  - Picker URIs (persistable grants) are stored as URI references after `takePersistableUriPermission`
    succeeds.
  - Share URIs are copied into `filesDir/pending-uploads/<id>` (private, not backed up because
    `allowBackup=false`). The copy is subject to a size cap and a free-space check.
  - Each entry stores name, mime type, size, its source (URI or file) and the time it was added. A JSON index
    is written atomically.
  - Entries are removed when the upload is confirmed, when the server refuses the file for a non-retryable
    reason, when the user dismisses the issue card, on sign-out, and automatically after 24 h.
  - The queue exposes `StateFlow<List<Item>>`, so the sign-in screen and the queue can show "N waiting".
  - An entry is handed to `Session` at most once automatically (`handedOver`). After that only Retry resends it.
    This prevents a resubmit loop when `uploadAll` declines locally. Full code in §6.

---

### U10 — P1 — No Retry  *(item i)*

- **Where:** `ui/UploadQueueStatus.kt:51-86` shows only Dismiss and Details. The KDoc on `UploadSource`
  (`PharosTarget.kt:141-146`) and on `UploadFactory` (`UploadFactory.kt:14-18`) says re-openable handles exist
  "to make retry possible", yet no retry path exists. `PickedFile` (`UploadBatch.kt:15-21`) drops the handle by
  design.
- **What the user sees:** After a timeout or dropped connection they read "Check the queue before uploading
  again", then have to go back to Files and pick the document again. With shares, the original app may be gone.
- **Fix:** `Session` keeps `retrySources: List<UploadSource>` (the handles stay out of `AppState`, as the
  `PickedFile` KDoc requires). `retryUpload()` calls `uploadAll(retrySources)`, which reopens the same handle.
  For PendingUploads-backed sources, that handle is the private copy or the persisted URI, so it always opens.
  For ambiguous failures, the card shows "Check queue" (which runs reconcile) and "Send again anyway". For
  clear failures (Offline before 100%, a Timeout in the write phase, Cancelled before the send finished, 5xx) it
  shows a primary **Retry**. Files refused by the server for type or size get no Retry. Code in §3 and §4.

---

### U11 — P1 — The post-batch refresh can be skipped, so the new job and its price never appear

- **Where:** `Session.kt:1005` calls `refresh()`. `refresh()` returns silently when `busy != null`
  (`:677`). `watchAnalysis` exists only after `applyJobsPage` (`:781`), and while its loop is running it skips any
  tick where `busy != null` (`:810`).
- **What the user sees:** "1 document added to queue", while the queue still shows the old list. If a device load,
  long-poll resume or other `busy` writer (see the queue-release-ux report) holds `busy` when the batch ends, the
  refresh is dropped. Price polling never starts and the job appears only after a manual pull.
- **Fix:** Use a dedicated `refreshAfterUpload()` that reads the queue directly (`readLoadedQueue` +
  `applyJobsPage`) without checking `busy`, the same way `watchAnalysis` already reads. `applyJobsPage` then
  starts the price watcher. Code in §3.

---

### U12 — P2 — Unknown size shows "0%" for the whole transfer

- **Where:** `PharosTarget.kt:165,176` report progress only when `total > 0`. `UploadBatch.kt:71-72` then renders
  `0%` until `onProgress(1f)`. Many providers (Drive streaming, some mail apps) report `SIZE = null`, and the
  probe's `statSize` is `-1` for pipes (`UploadFactory.kt:37`).
- **What the user sees:** "Uploading report.pdf · 0%" until the whole upload finishes, which looks frozen.
- **Fix:** Report `-1f` plus a byte count (U2 patch). Render "· 3.2 MB sent" with an indeterminate bar (U7 patch).
  `UploadQueueStatus` already shows an indeterminate bar when `fraction <= 0`.

### U13 — P2 — `UploadSource` captures the Activity context

- **Where:** `MainActivity.kt:231` passes `this@MainActivity`. `UploadFactory.kt:27-32` captures it in `opener`.
  Rotation is handled by `configChanges`, but a theme or locale change outside that list, or plain back-navigation,
  can destroy the Activity while the `UploadSource` lives on in `Session` (and, with U10, in `retrySources`).
- **Fix:**
  ```kotlin
  // core/UploadFactory.kt — first line of fromUri()
  val resolver = context.applicationContext.contentResolver
  // …and use `resolver` everywhere instead of context.contentResolver (opener, query, getType).
  ```
  With PendingUploads, sources are built from `Application` anyway (§6).

### U14 — P2 — Share pickup waits on the global `busy`

- **Where:** `MainActivity.kt:113-114` and `:235`. Any background "Refreshing", "Finding printers" or long-poll
  `busy` delays the share. If `busy` ever sticks (U3), the share is never sent.
- **Fix:** Gate on `signedIn && phase == Ready && upload == null && !preparing`. `uploadAll` does not depend on
  `busy`, and the queue reads that `refresh` would do are repeated after the batch anyway (U11). Code in §6.3.

### U15 — P2 — `submit()` drops URIs even when `uploadAll` returns without doing anything

- **Where:** `MainActivity.kt:236-237` removes the URIs right after calling `uploadAll`, but `uploadAll` can return
  without effect: when `graph.target == null` (`Session.kt:876`), or when `upload != null` was set in between
  (`:877`).
- **Fix:** This goes away with PendingUploads. Entries are removed only by the outcome of the batch (§3), not when
  they are handed over.

### U16 — P2 — Failure copy does not fit uploads

- **Where:** `FailureText.kt:52-55`. An Offline in the middle of an upload (`SocketException` "connection reset"
  maps to Offline at `PharosFailure.kt:113`) tells the user to "check the spelling" of an address they never
  typed. `Timeout(writePhase=false)` says "your document was probably not accepted", which is the opposite of the
  truth after a full send.
- **Fix:** The upload card already uses `uploadIssueHint`, so add the U2 branches there. In the card's
  `Details`, show `uploadDetailLine(failure, ambiguous)` instead of the generic `detailLine()`:
  ```kotlin
  internal fun uploadDetailLine(failure: PharosFailure, ambiguous: Boolean): String? = when {
      ambiguous -> "The whole file left this phone before the connection ended, so it may already be in the queue."
      failure is PharosFailure.Offline -> "The connection dropped during the upload."
      failure is PharosFailure.Timeout && failure.writePhase -> "No data could be sent for 45 seconds."
      else -> failure.detailLine()
  }
  ```

### U17 — P3 — One-shot body plus a stale pooled socket

- **Where:** Same mechanism as the DELETE comment at `PharosClient.kt:69`. With a one-shot body, a pooled socket
  that died while idle fails at the first write, and HTTP/1.1 reports that as "send started", so OkHttp will not
  retry.
- **Fix:** Use the dedicated short keep-alive pool in the U4 `HttpFactory` patch. The cost is at most one extra
  TLS handshake per upload after 20 s idle.

---

## 3. `Session` patch — cancellable batch, `sendOne()` watchdog, phases, reconcile, retry, quiet refresh  *(a, b, c, h, i, U3, U11)*

```kotlin
// core/Session.kt — AppState additions (next to upload/uploadFraction, lines 97-98)
val uploadPhase: UploadPhase = UploadPhase.Idle,
/** Bytes accepted by the socket for the current file; shown when the size is unknown (U12). */
val uploadBytesSent: Long = 0L,
/** Cancel was pressed and the call is unwinding; disables the button. */
val uploadCancelling: Boolean = false,
/** Names Retry would resend. The handles themselves live in Session.retrySources, never in state. */
val uploadRetryable: List<String> = emptyList(),
/** The last failure happened after every byte had left the phone: the job may exist. */
val uploadAmbiguous: Boolean = false,
```

```kotlin
// core/Session.kt — new fields inside class Session
private var uploadJob: Job? = null
/** Handles for the unconfirmed files of the last batch. Re-openable, so Retry needs no re-pick. */
private var retrySources: List<UploadSource> = emptyList()
/** Context for "Check queue" after an ambiguous failure. */
private var lastBatchKnownBefore: Set<String> = emptySet()
private var lastBatchStartedAt: Long = 0L

private class UserCancelled : CancellationException("upload cancelled by user")

/** What one file's attempt produced, and whether every byte had already left the phone. */
private class SendOutcome(val result: ApiResult<UploadOutcome>, val reachedServer: Boolean)
```

```kotlin
// core/Session.kt — public API
fun cancelUpload() {
    val job = uploadJob ?: return
    if (_state.value.upload == null || _state.value.uploadCancelling) return
    _state.update { it.copy(uploadCancelling = true) }
    job.cancel(UserCancelled())
}

fun retryUpload() {
    val again = retrySources
    if (again.isEmpty() || _state.value.upload != null) return
    uploadAll(again)
}

/** "Check queue" on an ambiguous failure: reconcile before anyone re-sends. */
fun checkUnconfirmedUploads() {
    val target = graph.target ?: return
    val candidates = retrySources
    if (candidates.isEmpty() || _state.value.upload != null) return
    scope.launch {
        val arrived = reconcile(target, candidates, lastBatchKnownBefore, lastBatchStartedAt)
        arrived.forEach { s -> s.pendingId?.let { graph.pendingUploads.remove(listOf(it)) } }
        retrySources = candidates - arrived
        _state.update {
            it.copy(
                uploadNotSent = it.uploadNotSent - arrived.map { s -> s.fileName }.toSet(),
                uploadRetryable = retrySources.map { s -> s.fileName },
                uploadAmbiguous = it.uploadAmbiguous && retrySources.isNotEmpty(),
                uploadFailure = if (retrySources.isEmpty()) null else it.uploadFailure,
                notice = when {
                    arrived.isEmpty() -> "Not in the queue yet. You can send it again."
                    retrySources.isEmpty() -> "Found in the queue. Nothing needs to be sent again."
                    else -> "${arrived.size} found in the queue; ${retrySources.size} still missing."
                },
            )
        }
        refreshAfterUpload(target)
    }
}
```

```kotlin
// core/Session.kt — replace dismissUploadIssue (lines 1660-1664)
fun dismissUploadIssue() {
    if (_state.value.upload != null) return
    val ids = retrySources.mapNotNull { it.pendingId }
    retrySources = emptyList()
    scope.launch { graph.pendingUploads.remove(ids) }
    _state.update {
        it.copy(
            uploadNotSent = emptyList(), uploadFailedFile = null, uploadFailure = null,
            uploadRetryable = emptyList(), uploadAmbiguous = false,
        )
    }
}
```

```kotlin
// core/Session.kt — replace the body of uploadAll from "val sending = plan.send" (line 911) to the end (line 1006)
val sending = plan.send
_state.update {
    it.copy(
        upload = UploadProgress(),
        uploadFraction = 0f,
        uploadPhase = UploadPhase.Opening,
        uploadBytesSent = 0L,
        uploadCancelling = false,
        uploadFiles = files,
        uploadIndex = sources.indexOf(sending.first()) + 1,
        uploadNotSent = plan.overLimit.map { source -> source.fileName },
        uploadRetryable = emptyList(),
        uploadAmbiguous = false,
        uploadFailedFile = null,
        uploadFailure = null,
        failure = null,
        busy = sendingLabel(sending.first().fileName, 1, sending.size),
    )
}
// Locally refused (oversize) shares are done with: they will never be sent.
scope.launch { graph.pendingUploads.remove(plan.overLimit.mapNotNull { it.pendingId }) }

val knownBefore = _state.value.jobs.map { it.location }.toSet()
val startedAt = System.currentTimeMillis()
lastBatchKnownBefore = knownBefore
lastBatchStartedAt = startedAt
UploadForegroundService.start(graph.app) // U8: keep the process un-frozen while bytes move

uploadJob = scope.launch {
    val finishing = settings?.defaultFinishing() ?: FinishingPayload.from(null)
    val sent = mutableListOf<UploadSource>()
    val refused = mutableListOf<UploadSource>()
    val retryable = mutableListOf<UploadSource>()
    val ambiguous = mutableListOf<UploadSource>()
    var lastFailure: PharosFailure? = null
    var failedFile: PickedFile? = null
    var stopIndex = -1
    var current: UploadSource? = null
    var teardown = false // sign-out / scope replaced: do not write state or refresh

    try {
        val body = PrintRequests.metaData(finishing, _state.value.selectedDevice?.location)
        for ((position, source) in sending.withIndex()) {
            current = source
            val progress = UploadProgress()
            _state.update {
                it.copy(
                    upload = progress,
                    uploadFraction = 0f,
                    uploadPhase = UploadPhase.Sending,
                    uploadBytesSent = 0L,
                    uploadFiles = files,
                    uploadIndex = sources.indexOf(source) + 1,
                    uploadNotSent = plan.overLimit.map { s -> s.fileName } + refused.map { s -> s.fileName },
                    uploadFailedFile = null,
                    busy = sendingLabel(source.fileName, position + 1, sending.size),
                    failure = null,
                )
            }
            val outcome = sendOne(target, source, body, progress)
            when (val result = outcome.result) {
                is ApiResult.Ok -> {
                    sent += source
                    source.pendingId?.let { graph.pendingUploads.remove(listOf(it)) }
                }
                is ApiResult.Err -> {
                    refused += source
                    lastFailure = result.failure
                    failedFile = PickedFile.of(source)
                    if (outcome.reachedServer) ambiguous += source
                    if (result.failure.isRetryableUpload) retryable += source
                    else source.pendingId?.let { graph.pendingUploads.remove(listOf(it)) } // 415, 413, denied
                    if (result.failure.stopsBatch) {
                        stopIndex = position
                        break
                    }
                }
            }
            current = null
        }
    } catch (e: CancellationException) {
        if (e is UserCancelled) {
            val c = current
            val afterSend = _state.value.uploadPhase == UploadPhase.Server
            if (c != null) {
                refused += c
                retryable += c
                if (afterSend) ambiguous += c
                stopIndex = sending.indexOf(c)
            }
            lastFailure = PharosFailure.Cancelled(afterSend)
            failedFile = c?.let(PickedFile::of)
        } else {
            teardown = true // signOut() cancels the old scope and rebuilds AppState itself
            throw e
        }
    } catch (t: Throwable) {
        // U3: nothing unexpected may crash the app or wedge `upload != null` forever.
        MpLog.error("upload", "batch aborted: $t")
        current?.let { refused += it; retryable += it }
        lastFailure = PharosFailure.Unknown(t)
        failedFile = current?.let(PickedFile::of)
        stopIndex = current?.let(sending::indexOf) ?: stopIndex
    } finally {
        withContext(NonCancellable) {
            UploadForegroundService.stop(graph.app)
            uploadJob = null
            if (!teardown) {
                val notAttempted = if (stopIndex >= 0) sending.drop(stopIndex + 1) else emptyList()
                // Not attempted = safe to send, never reached the server.
                retryable += notAttempted

                // U4: a failure after the last byte may still have created the job. Look before offering Retry.
                val arrived = if (ambiguous.isNotEmpty()) reconcile(target, ambiguous, knownBefore, startedAt) else emptySet()
                arrived.forEach { s -> s.pendingId?.let { graph.pendingUploads.remove(listOf(it)) } }
                sent += arrived
                refused -= arrived
                retryable -= arrived
                ambiguous -= arrived

                retrySources = retryable.distinct()
                val skippedForSize = plan.overLimit.map { it.fileName }
                val summary = batchSummary(
                    sent.map { it.fileName },
                    refused.map { it.fileName },
                    skippedForSize,
                    notAttempted.map { it.fileName },
                )
                _state.update {
                    it.copy(
                        upload = null,
                        uploadPhase = UploadPhase.Idle,
                        uploadCancelling = false,
                        uploadIndex = 0,
                        uploadNotSent = refused.map { s -> s.fileName } + skippedForSize + notAttempted.map { s -> s.fileName },
                        uploadFailedFile = failedFile.takeIf { refused.size == 1 },
                        uploadRetryable = retrySources.map { s -> s.fileName },
                        uploadAmbiguous = ambiguous.isNotEmpty(),
                        busy = null,
                        uploadFailure = when {
                            refused.isEmpty() && notAttempted.isEmpty() ->
                                if (plan.overLimit.isEmpty()) null else PharosFailure.TooLarge(limit, null, locallyGated = true)
                            else -> lastFailure
                        },
                        failure = (lastFailure as? PharosFailure.TlsNotTrusted) ?: it.failure,
                        notice = if (arrived.isNotEmpty() && refused.isEmpty()) "$summary (confirmed from the queue)" else summary,
                        noticeAction = null,
                    )
                }
                if (lastFailure !is PharosFailure.TlsNotTrusted) refreshAfterUpload(target)
            }
        }
    }
}
```

```kotlin
// core/Session.kt — the watchdog (item b) and phase switch (item c)
private suspend fun sendOne(
    target: PharosTarget,
    source: UploadSource,
    metaData: String,
    progress: UploadProgress,
): SendOutcome = coroutineScope {
    val lastBeat = AtomicLong(SystemClock.elapsedRealtime())
    val serverSince = AtomicLong(0L)
    val stalledIn = AtomicReference<UploadPhase?>(null)
    val lastUiBytes = AtomicLong(0L)

    val call = async {
        graph.api.upload(
            target, source, metaData,
            onProgress = { fraction ->
                if (fraction >= 1f) {
                    if (serverSince.compareAndSet(0L, SystemClock.elapsedRealtime())) {
                        progress.set(1f)
                        _state.update { it.copy(uploadFraction = 1f, uploadPhase = UploadPhase.Server) }
                    }
                } else {
                    if (fraction >= 0f) progress.set(fraction)
                    _state.update { it.copy(uploadFraction = fraction) }
                }
            },
            onHeartbeat = { bytes ->
                lastBeat.set(SystemClock.elapsedRealtime())
                // UI byte counter at most every 256 KB; the watchdog sees every 64 KB chunk.
                if (bytes - lastUiBytes.get() >= 256 * 1024) {
                    lastUiBytes.set(bytes)
                    _state.update { it.copy(uploadBytesSent = bytes) }
                }
            },
        )
    }

    val watchdog = launch {
        while (isActive) {
            delay(WatchdogTickMs)
            val now = SystemClock.elapsedRealtime()
            val server = serverSince.get()
            val phase = if (server == 0L) UploadPhase.Sending else UploadPhase.Server
            val stuck = if (server == 0L) now - lastBeat.get() > StallSendMs else now - server > ServerConfirmMs
            if (stuck) {
                stalledIn.set(phase)
                MpLog.warn("upload", "${source.fileName}: no progress in $phase; abandoning the call")
                call.cancel() // -> OkHttp call.cancel() via invokeOnCancellation: socket closed now
                return@launch
            }
        }
    }

    try {
        val result = try {
            call.await()
        } catch (e: CancellationException) {
            ensureActive() // a user cancel or sign-out cancels *us*: propagate it
            val phase = stalledIn.get() ?: throw e
            ApiResult.Err(PharosFailure.Timeout(writePhase = phase == UploadPhase.Sending))
        }
        val reachedServer = serverSince.get() != 0L
        // U7: execute() tags every upload failure writePhase=true; correct it with what actually happened.
        val corrected = if (result is ApiResult.Err && result.failure is PharosFailure.Timeout && reachedServer) {
            ApiResult.Err(PharosFailure.Timeout(writePhase = false), result.body)
        } else result
        SendOutcome(corrected, reachedServer)
    } finally {
        watchdog.cancel()
    }
}
```

```kotlin
// core/Session.kt — duplicate avoidance (item h)
/**
 * Which of [candidates] already exist in the queue. "Exists" = a job that was not in the queue
 * before the batch, carries the same name, and was submitted no earlier than the batch (minus clock
 * skew). Page 1 only: a job created seconds ago is on the first page.
 */
private suspend fun reconcile(
    target: PharosTarget,
    candidates: List<UploadSource>,
    knownBefore: Set<String>,
    startedAt: Long,
): Set<UploadSource> {
    if (candidates.isEmpty()) return emptySet()
    // Pharos may need a moment to register the job after an abrupt disconnect.
    delay(1_500)
    val page = (graph.api.printJobs(target, skip = 0) as? ApiResult.Ok)?.value ?: return emptySet()
    val fresh = page.items.filter { job ->
        job.location !in knownBefore &&
            (job.submittedAt?.toEpochMilli() ?: Long.MAX_VALUE) >= startedAt - ReconcileClockSkewMs
    }.toMutableList()
    val arrived = mutableSetOf<UploadSource>()
    for (c in candidates) {
        val match = fresh.firstOrNull { it.name?.trim().equals(c.fileName.trim(), ignoreCase = true) } ?: continue
        fresh -= match // two copies of the same name need two matches
        arrived += c
    }
    return arrived
}

/** U11: always runs, never gated on `busy`; starts the price watcher through applyJobsPage. */
private suspend fun refreshAfterUpload(target: PharosTarget) {
    analysisWatcher?.cancel()
    when (val jobs = readLoadedQueue(target)) {
        is ApiResult.Ok -> applyJobsPage(jobs.value)
        is ApiResult.Err -> _state.update { it.copy(stale = it.jobs.isNotEmpty()) }
    }
    (graph.api.refreshUser(target, includeBalance = true) as? ApiResult.Ok)?.value?.let { u ->
        _state.update { it.copy(user = u) }
    }
}
```

```kotlin
// core/UploadBatch.kt — which failures earn a Retry button
internal val PharosFailure.isRetryableUpload: Boolean
    get() = this is PharosFailure.Offline ||
        this is PharosFailure.Timeout ||
        this is PharosFailure.Cancelled ||
        this is PharosFailure.Unknown ||
        (this is PharosFailure.Server && retryable)
// SourceUnreadable is deliberately absent: it needs a re-share, not a retry.
```

Also, in `signOut()` (`Session.kt:1627`, after `graph.forgetSession()`), add `retrySources = emptyList()` and
`graph.pendingUploads.clear()`.

Imports to add to `Session.kt`: `android.os.SystemClock`, `java.util.concurrent.atomic.AtomicLong`,
`java.util.concurrent.atomic.AtomicReference`, `kotlinx.coroutines.async`, `kotlinx.coroutines.coroutineScope`,
`kotlinx.coroutines.ensureActive`, `kotlinx.coroutines.NonCancellable`, `kotlinx.coroutines.withContext`,
`kotlinx.coroutines.Job`, `kotlin.coroutines.cancellation.CancellationException`.

`AppGraph` gets: `val pendingUploads: PendingUploads by lazy { PendingUploads(app) }`.

---

## 4. UI patch — Cancel, phase copy, Retry, waiting count  *(a, c, i)*

```kotlin
// ui/UploadQueueStatus.kt — replace UploadQueueStatus (lines 32-86)
@Composable
internal fun UploadQueueStatus(
    state: AppState,
    preparing: Boolean,
    waitingCount: Int,
    onDismiss: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onCheckQueue: () -> Unit,
) {
    if (preparing || state.upload != null) {
        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (preparing) "Opening documents…"
                    else uploadProgressDetail(
                        state.uploadFiles, state.uploadIndex, state.uploadFraction, state.uploadPhase, state.uploadBytesSent,
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                val determinate = !preparing && state.uploadPhase == UploadPhase.Sending &&
                    state.uploadFraction > 0f && state.uploadFraction < 1f
                if (determinate) {
                    LinearProgressIndicator(progress = { state.uploadFraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                uploadPhaseHint(state.uploadPhase)?.takeIf { !preparing }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (waitingCount > 0) "+$waitingCount more waiting" else "",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    if (!preparing) {
                        TextButton(onClick = onCancel, enabled = !state.uploadCancelling) {
                            Text(
                                when {
                                    state.uploadCancelling -> "Cancelling…"
                                    state.uploadPhase == UploadPhase.Server -> "Stop waiting"
                                    else -> "Cancel"
                                },
                            )
                        }
                    }
                }
            }
        }
        return
    }
    val names = state.uploadNotSent
    if (names.isEmpty()) return
    var expanded by remember(names, state.uploadFailure) { mutableStateOf(false) }
    Surface(
        shape = MaterialTheme.shapes.large,
        color = currentMasonColors.warnContainer,
        contentColor = currentMasonColors.onWarnContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (names.size == 1) "1 document needs attention" else "${names.size} documents need attention",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, "Dismiss upload notice") }
            }
            if (names.size == 1 && !expanded) {
                Text(names.first(), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Text(uploadIssueHint(state.uploadFailure), style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.uploadRetryable.isNotEmpty()) {
                    if (state.uploadAmbiguous) {
                        FilledTonalButton(onClick = onCheckQueue) { Text("Check queue") }
                        TextButton(onClick = onRetry) { Text("Send again anyway") }
                    } else {
                        FilledTonalButton(onClick = onRetry) {
                            Text(if (state.uploadRetryable.size == 1) "Retry" else "Retry ${state.uploadRetryable.size}")
                        }
                    }
                }
                TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide details" else "Details") }
            }
            if (expanded) {
                names.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
                state.uploadFailure?.let { failure ->
                    Text(
                        state.uploadFailedFile?.name?.let { "$it: ${failure.headline()}" }
                            ?: "Last upload issue: ${failure.headline()}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    uploadDetailLine(failure, state.uploadAmbiguous)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
```

New imports: `androidx.compose.material3.FilledTonalButton`, `dev.ahnafnafee.masonprint.core.UploadPhase`,
`dev.ahnafnafee.masonprint.core.uploadPhaseHint`.

```kotlin
// ui/JobsScreen.kt — replace lines 236-240
UploadQueueStatus(
    state = state,
    preparing = preparingDocuments,
    waitingCount = waitingDocuments, // new parameter threaded from MainActivity → AppRoot → JobsScreen
    onDismiss = session::dismissUploadIssue,
    onCancel = session::cancelUpload,
    onRetry = session::retryUpload,
    onCheckQueue = session::checkUnconfirmedUploads,
)
```

Thread `waitingDocuments: Int = 0` through `AppRoot(...)` (`AppRoot.kt:68-69,219-220`) and
`JobsScreen(...)`/`QueueScaffold(...)` (`JobsScreen.kt:159-160,194-195`, `QueueScaffold.kt:193-196`), alongside
`preparingDocuments`. Optionally, keep the FAB visible during an upload (`QueueScaffold.kt:271`): picks made during
an upload go into PendingUploads and are sent afterwards.

Signed-out banner (sign-in screen, `ui/AuthScreens.kt`):

```kotlin
if (waitingDocuments > 0) {
    NoteCard(
        title = if (waitingDocuments == 1) "1 document waiting" else "$waitingDocuments documents waiting",
        body = "Sign in and they will be sent to your print queue.",
    )
}
```
(Use whichever card composable `AuthScreens.kt` already uses. `NoteCard` is used in `JobsScreen.kt:249`.)

---

## 5. Foreground service  *(item e)*

### 5.1 Manifest

```xml
<!-- app/src/main/AndroidManifest.xml — after line 6 -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />

<!-- inside <application>, after </activity> (line 72) -->
<service
    android:name=".core.UploadForegroundService"
    android:exported="false"
    android:foregroundServiceType="dataSync" />
```

### 5.2 Service

```kotlin
// core/UploadForegroundService.kt (new)
package dev.ahnafnafee.masonprint.core

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.ahnafnafee.masonprint.MainActivity
import dev.ahnafnafee.masonprint.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Keeps the process at foreground priority while [Session] moves bytes, so the cached-app freezer
 * cannot suspend the socket mid-upload (U8). It does not own the upload; Session does.
 */
class UploadForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = AppGraph.of(this).session
        if (intent?.action == ACTION_CANCEL) {
            session.cancelUpload()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        // Must be called promptly after startForegroundService(), every time.
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            build(Model.from(session.state.value)),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        if (watcher == null) {
            watcher = scope.launch {
                session.state.map(Model::from).distinctUntilChanged().collectLatest { model ->
                    if (model == null) {
                        ServiceCompat.stopForeground(this@UploadForegroundService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return@collectLatest
                    }
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, build(model))
                    delay(500) // throttle: at most two notification updates a second
                }
            }
        }
        // Not sticky: after a kill there is no in-memory upload to resume; PendingUploads offers Retry.
        return START_NOT_STICKY
    }

    /** Android 15+: dataSync budget exhausted (6 h / 24 h). Must stop within seconds. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        AppGraph.of(this).session.cancelUpload()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private data class Model(val title: String, val percent: Int?, val server: Boolean, val cancelling: Boolean) {
        companion object {
            fun from(s: AppState): Model? {
                if (s.upload == null) return null
                val pct = if (s.uploadPhase == UploadPhase.Sending && s.uploadFraction in 0f..0.999f && s.uploadFraction > 0f)
                    (s.uploadFraction * 100).toInt() else null
                return Model(
                    uploadProgressDetail(s.uploadFiles, s.uploadIndex, s.uploadFraction, s.uploadPhase, s.uploadBytesSent),
                    pct,
                    s.uploadPhase == UploadPhase.Server,
                    s.uploadCancelling,
                )
            }
        }
    }

    private fun build(model: Model?): android.app.Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, UploadForegroundService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_upload) // add a 24dp monochrome vector
            .setContentTitle(model?.title ?: "Uploading to your print queue")
            .setContentText(if (model?.server == true) "Sent. Waiting for the print server to confirm." else null)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .setProgress(100, model?.percent ?: 0, model?.percent == null)
            .apply {
                if (model?.cancelling != true) {
                    addAction(0, if (model?.server == true) "Stop waiting" else "Cancel", cancel)
                }
            }
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "uploads"
        private const val NOTIFICATION_ID = 4101
        private const val ACTION_CANCEL = "dev.ahnafnafee.masonprint.action.CANCEL_UPLOAD"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, UploadForegroundService::class.java))
            } catch (e: IllegalStateException) {
                // ForegroundServiceStartNotAllowedException (API 31+) if somehow started from background.
                // The upload still runs; it just is not protected from the freezer.
                MpLog.warn("upload", "foreground service not started: $e")
            }
        }

        /** The service stops itself when state.upload becomes null; this is a no-op safety net. */
        fun stop(context: Context) {
            if (AppGraph.of(context).session.state.value.upload == null) {
                context.stopService(Intent(context, UploadForegroundService::class.java))
            }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Uploads", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "Progress while a document is sent to your print queue"
                        setShowBadge(false)
                    },
                )
            }
        }
    }
}
```

Note on `stop()`: `Session` calls it from `finally` *before* it writes `upload = null`. The collector in the
service is the real stop path. The `stop()` helper only matters if the service started but the collector never
ran. Calling `stop()` after the state write is equally valid; either order works.

### 5.3 Notification permission (Android 13+)

```kotlin
// MainActivity.kt — new launcher
private val notificationPermission =
    registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* FGS runs either way */ }

/** Ask once, at the first upload, with context: the progress notification is the Cancel button off-screen. */
private fun askForUploadNotificationsOnce() {
    if (android.os.Build.VERSION.SDK_INT < 33) return
    if (graph.prefs.askedNotificationPermission) return
    if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
    graph.prefs.askedNotificationPermission = true // new boolean pref
    notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
}
```
Call it from the picker callback and from `submitPending()` (§6.3). If the user denies it, the FGS still runs; the
notification is only visible in the Task Manager / FGS list on 13+.

### 5.4 Phase 2 alternative — WorkManager sketch (only if process-death resume is required)

```kotlin
// app/build.gradle.kts
implementation(libs.androidx.work.runtime.ktx)

// core/UploadWorker.kt
class UploadWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun getForegroundInfo(): ForegroundInfo = ForegroundInfo(
        4101, /* same notification builder as §5.2 */ buildNotification(applicationContext),
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
    )

    override suspend fun doWork(): Result {
        val graph = AppGraph.of(applicationContext)
        val ids = inputData.getStringArray("ids")?.toList().orEmpty()
        val sources = graph.pendingUploads.sources().filter { it.pendingId in ids }
        if (sources.isEmpty()) return Result.success()
        setForeground(getForegroundInfo())
        // Delegate to the same Session code path so state, reconcile and dedupe stay in one place.
        graph.session.uploadAll(sources)
        graph.session.state.first { it.upload == null }
        // NEVER Result.retry(): an automatic re-send after the Server phase is a duplicate job (U4).
        return Result.success()
    }
}
// enqueue: OneTimeWorkRequestBuilder<UploadWorker>().setInputData(workDataOf("ids" to ids.toTypedArray()))
//   .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST).build()
// WorkManager merges RECEIVE_BOOT_COMPLETED, WAKE_LOCK, FOREGROUND_SERVICE and its own SystemForegroundService
// (foregroundServiceType must be overridden to dataSync via tools:node="merge" in the manifest).
```

---

## 6. `PendingUploads` — a durable share/pick queue  *(item d)*

### 6.1 Class

```kotlin
// core/PendingUploads.kt (new)
package dev.ahnafnafee.masonprint.core

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import dev.ahnafnafee.masonprint.data.net.UploadSource
import dev.ahnafnafee.masonprint.data.upload.MimeTypes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Documents handed to the app that have not been confirmed in the queue yet.
 *
 * Written at receipt, while a share grant is certainly valid, and kept on disk, so a document
 * survives sign-in (including a CAS browser round trip), task removal and process death (U9), and Retry
 * can reopen it hours later (U10). Share grants are temporary and cannot be persisted, so shared bytes
 * are copied into private storage. Picker grants are persistable, so those stay URI references.
 */
class PendingUploads(private val app: Application) {

    data class Item(
        val id: String,
        val name: String,
        val mimeType: String,
        val sizeBytes: Long,
        val uri: String?,   // persisted picker grant
        val file: String?,  // private copy of a share
        val addedAt: Long,
        /** Already given to Session once; only Retry resends it after that. */
        val handedOver: Boolean = false,
    )

    class AddResult(val added: Int, val failed: List<String>)

    private val dir = File(app.filesDir, "pending-uploads").apply { mkdirs() }
    private val index = File(dir, "index.json")
    private val lock = Mutex()
    private val _items = MutableStateFlow(load().also { prune(it) })
    val items: StateFlow<List<Item>> = _items.asStateFlow()

    /** Not yet handed to Session. This is what the share gate auto-submits. */
    val fresh: List<Item> get() = _items.value.filterNot { it.handedOver }

    suspend fun add(uris: List<Uri>, fromPicker: Boolean, maxCopyBytes: Long = MaxCopyBytes): AddResult =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val failed = mutableListOf<String>()
                val added = mutableListOf<Item>()
                for (uri in uris) {
                    val name = UploadFactory.displayName(app, uri)
                        ?: uri.lastPathSegment?.substringAfterLast('/') ?: "document"
                    val clean = UploadFactory.sanitize(name)
                    if (_items.value.any { it.uri == uri.toString() }) continue // same picker file twice
                    val declared = UploadFactory.querySize(app, uri)
                    val mime = MimeTypes.forExtension(clean.substringAfterLast('.', ""))
                        ?: runCatching { app.contentResolver.getType(uri) }.getOrNull()
                        ?: "application/octet-stream"
                    val id = UUID.randomUUID().toString()

                    val persisted = fromPicker && runCatching {
                        app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }.isSuccess
                    val item = if (persisted) {
                        Item(id, clean, mime, declared, uri.toString(), null, System.currentTimeMillis())
                    } else {
                        // Temporary grant: copy now, while it is valid.
                        if (declared > maxCopyBytes || (declared > 0 && dir.usableSpace < declared + FreeSpaceMarginBytes)) {
                            failed += clean; continue
                        }
                        val dest = File(dir, id)
                        val copied = runCatching {
                            app.contentResolver.openInputStream(uri)!!.use { input ->
                                dest.outputStream().use { out ->
                                    val buf = ByteArray(64 * 1024)
                                    var total = 0L
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n < 0) break
                                        total += n
                                        if (total > maxCopyBytes) error("over copy limit")
                                        out.write(buf, 0, n)
                                    }
                                    total
                                }
                            }
                        }
                        if (copied.isFailure) {
                            dest.delete(); failed += clean; continue
                        }
                        Item(id, clean, mime, copied.getOrThrow(), null, dest.name, System.currentTimeMillis())
                    }
                    added += item
                }
                commit(_items.value + added)
                AddResult(added.size, failed)
            }
        }

    /** Re-openable sources for [ids] (or every fresh item), built on Application, never an Activity (U13). */
    fun sources(ids: Collection<String>? = null): List<UploadSource> =
        _items.value.filter { ids?.contains(it.id) ?: !it.handedOver }.map(::toSource)

    suspend fun markHandedOver(ids: Collection<String>) = lock.withLock {
        commit(_items.value.map { if (it.id in ids) it.copy(handedOver = true) else it })
    }

    suspend fun remove(ids: Collection<String>) {
        if (ids.isEmpty()) return
        withContext(Dispatchers.IO) {
            lock.withLock {
                val (gone, keep) = _items.value.partition { it.id in ids }
                gone.forEach(::release)
                commit(keep)
            }
        }
    }

    suspend fun clear() = remove(_items.value.map { it.id })

    private fun toSource(item: Item): UploadSource {
        val opener: () -> ParcelFileDescriptor = when {
            item.file != null -> { -> ParcelFileDescriptor.open(File(dir, item.file), ParcelFileDescriptor.MODE_READ_ONLY) }
            else -> { ->
                app.contentResolver.openFileDescriptor(Uri.parse(item.uri), "r")
                    ?: throw java.io.FileNotFoundException("Cannot open ${item.uri}")
            }
        }
        return UploadSource(item.name, item.mimeType, item.sizeBytes, pendingId = item.id, opener = opener)
    }

    private fun release(item: Item) {
        item.file?.let { File(dir, it).delete() }
        item.uri?.let { u ->
            runCatching {
                app.contentResolver.releasePersistableUriPermission(Uri.parse(u), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun prune(items: List<Item>) {
        val cutoff = System.currentTimeMillis() - MaxAgeMs
        val (old, keep) = items.partition { it.addedAt < cutoff }
        old.forEach(::release)
        // Orphan copies (index lost mid-write)
        val referenced = keep.mapNotNull { it.file }.toSet() + index.name + "${index.name}.tmp"
        dir.listFiles()?.filter { it.name !in referenced }?.forEach { it.delete() }
        if (old.isNotEmpty()) write(keep)
    }

    private fun commit(next: List<Item>) {
        write(next)
        _items.value = next
    }

    private fun write(items: List<Item>) {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id).put("name", it.name).put("mime", it.mimeType).put("size", it.sizeBytes)
                    .put("uri", it.uri).put("file", it.file).put("addedAt", it.addedAt).put("handedOver", it.handedOver),
            )
        }
        val tmp = File(dir, "${index.name}.tmp")
        tmp.writeText(arr.toString())
        tmp.renameTo(index) // atomic on the same filesystem
    }

    private fun load(): List<Item> = runCatching {
        val arr = JSONArray(index.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Item(
                id = o.getString("id"),
                name = o.getString("name"),
                mimeType = o.getString("mime"),
                sizeBytes = o.optLong("size", -1L),
                uri = o.optString("uri").takeIf { it.isNotEmpty() && it != "null" },
                file = o.optString("file").takeIf { it.isNotEmpty() && it != "null" },
                addedAt = o.getLong("addedAt"),
                // After a process death nothing is in flight: everything is offered again, but via the
                // issue card's Retry, not auto-sent (a dead process may have half-sent it — reconcile first).
                handedOver = o.optBoolean("handedOver", false),
            )
        }
    }.getOrDefault(emptyList())

    companion object {
        const val MaxCopyBytes = 200L * 1024 * 1024
        const val FreeSpaceMarginBytes = 50L * 1024 * 1024
        const val MaxAgeMs = 24L * 60 * 60 * 1000
    }
}
```

Make `UploadFactory.displayName`, `querySize` and `sanitize` `internal`. They are `private` at
`UploadFactory.kt:53,69,78` today.

After a process restart, items with `handedOver = true` should appear in the issue card as "Not confirmed" with
"Check queue" and "Send again anyway". Session can restore that state on sign-in with
`retrySources = graph.pendingUploads.sources(items.filter { it.handedOver }.map { it.id })` and
`uploadAmbiguous = true`.

### 6.2 Privacy and data trade-offs

- Copies are app-private, excluded from backup (`allowBackup=false`, `AndroidManifest.xml:16`), deleted on
  confirmation, dismissal or sign-out, and pruned after 24 h. Diagnostics should show "N pending (X MB)" with a
  Clear button.
- The copy costs a local read of each shared file at receipt (fast, on IO, under the "Opening documents…" card).
  Shares larger than 200 MB, or larger than free space allows, are reported as "could not be kept — share again
  after signing in", which is the same message as today.

### 6.3 `MainActivity` changes

```kotlin
// MainActivity.kt — replace sharedUris (line 60) and its Bundle handling (lines 86, 155-159)
private val pending get() = graph.pendingUploads
// (pendingDocuments key removed from onSaveInstanceState / onCreate; the disk is the source of truth)

// picker (lines 78-80)
private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
    if (uris.isNotEmpty()) receive(uris, fromPicker = true)
}

// inside setContent, replace the LaunchedEffect at lines 113-125
val pendingItems by graph.pendingUploads.items.collectAsState()
val freshCount = pendingItems.count { !it.handedOver }
LaunchedEffect(state.phase, state.signedIn, state.upload, freshCount, preparingShare) {
    // U14: not gated on `busy`. uploadAll does not need it, and the batch re-reads the queue itself.
    if (state.signedIn && state.phase == Phase.Ready && state.upload == null && !preparingShare) {
        if (freshCount > 0) {
            router.reset(Route.Queue)
            submitPending()
        } else if (state.busy == null) {
            pendingCode?.let { token ->
                pendingCode = null
                session.resolveDeviceToken(token)
            }
        }
    }
}
// pass to AppRoot: waitingDocuments = pendingItems.size

// handleIntent, ACTION_SEND branch (lines 165-169)
Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
    val uris = sharedStreams(intent)
    if (uris.isEmpty()) return
    receive(uris, fromPicker = false)
}

// replace queueDocuments / submit / persist (lines 219-251)
/** Copy or persist immediately, while the grant is valid. Survives sign-in and process death (U9). */
private fun receive(uris: List<Uri>, fromPicker: Boolean) {
    preparingShare = true
    lifecycleScope.launch {
        try {
            val result = pending.add(uris, fromPicker)
            if (result.failed.isNotEmpty()) {
                session.notify(
                    "${result.failed.size} document(s) could not be kept: ${result.failed.joinToString()}. " +
                        "Share them again from the original app.",
                )
            }
        } finally {
            preparingShare = false
        }
    }
}

private fun submitPending() {
    if (preparingShare) return
    preparingShare = true
    lifecycleScope.launch {
        try {
            askForUploadNotificationsOnce()
            val current = session.state.value
            if (!current.signedIn || current.upload != null) return@launch
            val sources = pending.sources() // fresh items only, built on Application
            if (sources.isEmpty()) return@launch
            // Mark first: whatever uploadAll decides (send, refuse locally, no-op), these are never
            // auto-submitted again. Outcomes remove them; Retry resends them. No resubmit loop (U15).
            pending.markHandedOver(sources.mapNotNull { it.pendingId })
            session.uploadAll(sources)
        } finally {
            preparingShare = false
        }
    }
}
```

`receive()` and `submitPending()` both use `preparingShare` as a mutex. A share that arrives during a submit
reaches `pending.add` after the submit finishes, because the `LaunchedEffect` re-keys on `freshCount`.

---

## 7. Tests to add

- `MultipartNameTest` (U1): see U1.
- `UploadSourceTest` (U2/U4): opener throws `SecurityException` → `writeTo` throws `UploadSourceUnreadable`;
  `isOneShot()` is true; a `-1` size reports `-1f` progress and heartbeats every 64 KB.
- `PharosFailureTest`: `UploadSourceUnreadable` (direct and wrapped) → `SourceUnreadable`.
- `UploadBatchTest` updates (U7/U12): phase strings, unknown-size bytes, `isRetryableUpload` table.
- MockWebServer (`okhttp3.mockwebserver3`) with a `Session` test seam (see the research-tests report on dispatcher
  injection):
  - `SocketPolicy.NoResponse` after the body → the watchdog returns `Timeout(writePhase=false)` within
    `ServerConfirmMs` (use a test override of the constants), and the result is ambiguous.
  - A throttled body (`throttleBody`) with a stall → `Timeout(writePhase=true)` after `StallSendMs`.
  - `DisconnectAfterRequest` → exactly **one** request recorded (no replay, U4). Then `reconcile` with a queue
    page containing a new job of the same name → reported as sent.
  - `302 Location: /login` → `NotAPharosServer`, not success.
  - `cancelUpload()` during the body → the server records an incomplete request, the state clears, and the file
    is in `uploadRetryable`.
  - `retryUpload()` reopens the same opener (call counter increments) without a new pick.
- `PendingUploadsTest` (Robolectric): add → kill (new instance) → items reload; `remove` deletes the copy;
  prune > 24 h; `markHandedOver` prevents `sources()` from returning the item.

---

## 8. Rollout order

1. U1, U2, U3 (crashes and wedges). These are small and self-contained, so ship them as a hotfix.
2. U4 (one-shot, no redirects, 201 check, dedicated pool), U5/U6/U7 (`sendOne`, Cancel, phases), U11
   (quiet refresh).
3. U9/U10 (PendingUploads, Retry, Check queue), U12-U16.
4. U8 (FGS plus manifest plus the Play Console declaration). This needs a policy review because of the
   "deliberately bare" note in `build.gradle.kts:114-117`.
5. Optional: WorkManager or UIDT, driven by field data.
