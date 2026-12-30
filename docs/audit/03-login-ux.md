# 03 — Login / launch UX audit

Scope: cold launch, connect, certificate prompt, sign-in, session restore, SSO (Print Center WebView), sign-out.
Files read: `MainActivity.kt`, `ui/AppRoot.kt`, `ui/AuthScreens.kt`, `ui/Router.kt`, `ui/PrintCenterWebView.kt`,
`data/store/SecureStore.kt`, `data/prefs/AppPrefs.kt`, `core/Session.kt` (boot / connect / signIn / signOut /
trustPendingCertificate), `core/AppGraph.kt`, `data/net/PersistentCookieJar.kt`, `data/net/PharosFailure.kt`,
`data/net/PharosClient.kt` (probe / logon / logout / await), `data/net/HttpFactory.kt`, `ui/QueueScaffold.kt` (Log off).
All paths below are relative to `app/src/main/java/dev/ahnafnafee/masonprint/` unless stated.

Severity: **P0** = crash or data loss · **P1** = user stuck, misled or blocked on a primary path · **P2** = real friction
with a workaround · **P3** = polish.

Related reports: #30 upload-ux, #33 research-tests (callTimeout → Unknown, no Session seams), #35 queue-release-ux (global
`busy`, SaveableStateHolder). This report only overlaps where the login path is directly affected.

---

## Summary table

| ID | Sev | Where | One line |
|----|-----|-------|----------|
| L-01 | P1 | AppRoot.kt:119-128,152 · MainActivity.kt:112 · Session.kt:503 | Cold start with a saved password renders the **Connect** screen ("Contacting…") for the whole restore |
| L-02 | P1 | Session.kt:515-548, 569-668 · HttpFactory.kt:55-58 | Connect / sign-in / restore cannot be cancelled; worst case 60 s of a disabled button |
| L-03 | P1 | AuthScreens.kt:89-112,160-167,403-408 | Waits are static: no elapsed time, no "this is slow", no captive-portal hint |
| L-04 | P1 | PharosFailure.kt:111-116 · Session.kt:584-589 | OkHttp `callTimeout` maps to `Unknown`, so an offline restore throws the user out to an empty sign-in form instead of the cached queue |
| L-05 | P1 | PharosFailure.kt:114 · AuthScreens.kt:242-272 · Session.kt:1647-1656 | Any `SSLException` opens the certificate screen with host `""` and fingerprint `"unavailable"`, and "Trust" is enabled |
| L-06 | P1 | AuthScreens.kt:420-441 · AppRoot.kt:198-212 · PrintCenterWebView.kt | "Sign in with Mason single sign-on" never signs the **app** in; the WebView session is never adopted |
| L-07 | P2 | PrintCenterWebView.kt:101-136 | WebView ignores the TOFU decision (self-signed hosts never load), allows mixed content, breaks `mailto:`/`intent:` links, no file chooser |
| L-08 | P1 | AuthScreens.kt:300-304 · AppRoot.kt:162-241 | Username/password/checkbox are lost when the user opens Help, Print Center or the certificate screen |
| L-09 | P2 | Session.kt:1647-1656 | After trusting a certificate on a first sign-in, the typed credentials are not retried; first-connect trust retries `prefs.host` (wrong host) |
| L-10 | P2 | AuthScreens.kt:292-443 · Session.kt:628 · AppPrefs.kt:42-44 | No "Change server" from sign-in; `lastUserName` is saved but never prefilled |
| L-11 | P2 | AuthScreens.kt:146-158, 353-408 · Session.kt:553 | IME/autofill: no autofill content types or commit, autocorrect on username/host, no focus on error, whitespace-only password is a silent no-op |
| L-12 | P1 | Session.kt:271,281-285,450-454 · SecureStore.kt:29-43,83-89 · MainActivity.kt:84-85 | Keystore + EncryptedSharedPreferences init, cookie decrypt and a 302-printer JSON decode all run on the main thread **inside `onCreate`**, before the first frame |
| L-13 | P2 | AuthScreens.kt:389-401 · SecureStore.kt:76-81 | "Keep me signed in" promises encrypted storage when encrypted storage is unavailable |
| L-14 | P2 | Session.kt:515-548 · AppGraph.kt:79-82 | Connect persists the host before the probe succeeds, keeps the old error card visible while retrying, makes two sequential 30 s calls |
| L-15 | P1 | QueueScaffold.kt:411-419 · Session.kt:1611-1638, 1703-1712 | Queue "Log off" has no confirmation (destroys receipts/password/in-flight upload); WebView cookie wipe can throw or never call back → crash or permanent "Signing out" |
| L-16 | P3 | PersistentCookieJar.kt:57-66, 82-89 | Session (non-persistent) cookies are written to disk even when "Keep me signed in" is off |
| L-17 | P3 | AuthScreens.kt:410, 489-516 | Error card sits under the button, no field-level error, "Try again" text with no button, no live region |
| L-18 | P3 | AuthScreens.kt:169-175 | Host "Suggestions" are plain text, not tappable |
| L-19 | P3 | Session.kt:450-505 | Restore always re-sends the password to `/logon`; a live cookie is never tried first (slower restore, more credential traffic) |

---

## Findings

### L-01 · P1 · Cold start with saved credentials shows the Connect screen during restore

**Where:** `ui/AppRoot.kt:119-128` (phase → root), `ui/AppRoot.kt:152-155` (Waiting gate), `MainActivity.kt:112`
(`Router(Route.Campus)`), `core/Session.kt:503-504` (restore sets `Phase.Working`).

**What the user sees:** A returning student with "Keep me signed in" opens the app. They see "Opening Mason Print" for a
moment, then the **server-entry screen** with the host field and a greyed "Contacting…" button for as long as `/logon`
takes (up to 30 s on a bad network, longer with the settings fetch). It looks as though the app forgot their server.
Then it jumps to the queue. The offline snapshot that `boot()` loads "before anything is asked of the network"
(Session.kt:473-479) is never shown during this time. The phase is `Working`, not `Ready`, so the queue route is never
selected.

**Cause:** `Router` starts at `Route.Campus`. `boot()` moves `Boot → Working` ("Restoring session"). The phase effect
explicitly ignores `Working` (`Phase.Boot, Phase.Working -> return@LaunchedEffect`). The Waiting gate only covers
`Phase.Boot` and `busy == "Signing out"`. So the stack's initial `Campus` frame renders. `ConnectScreen` reads
`state.busy != null`, so it shows "Contacting…".

**Fix:** Model the attempt explicitly (`AppState.auth`, see L-02). Render a full-screen `Waiting` with Cancel and, when a
cached queue exists, a "Show my saved queue" action while `auth.kind == Restoring`. Patch in **L-02** (Session) and the
**AppRoot patch** section.

---

### L-02 · P1 · Connect, sign-in and restore cannot be cancelled

**Where:** `core/Session.kt:515-548` (connect: probe then settings, sequential), `core/Session.kt:569-668` (signIn: logon,
then settings on both success and failure), `data/net/HttpFactory.kt:55-58` (30 s connect/read/call timeouts,
`retryOnConnectionFailure(true)`).

**What the user sees:** They tap Connect or Sign in on campus Wi-Fi that has not accepted its terms, or underground. The
button greys out ("Contacting…" / "Signing in…") and nothing else on the screen responds to the attempt. Back does not
stop it. Connect is two sequential calls (`probe` then `settings`), so it can take **60 s**. Sign-in is `logon` plus
`settings`, so the same. The only escape is to kill the app.

**Cause:** The jobs are launched on `scope` without keeping a `Job` handle. No `cancel*` API exists, and the UI has no
cancel affordance. `PharosClient.await` (PharosClient.kt:712-733) already supports cancellation
(`invokeOnCancellation { call.cancel() }`), so a cancel would abort the socket immediately. Nothing ever triggers it.

**Fix (core/Session.kt):** Add an attempt model, store the job, and expose `cancelAuth()`. The success branch must
**fetch first, commit synchronously**, so Cancel can never leave a half-signed-in state.

```kotlin
// ---- core/Session.kt, top-level, next to `enum class Phase` ----------------------------------------

/**
 * One cancellable authentication step. [startedAt] is `SystemClock.elapsedRealtime()`, so the wait UI can
 * show elapsed time and escalate its hint without trusting the wall clock.
 */
data class AuthAttempt(val kind: Kind, val host: String, val startedAt: Long) {
    enum class Kind { Connecting, SigningIn, Restoring }
}
```

```kotlin
// ---- core/Session.kt, inside `data class AppState(` (add after `val busy: String? = null,`) ------------

    /** The connect / sign-in / restore attempt in flight, if any. Drives the wait UI and its Cancel. */
    val auth: AuthAttempt? = null,
```

```kotlin
// ---- core/Session.kt, imports to add ------------------------------------------------------------------
import android.os.SystemClock
```

```kotlin
// ---- core/Session.kt, fields inside `class Session` (after `private var receiptWatcher: Job? = null`) --

    /** The connect / sign-in / restore / web-session adoption job. One at a time; [cancelAuth] stops it. */
    private var authJob: Job? = null

    /**
     * The credential typed for the attempt in flight, in memory only. Kept across a certificate failure so
     * "Trust this certificate" can retry exactly what the student typed (L-09). Cleared on success, on a
     * non-certificate failure, on cancel and on sign-out.
     */
    private var pendingCreds: Credentials? = null
```

```kotlin
// ---- core/Session.kt, replace `fun connect(input: String)` (Session.kt:515-548) -----------------------

    fun connect(input: String) {
        if (_state.value.busy != null || _state.value.auth != null) return
        val target = PharosTarget.parse(input.trim())
        if (target == null) {
            _state.update { it.copy(failure = PharosFailure.NotAPharosServer("\"$input\" is not a hostname or URL")) }
            return
        }
        notificationJob?.cancel()
        receiptWatcher?.cancel()
        authJob?.cancel()
        val attempt = AuthAttempt(AuthAttempt.Kind.Connecting, target.displayHost, SystemClock.elapsedRealtime())
        // Clear the previous failure now: a stale "could not reach X" under a live "Contacting Y" is a lie.
        _state.update { it.copy(busy = "Contacting ${target.displayHost}", failure = null, auth = attempt) }
        // Live target for the probe, but do not *persist* the host until it answers like Pharos (L-14).
        graph.useTarget(target, persist = false)
        authJob = scope.launch {
            when (val result = graph.api.probe(target)) {
                is ApiResult.Err -> _state.update {
                    if (it.auth !== attempt) it else it.copy(busy = null, auth = null, failure = result.failure)
                }
                is ApiResult.Ok -> {
                    graph.api.apiVersion = result.value.apiVersion
                    // The expanded document is nicer to have, not worth another 30 s: fall back to the
                    // probe's own body, which is the same endpoint without `?expanded`.
                    val doc = withTimeoutOrNull(10_000) { graph.api.settings(target).getOrNull() }
                        ?: result.value.settings?.let { SettingsDocument(it) }
                    settings = doc
                    graph.useTarget(target, persist = true)
                    _state.update {
                        if (it.auth !== attempt) it else it.copy(
                            phase = Phase.SignedOut,
                            host = target.displayHost,
                            apiVersion = result.value.apiVersion ?: graph.prefs.lastApiVersion,
                            capabilities = doc?.capabilities(result.value.apiVersion, null),
                            busy = null,
                            auth = null,
                            failure = null,
                        )
                    }
                }
            }
        }
    }
```

```kotlin
// ---- core/Session.kt, replace public `fun signIn(username, password, remember)` (Session.kt:552-567) ---

    fun signIn(username: String, password: String, remember: Boolean) {
        // `isEmpty`, not `isBlank`: the button is enabled on `isNotEmpty`, and a tap must never be a
        // silent no-op (a password of spaces is unusual, not invalid — the server decides).
        if (_state.value.busy != null || _state.value.auth != null || username.isBlank() || password.isEmpty()) return
        val target = graph.target
            ?: _state.value.host.takeIf { it.isNotBlank() }
                ?.let { PharosTarget.parse(it) }
                ?.also { graph.useTarget(it) }
        if (target == null) {
            MpLog.warn("session", "sign-in with no usable target (host=\"${_state.value.host}\")")
            _state.update { it.copy(phase = Phase.Connect) }
            return
        }
        signIn(target, Credentials(username.trim(), password, remember), announce = true)
    }
```

```kotlin
// ---- core/Session.kt, replace private `fun signIn(target, creds, announce)` (Session.kt:569-668) -----

    private fun signIn(target: PharosTarget, creds: Credentials, announce: Boolean) {
        notificationJob?.cancel()
        receiptWatcher?.cancel()
        authJob?.cancel()
        pendingCreds = creds
        val attempt = AuthAttempt(
            kind = if (announce) AuthAttempt.Kind.SigningIn else AuthAttempt.Kind.Restoring,
            host = target.displayHost,
            startedAt = SystemClock.elapsedRealtime(),
        )
        // Set synchronously, before the launch, so the very next frame already shows the right wait UI.
        _state.update { it.copy(phase = Phase.Working, busy = "Signing in", failure = null, auth = attempt) }
        authJob = scope.launch {
            graph.api.credentials = creds
            when (val result = graph.api.logon(target, creds)) {
                is ApiResult.Err -> {
                    val offline = result.failure is PharosFailure.Offline ||
                        (result.failure is PharosFailure.Timeout && !announce)
                    if (!announce && offline && _state.value.jobs.isNotEmpty()) {
                        _state.update {
                            it.copy(phase = Phase.Ready, busy = null, failure = null, stale = true, auth = null)
                        }
                        return@launch
                    }
                    graph.api.credentials = null
                    // Keep the typed credential only for a certificate decision (L-09).
                    if (result.failure !is PharosFailure.TlsNotTrusted) pendingCreds = null
                    _state.update {
                        it.copy(phase = Phase.SignedOut, busy = null, failure = result.failure, auth = null)
                    }
                    if (settings == null) {
                        val doc = withTimeoutOrNull(10_000) { graph.api.settings(target).getOrNull() }
                        if (doc != null) {
                            settings = doc
                            _state.update {
                                it.copy(
                                    apiVersion = graph.api.apiVersion ?: target.headerApiVersion ?: it.apiVersion,
                                    capabilities = doc.capabilities(graph.api.apiVersion ?: target.headerApiVersion, null),
                                )
                            }
                        }
                    }
                }

                is ApiResult.Ok -> enterReady(target, result.value, creds, announce)
            }
        }
    }

    /**
     * Cancellable reads first, then one synchronous commit, so a Cancel tapped at any moment leaves either
     * the old state or the new one — never a half-signed-in app with a saved password and no queue.
     * Shared by the password sign-in, the silent restore and the adopted web (SSO) session.
     */
    private suspend fun enterReady(target: PharosTarget, user: PharosUser, creds: Credentials?, announce: Boolean) {
        val doc = settings ?: withTimeoutOrNull(10_000) { graph.api.settings(target).getOrNull() }
        val account = user.accountKey
        val history = withContext(Dispatchers.IO) { loadReleaseHistory(target.savedAddress, account) }

        // ---- commit: nothing below this line suspends ----
        settings = doc
        pendingCreds = null
        if (creds != null) graph.prefs.lastUserName = creds.username
        graph.prefs.lastAccount = account
        val remembered = graph.prefs.costCenterFor(account)
        _state.update {
            it.copy(
                phase = Phase.Ready,
                user = user,
                jobs = if (it.user?.accountKey == account) it.jobs else emptyList(),
                selection = if (it.user?.accountKey == account) it.selection else emptySet(),
                transactions = if (it.user?.accountKey == account) it.transactions else emptyList(),
                outcome = null,
                releaseHistory = history,
                releaseTransactions = null,
                releaseHistoryFailure = null,
                checkingReleaseHistory = false,
                costCenter = remembered,
                favouriteDevices = graph.prefs.favouriteDevicesFor(account),
                recentDevices = graph.prefs.recentDevicesFor(account),
                savedCostCenters = graph.prefs.savedCostCentersFor(account),
                apiVersion = graph.api.apiVersion ?: it.apiVersion,
                capabilities = doc?.capabilities(graph.api.apiVersion, user),
                busy = null,
                auth = null,
                failure = null,
                notice = when {
                    creds?.rememberMe == true && !graph.secrets.encryptedAtRest ->
                        "Signed in for this session. Secure storage is unavailable, so your password was not saved."
                    creds == null ->
                        "Signed in through Mason single sign-on. You will be asked again when the web session ends."
                    announce -> null
                    else -> "Signed in as ${user.preferredName.ifBlank { creds.username }}"
                },
            )
        }
        // Keystore-backed writes off the main thread, on the session scope (not authJob): once the state
        // says Ready there is no Cancel left to race with, and sign-out joins this scope before wiping.
        scope.launch(Dispatchers.IO) {
            when {
                creds == null -> {
                    graph.secrets.forgetCredentialOnly()
                    graph.secrets.webSessionAdopted = true
                }
                creds.rememberMe -> {
                    graph.secrets.saveCredentials(creds)
                    graph.secrets.webSessionAdopted = false
                }
                else -> graph.secrets.forgetCredentialOnly()
            }
        }
        refresh(jobsFirst = true)
    }

    /**
     * Stop the connect / sign-in / restore in flight. The HTTP call is cancelled at the socket
     * ([dev.ahnafnafee.masonprint.data.net.PharosClient] `await` → `call.cancel()`).
     *
     * @param showSavedQueue Restore only: drop into the cached queue, offline and marked stale, keeping the
     *   credential in memory so the next refresh can re-authenticate. Otherwise land on the sign-in form.
     */
    fun cancelAuth(showSavedQueue: Boolean = false) {
        val attempt = _state.value.auth ?: return
        authJob?.cancel()
        authJob = null
        when (attempt.kind) {
            AuthAttempt.Kind.Connecting ->
                _state.update { it.copy(busy = null, auth = null, failure = null) }

            AuthAttempt.Kind.SigningIn -> {
                graph.api.credentials = null
                pendingCreds = null
                _state.update { it.copy(phase = Phase.SignedOut, busy = null, auth = null, failure = null) }
            }

            AuthAttempt.Kind.Restoring -> {
                pendingCreds = null
                val s = _state.value
                if (showSavedQueue && s.user != null && s.jobs.isNotEmpty()) {
                    _state.update { it.copy(phase = Phase.Ready, busy = null, auth = null, failure = null, stale = true) }
                } else {
                    graph.api.credentials = null
                    _state.update { it.copy(phase = Phase.SignedOut, busy = null, auth = null, failure = null) }
                }
            }
        }
    }

    /** Back to the server field from the sign-in form (L-10). The saved host is kept until a new one answers. */
    fun changeServer() {
        val s = _state.value
        if (s.auth != null || s.signedIn || s.busy != null) return
        pendingCreds = null
        _state.update { it.copy(phase = Phase.Connect, failure = null) }
    }

    /** The last username that signed in on this phone, to prefill the form (L-10). */
    fun lastUserName(): String = graph.prefs.lastUserName.orEmpty()

    /** False when the Keystore is broken and the password cannot be saved (L-13). */
    val canRememberPassword: Boolean get() = graph.secrets.encryptedAtRest
```

**core/AppGraph.kt** — split "use" from "persist":

```kotlin
    fun useTarget(target: PharosTarget, persist: Boolean = true) {
        this.target = target
        if (persist) prefs.host = target.savedAddress
    }
```

---

### L-03 · P1 · Waits are static; no elapsed time, no slow-network hint, no Cancel

**Where:** `ui/AuthScreens.kt:89-112` (`Waiting(label)`), `:160-167` (Connect button label), `:403-408` (Sign in label).

**What the user sees:** A spinner and one word, with no change after 5, 15 or 30 seconds. On campus Wi-Fi a captive portal
is the most common cause of a hang. The app never mentions it, so students assume the app is broken.

**Fix (ui/AuthScreens.kt):** Replace `Waiting` and add two shared helpers. All existing call sites (`Waiting(label)`) still
compile because every new parameter has a default.

```kotlin
// ---- ui/AuthScreens.kt, imports to add ----------------------------------------------------------------
import android.os.SystemClock
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.material3.AssistChip
import dev.ahnafnafee.masonprint.core.AuthAttempt
import kotlinx.coroutines.delay
```

```kotlin
// ---- ui/AuthScreens.kt, replace `Waiting` (AuthScreens.kt:89-112) --------------------------------------

/** Milliseconds since [startedAt] (`SystemClock.elapsedRealtime()`), ticking once a second; 0 when null. */
@Composable
internal fun rememberElapsedMs(startedAt: Long?): Long {
    val elapsed by produceState(0L, startedAt) {
        if (startedAt == null) {
            value = 0L
            return@produceState
        }
        while (true) {
            value = SystemClock.elapsedRealtime() - startedAt
            delay(1_000)
        }
    }
    return elapsed
}

/**
 * What to say when a network wait runs long. Two steps: a plain acknowledgement at 8 s, then the actual
 * likely causes at 20 s. A captive portal is the usual reason on campus, and nothing else on screen
 * would ever suggest it.
 */
internal fun slowHint(elapsedMs: Long, host: String): String? = when {
    elapsedMs >= 20_000 ->
        "Still no answer from $host. Check your connection. On campus Wi-Fi, open a browser once in case the " +
            "network wants you to accept its terms. You can cancel and try again."
    elapsedMs >= 8_000 -> "This is taking longer than usual…"
    else -> null
}

/** A secondary action offered on a long wait, e.g. "Show my saved queue" during a restore. */
internal data class WaitAction(val label: String, val onClick: () -> Unit)

/**
 * Boot, restore and sign-out wait. Shows elapsed time after 3 s, escalates a hint at 8 s and 20 s, and
 * offers Cancel (also on system Back) whenever the caller can actually stop the work.
 */
@Composable
internal fun Waiting(
    label: String,
    detail: String? = null,
    startedAt: Long? = null,
    host: String? = null,
    onCancel: (() -> Unit)? = null,
    cancelLabel: String = "Cancel",
    extraAction: WaitAction? = null,
) {
    if (onCancel != null) BackHandler(onBack = onCancel)
    val elapsed = rememberElapsedMs(startedAt)
    val hint = if (startedAt != null && host != null) slowHint(elapsed, host) else null

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 2.dp,
        ) {
            Column(
                Modifier
                    .padding(horizontal = 34.dp, vertical = 30.dp)
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                CircularProgressIndicator(modifier = Modifier.size(44.dp), strokeWidth = 4.dp)
                Spacer(Modifier.height(16.dp))
                Text(label, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
                detail?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                if (startedAt != null && elapsed >= 3_000) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "${elapsed / 1_000} s",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (hint != null) {
            Spacer(Modifier.height(16.dp))
            Text(
                hint,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (extraAction != null) {
            Spacer(Modifier.height(16.dp))
            FilledTonalButton(
                onClick = extraAction.onClick,
                shape = MasonPillShape,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(extraAction.label) }
        }
        if (onCancel != null) {
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(cancelLabel) }
        }
    }
}

/**
 * The in-form version of [Waiting]: replaces a primary button while its request is in flight, so the
 * form stays readable (and the username visible) instead of being swapped for a spinner page.
 */
@Composable
internal fun InlineWait(
    label: String,
    attempt: AuthAttempt,
    onCancel: () -> Unit,
) {
    val elapsed = rememberElapsedMs(attempt.startedAt)
    val hint = slowHint(elapsed, attempt.host)
    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
            Text(
                if (elapsed >= 3_000) "$label  ·  ${elapsed / 1_000} s" else label,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            OutlinedButton(onClick = onCancel, shape = MasonPillShape) { Text("Cancel") }
        }
        hint?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
```

---

### L-04 · P1 · `callTimeout` is reported as `Unknown`, so an offline restore discards the cached queue

**Where:** `data/net/PharosFailure.kt:111-116`, `core/Session.kt:584-589`, `data/net/HttpFactory.kt:55`.

**What the user sees:** A remembered student opens the app underground. The connection black-holes and OkHttp's 30 s
`callTimeout` fires. They are thrown to the sign-in form with an "unknown error" card and an empty username (L-10), even
though a cached queue was loaded seconds earlier. The intended path (Ready + stale + offline card) is skipped.

**Cause:** OkHttp reports `callTimeout` as `InterruptedIOException("timeout")`, not `SocketTimeoutException`. The `when`
has no branch for it, so it falls through to `Unknown`. The restore code only treats `Offline` and `Timeout` as "keep the
cached queue".

**Fix (data/net/PharosFailure.kt):** Add the branch *after* `SocketTimeoutException`, which is a subclass. The SSL change
belongs to L-05.

```kotlin
import java.io.InterruptedIOException
import javax.net.ssl.SSLPeerUnverifiedException

fun IOException.toPharosFailure(writePhase: Boolean): PharosFailure {
    var cause: Throwable? = this
    while (cause != null) {
        if (cause is UntrustedCertificateException) {
            return PharosFailure.TlsNotTrusted(cause.host, cause.fingerprint, cause.subject)
        }
        cause = cause.cause
    }
    return when (this) {
        is SocketTimeoutException -> PharosFailure.Timeout(writePhase)
        // OkHttp's callTimeout surfaces as a bare InterruptedIOException("timeout"). Same user meaning.
        is InterruptedIOException -> PharosFailure.Timeout(writePhase)
        is UnknownHostException, is ConnectException, is SocketException -> PharosFailure.Offline
        // A certificate for a *different* host — the captive-portal signature. Not approvable (L-05).
        is SSLPeerUnverifiedException -> PharosFailure.NotAPharosServer(
            "The network answered with a certificate for a different server. If you are on public or " +
                "campus Wi-Fi, open a browser to finish joining the network, then try again.",
        )
        // A handshake that broke without presenting a certificate (reset, truncated, protocol mismatch)
        // is a transport failure. It must never open the certificate-approval screen with nothing to approve.
        is SSLException -> PharosFailure.Unknown(this)
        else -> PharosFailure.Unknown(this)
    }
}

/** True for `AA:BB:…` with 32 octets — the only shape [X509Certificate.fingerprint] produces. */
fun String.isSha256Fingerprint(): Boolean =
    Regex("^([0-9A-F]{2}:){31}[0-9A-F]{2}$", RegexOption.IGNORE_CASE).matches(this)
```

---

### L-05 · P1 · A broken TLS handshake opens the certificate screen with nothing to approve

**Where:** `data/net/PharosFailure.kt:114` (`is SSLException -> TlsNotTrusted("", "unavailable", …)`),
`ui/AuthScreens.kt:242-272` (Trust enabled whenever the failure is `TlsNotTrusted`), `ui/AppRoot.kt:131-137` (pushes the
route on any `TlsNotTrusted`), `core/Session.kt:1647-1656`.

**What the user sees:** On flaky Wi-Fi, a reset during the handshake opens "Unrecognised certificate". The fingerprint
reads `unavailable` and the server field is empty. "Trust this certificate" is enabled. Tapping it stores a useless
`("", "unavailable")` approval and retries. The retry fails the same way, so the screen comes back. The user loops while
being told to make a security decision about nothing.

**Fix:** L-04 stops generic `SSLException` from becoming `TlsNotTrusted`. As defence in depth, the prompt and the session
both refuse to approve a malformed fingerprint.

```kotlin
// ---- ui/AuthScreens.kt, CertPrompt: replace the Button block (AuthScreens.kt:267-272) ------------------

            val approvable = tls != null && tls.host.isNotBlank() && tls.fingerprint.isSha256Fingerprint()
            if (tls != null && !approvable) {
                Text(
                    "No certificate was captured. The connection broke during the secure handshake, which " +
                        "is a network problem, not something to approve. Go back and try again.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(
                onClick = onTrust,
                enabled = approvable,
                shape = MasonPillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("Trust this certificate") }
```

(import `dev.ahnafnafee.masonprint.data.net.isSha256Fingerprint` in AuthScreens.kt.)

Session-side guard and correct retry: see the L-09 patch.

---

### L-06 · P1 · "Sign in with Mason single sign-on" does not sign the app in

**Where:** `ui/AuthScreens.kt:420-441` (button label and copy), `ui/AppRoot.kt:198-212` (route renders the WebView with
no callback), `ui/PrintCenterWebView.kt` (no cookie read-back), `core/Session.kt:1697-1700` (handoff is one-way,
native → web).

**What the user sees:** A student whose password the native form will not take (CAS/MFA) taps "Sign in with Mason single
sign-on". They finish the university's sign-in in the WebView and see the web Print Center. They press Back and land on
the **same native sign-in form**, still signed out. The button promised a sign-in and delivered a separate website.

**Cause:** Cookies are copied from the OkHttp jar to `CookieManager` before load. Nothing copies them back after CAS
completes. `PharosClient.execute` already authenticates by cookie alone when `credentials == null` (PharosClient.kt:567,
`authHeader = if (auth) credentials?.headerValue else null`), so an adopted cookie is enough for `refreshUser`.

**Fix:** Read the WebView's cookies for the Pharos host on every main-frame load that lands back on that host. Import
them into the jar and validate them with `refreshUser`. On success, enter Ready through the same `enterReady`. Failures
are silent, because the first page load before the CAS redirect also lands on the host with only an anonymous cookie.

```kotlin
// ---- core/Session.kt, new public API (next to printCenterCookies) --------------------------------------

    /**
     * Adopt the session the Print Center WebView just established (CAS/MFA), so the native app is signed
     * in too. Called by the WebView on each main-frame load on the Pharos host; silently ignored until the
     * cookie actually authenticates, because the SPA's first load (before the CAS redirect) carries an
     * anonymous cookie that must not change any state.
     */
    fun adoptWebSession(cookieHeader: String) {
        val target = graph.target ?: return
        val s = _state.value
        if (s.signedIn || s.auth != null || s.busy != null) return
        val host = target.root.host
        val cookies = cookieHeader.split(';').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            runCatching {
                okhttp3.Cookie.Builder()
                    .name(pair.substring(0, eq).trim())
                    .value(pair.substring(eq + 1).trim())
                    .hostOnlyDomain(host)
                    .path("/")
                    .secure()
                    .httpOnly()
                    .build()
            }.getOrNull()
        }
        if (cookies.isEmpty()) return
        graph.cookieJar.saveFromResponse(target.root, cookies)
        val attempt = AuthAttempt(AuthAttempt.Kind.SigningIn, target.displayHost, SystemClock.elapsedRealtime())
        // Note: phase is not touched. The user is still looking at the WebView; only success changes screens.
        _state.update { it.copy(auth = attempt) }
        authJob = scope.launch {
            graph.api.credentials = null
            when (val result = graph.api.refreshUser(target, includeBalance = true)) {
                is ApiResult.Err -> _state.update { if (it.auth === attempt) it.copy(auth = null) else it }
                is ApiResult.Ok -> enterReady(target, result.value, creds = null, announce = true)
            }
        }
    }
```

```kotlin
// ---- core/Session.kt, boot(): replace the `if (creds == null) { … }` block (Session.kt:499-502) -------

            if (creds == null) {
                // A session adopted from the web sign-in has no password to replay; try its cookie instead.
                val hasWebSession = withContext(Dispatchers.IO) { graph.secrets.webSessionAdopted } &&
                    graph.cookieJar.loadForRequest(target.root).isNotEmpty()
                if (!hasWebSession) {
                    _state.update { it.copy(phase = Phase.SignedOut, host = target.displayHost) }
                    return@launch
                }
                val attempt = AuthAttempt(AuthAttempt.Kind.Restoring, target.displayHost, SystemClock.elapsedRealtime())
                _state.update { it.copy(phase = Phase.Working, busy = "Signing in", auth = attempt) }
                authJob = scope.launch {
                    when (val result = graph.api.refreshUser(target, includeBalance = true)) {
                        is ApiResult.Ok -> enterReady(target, result.value, creds = null, announce = false)
                        is ApiResult.Err -> _state.update {
                            if (it.auth !== attempt) it
                            else if (result.failure is PharosFailure.Offline || result.failure is PharosFailure.Timeout) {
                                if (it.jobs.isNotEmpty()) it.copy(phase = Phase.Ready, busy = null, auth = null, stale = true)
                                else it.copy(phase = Phase.SignedOut, busy = null, auth = null, failure = result.failure)
                            } else it.copy(phase = Phase.SignedOut, busy = null, auth = null, failure = result.failure)
                        }
                    }
                }
                return@launch
            }
```

```kotlin
// ---- data/store/SecureStore.kt, add property + key; clear it with the credential -----------------------

    /** True after a sign-in adopted from the Print Center WebView (SSO), which has no password to replay. */
    var webSessionAdopted: Boolean
        get() = prefs.getBoolean(KEY_WEB_SESSION, false)
        set(value) = prefs.edit().putBoolean(KEY_WEB_SESSION, value).apply()

    fun forgetCredentialOnly() {
        prefs.edit().remove(KEY_USER).remove(KEY_PASS).remove(KEY_REMEMBER).remove(KEY_WEB_SESSION).apply()
    }

    // in companion object:
        const val KEY_WEB_SESSION = "web_session"
```

```kotlin
// ---- ui/PrintCenterWebView.kt: new parameters + cookie read-back (full function in L-07) ---------------
//   title: String = "Print Center"
//   onWebSession: ((cookieHeader: String) -> Unit)? = null
```

Also: SSO users have no password, so when the web session ends, `refresh` gets `Unauthenticated`. That path should push
`Route.MasonLogin` instead of the password form when `secrets.webSessionAdopted` is true. Wire this up wherever the
refresh-failure → SignedOut transition lives (see #35).

**On-device verification needed:** check that `GET /PharosAPI/logon` accepts the SPA's cookie without the `PHAROS-USER`
header on GMU. The stock app's native-to-web handoff suggests it does: it is the same cookie in the other direction.

---

### L-07 · P2 · Print Center WebView: TOFU ignored, mixed content allowed, external schemes break, no file chooser

**Where:** `ui/PrintCenterWebView.kt:101-136`.

**What the user sees:**
- Self-signed or TOFU-approved server: the API works because the user approved it, but the WebView rejects it (system
  trust store) and shows "Check your connection and try loading the page again." That message is wrong, and retrying
  never helps.
- `mailto:`/`tel:`/`intent:` links in the SPA or on the CAS page show `ERR_UNKNOWN_URL_SCHEME`.
- The Print Center's own "upload" button does nothing (`onShowFileChooser` is not implemented).
- `MIXED_CONTENT_COMPATIBILITY_MODE` on a page that collects a university password.
- The title says "Print Center" on the SSO route, and the back-arrow's description is "Close".

**Fix (full replacement of `ui/PrintCenterWebView.kt` function):**

```kotlin
package dev.ahnafnafee.masonprint.ui

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.ahnafnafee.masonprint.core.MpLog
import dev.ahnafnafee.masonprint.data.net.fingerprint
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PrintCenterWebView(
    url: String,
    cookies: List<String>,
    onBack: () -> Unit,
    title: String = "Print Center",
    /** The app's TOFU decision, so the WebView honours exactly the certificates the user approved. */
    isTrusted: (host: String, fingerprint: String) -> Boolean = { _, _ -> false },
    /** Called with the Pharos host's cookie header on each main-frame load there (L-06). */
    onWebSession: ((cookieHeader: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    var progress by remember { mutableStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    var pendingChooser by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val currentOnWebSession by rememberUpdatedState(onWebSession)
    val currentIsTrusted by rememberUpdatedState(isTrusted)
    val pharosHost = remember(url) { Uri.parse(url).host.orEmpty() }

    val chooser = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pendingChooser?.onReceiveValue(uris.toTypedArray())
        pendingChooser = null
    }

    BackHandler(enabled = true) {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else onBack()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, style = MaterialTheme.typography.titleMedium) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to Mason Print")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (progress in 1..99) {
                LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth().height(3.dp))
            }

            Box(Modifier.fillMaxSize()) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            // A page that collects a university password does not load plain-HTTP subresources.
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)

                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)

                            webViewClient = object : WebViewClient() {
                                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                    pageError = null
                                }

                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val scheme = request.url.scheme?.lowercase()
                                    if (scheme == "https" || scheme == "http") return false
                                    // mailto:, tel:, intent:, a payment app — hand to the system, never render an error page.
                                    return try {
                                        val intent = if (scheme == "intent") {
                                            Intent.parseUri(request.url.toString(), Intent.URI_INTENT_SCHEME)
                                                .addCategory(Intent.CATEGORY_BROWSABLE)
                                                .setComponent(null)
                                                .setSelector(null)
                                        } else {
                                            Intent(Intent.ACTION_VIEW, request.url)
                                        }
                                        context.startActivity(intent)
                                        true
                                    } catch (_: ActivityNotFoundException) {
                                        true
                                    } catch (_: java.net.URISyntaxException) {
                                        true
                                    }
                                }

                                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                                    // Honour the app's TOFU decision and nothing else: proceed only for a host +
                                    // fingerprint the user explicitly approved on the certificate screen.
                                    val host = runCatching { Uri.parse(error.url).host }.getOrNull().orEmpty()
                                    val fp = error.certificate.toX509()?.fingerprint()
                                    if (fp != null && currentIsTrusted(host, fp)) {
                                        handler.proceed()
                                    } else {
                                        handler.cancel()
                                        pageError = "This page's certificate is not one you have approved. " +
                                            "Sign in from the app first so you can review it, then open this page again."
                                    }
                                }

                                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                    if (request.isForMainFrame) pageError = "The page returned an error (${response.statusCode})."
                                }

                                override fun onPageFinished(view: WebView, finishedUrl: String) {
                                    MpLog.info("web", "Print Center page loaded")
                                    val adopt = currentOnWebSession ?: return
                                    val pageHost = runCatching { Uri.parse(finishedUrl).host }.getOrNull()
                                    if (pageHost.equals(pharosHost, ignoreCase = true)) {
                                        cm.getCookie(finishedUrl)?.takeIf { it.isNotBlank() }?.let(adopt)
                                    }
                                }

                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) {
                                        MpLog.error("web", "Print Center failed: ${error.description}")
                                        pageError = "Check your connection and try loading the page again."
                                    }
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                }

                                override fun onShowFileChooser(
                                    view: WebView,
                                    filePathCallback: ValueCallback<Array<Uri>>,
                                    params: FileChooserParams,
                                ): Boolean {
                                    pendingChooser?.onReceiveValue(null)
                                    pendingChooser = filePathCallback
                                    return try {
                                        chooser.launch(arrayOf("*/*"))
                                        true
                                    } catch (_: ActivityNotFoundException) {
                                        pendingChooser = null
                                        false
                                    }
                                }
                            }
                            webView = this
                            if (cookies.isEmpty()) loadUrl(url) else {
                                var remaining = cookies.size
                                cookies.forEach { cookie ->
                                    cm.setCookie(url, cookie) {
                                        remaining--
                                        if (remaining == 0 && webView === this) {
                                            cm.flush()
                                            loadUrl(url)
                                        }
                                    }
                                }
                            }
                        }
                    },
                    onRelease = { wv ->
                        pendingChooser?.onReceiveValue(null)
                        pendingChooser = null
                        webView = null
                        wv.stopLoading()
                        wv.destroy()
                    },
                )
                pageError?.let { error ->
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            EmptyState(title = "Could not load $title", body = error)
                            TextButton(onClick = { pageError = null; webView?.reload() }) { Text("Try again") }
                            TextButton(onClick = onBack) { Text("Back to Mason Print") }
                        }
                    }
                }
            }
        }
    }
}

/** `SslCertificate.getX509Certificate()` is API 29; below that, rebuild it from the saved-state bundle. */
private fun SslCertificate.toX509(): X509Certificate? =
    if (Build.VERSION.SDK_INT >= 29) {
        x509Certificate
    } else {
        runCatching {
            val bytes = SslCertificate.saveState(this).getByteArray("x509-certificate") ?: return null
            CertificateFactory.getInstance("X.509").generateCertificate(bytes.inputStream()) as X509Certificate
        }.getOrNull()
    }
```

---

### L-08 · P1 · Sign-in form loses everything when the user opens Help, Print Center or the certificate screen

**Where:** `ui/AuthScreens.kt:300-304` (`user`/`rememberMe` are `rememberSaveable`, `pass` is `remember`),
`ui/AppRoot.kt:162-241` (`when (router.current)` with no `SaveableStateHolder`).

**What the user sees:** They type their username and password, tap "How this works", and press Back. Both fields are
empty and the checkbox is reset. The same happens after the certificate screen appears mid-sign-in (L-09) and after a
look at the Print Center.

**Cause:** `rememberSaveable` only restores state for a composable that stays in composition (or across
recreation/process death). When `when(route)` switches branches, `SignInScreen` leaves composition and its saveable
entries are discarded. A `SaveableStateHolder` keyed by route is needed. The password is deliberately kept out of the
saved-state Bundle, which is correct, but it should be hoisted so it survives in-app navigation.

**Fix:** Wrap routes in `rememberSaveableStateHolder().SaveableStateProvider(route.id)`. Hoist the password into an
in-memory `remember` in AppRoot that is cleared on Ready/Connect/sign-out. Full code is in the **AppRoot patch** and the
**SignInScreen patch**.

---

### L-09 · P2 · Trusting a certificate does not retry what was typed; first-connect trust retries the wrong host

**Where:** `core/Session.kt:1647-1656`.

**What the user sees:**
1. First sign-in on a self-signed server with "Keep me signed in" ticked. Sign in → certificate screen → Trust. The app
   calls `connect(prefs.host)` because `storedCredentials()` is only written *after* a successful sign-in. The student is
   back on an empty form (L-08) and has to type everything again.
2. Certificate failure on the very first Connect: with L-14 the host is not persisted yet, so `connect(prefs.host)` would
   retry an empty or previous host. Today it "works" only because the host is persisted before the probe, which is
   itself a bug.

**Fix:**

```kotlin
// ---- core/Session.kt, replace trustPendingCertificate (Session.kt:1647-1656) ---------------------------

    fun trustPendingCertificate() {
        val failure = _state.value.failure as? PharosFailure.TlsNotTrusted ?: return
        // Never record an approval for nothing (L-05): a malformed fingerprint means no certificate was seen.
        if (failure.host.isBlank() || !failure.fingerprint.isSha256Fingerprint()) {
            _state.update { it.copy(failure = null) }
            return
        }
        graph.trusts.trust(
            TrustedCertificate(failure.host, failure.fingerprint, failure.subject, System.currentTimeMillis()),
        )
        _state.update { it.copy(failure = null) }
        val target = graph.target
        // What the student just typed wins over what is saved; a restore falls back to the saved credential.
        val typed = pendingCreds
        val creds = typed ?: graph.secrets.storedCredentials()
        when {
            target != null && creds != null && _state.value.phase != Phase.Connect ->
                signIn(target, creds, announce = typed != null)
            else -> connect(target?.savedAddress ?: graph.prefs.host)
        }
    }
```

(import `dev.ahnafnafee.masonprint.data.net.isSha256Fingerprint` in Session.kt.)

---

### L-10 · P2 · No way back to the server field; username never prefilled

**Where:** `ui/AuthScreens.kt:292-443` (no change-server control), `core/Session.kt` (`Phase.Connect` is only reachable
from boot with no host or from a sign-in with no target), `core/Session.kt:628` / `data/prefs/AppPrefs.kt:42-44`
(`lastUserName` is written but never read).

**What the user sees:** A student who connected to the wrong (but valid) Pharos host, or who changes campus, has no
control on the sign-in screen to change it. They have to clear app data. A returning student whose password was not
remembered, or whose restore failed, retypes their username every time.

**Fix:** `Session.changeServer()` and `Session.lastUserName()` (L-02 patch). The SignInScreen gets a "Not your server?
Change" link and `initialUser` (SignInScreen patch). On a shared phone the prefill is a mild exposure. If that matters,
the Diagnostics "Sign out and forget this device" path should also clear `prefs.lastUserName`.

---

### L-11 · P2 · IME and autofill

**Where:** `ui/AuthScreens.kt:146-158` (host), `:353-361` (username), `:368-388` (password), `core/Session.kt:553`.

**What the user sees / cause:**
- Password managers (Google, Bitwarden, 1Password) have no content-type hints on either field. They may not offer to
  fill, and they never offer to **save** after a successful sign-in, because nothing calls `AutofillManager.commit()`.
- The username and host fields keep autocorrect and suggestions on. The keyboard "corrects" NetIDs and hostnames, and
  some keyboards learn the username.
- `ImeAction.Next` relies on default focus traversal. There is no explicit `FocusRequester`, and after a rejected
  password the cursor is not put back in the password field.
- Students often type their email (`name@gmu.edu`). Nothing hints that the form wants the bare username.
- The UI enables Sign in on `pass.isNotEmpty()`, but `Session.signIn` returns on `password.isBlank()`. A
  whitespace-only password makes the button tap a silent no-op (fixed in the L-02 patch).
- Fields stay editable while a sign-in is in flight, so edits during the wait are silently ignored.

**Fix:** SignInScreen and ConnectScreen patches below. `ContentType.Username` / `ContentType.Password` semantics,
`autoCorrectEnabled = false`, an explicit `FocusRequester`, `readOnly` while signing in, and `autofill?.commit()` in
AppRoot when SignIn → Ready.

---

### L-12 · P1 · Keystore and EncryptedSharedPreferences run on the main thread inside `onCreate`

**Where:** `MainActivity.kt:84-85` (`graph.session` in `onCreate` before `setContent`), `core/Session.kt:271`
(`Dispatchers.Main.immediate`), `:285` (`devices = cachedDevices()` JSON decode in the constructor), `:450-454`
(`cookieJar.restore()` → `SecureStore.load()`, then `secrets.storedCredentials()`), `data/store/SecureStore.kt:29-43`
(`MasterKey.Builder…build()` + `EncryptedSharedPreferences.create` in the property initialiser), `:83-89` (`load`/`save`
are `suspend` but never leave the caller's thread).

**What the user sees:** A slow first frame (window background only) on every cold start. On low-end devices and after
reboot, Keystore binder calls plus Tink initialisation commonly take hundreds of ms, and seconds are possible. Because
`Main.immediate` runs the launched coroutine synchronously until its first *real* suspension, all of this happens inside
`onCreate`. The "Opening Mason Print" spinner cannot even appear, and the ANR clock is running. The cached printer list,
roughly 302 devices of JSON, is also decoded on main in the Session constructor.

**Fix:**

```kotlin
// ---- core/Session.kt, AppState construction in `class Session` (Session.kt:275-287) --------------------

    private val _state = MutableStateFlow(
        AppState(
            host = graph.prefs.host,
            costCenter = graph.prefs.lastAccount?.let { graph.prefs.costCenterFor(it) },
            savedCostCenters = graph.prefs.lastAccount?.let { graph.prefs.savedCostCentersFor(it) } ?: emptyList(),
            // Decoded off the main thread in boot(); a 302-row JSON decode does not belong in onCreate.
            devices = emptyList(),
        ),
    )
```

```kotlin
// ---- core/Session.kt, replace boot() (Session.kt:450-506) ---------------------------------------------

    private fun boot() {
        scope.launch {
            // Keystore + EncryptedSharedPreferences construction, cookie decryption, the credential read and
            // the printer-cache decode are disk/binder/CPU work. On Main.immediate they would run inside
            // MainActivity.onCreate, before the first frame. Do them off main; touch state only on main.
            val (host, creds) = withContext(Dispatchers.IO) {
                graph.cookieJar.restore()
                graph.prefs.host to graph.secrets.storedCredentials()
            }
            launch {
                val cached = withContext(Dispatchers.Default) { cachedDevices() }
                if (cached.isNotEmpty()) _state.update { if (it.devices.isEmpty()) it.copy(devices = cached) else it }
            }
            if (host.isBlank()) {
                _state.update { it.copy(phase = Phase.Connect) }
                return@launch
            }
            val target = PharosTarget.parse(host)
                ?: run {
                    _state.update { it.copy(phase = Phase.Connect) }
                    return@launch
                }
            graph.useTarget(target)
            _state.update { it.copy(host = target.displayHost) }
            val restored = graph.snapshot.loadAsync()
            if (creds != null && restored != null && restored.snapshot.host == target.displayHost) {
                settings = restored.snapshot.settingsBody?.let {
                    runCatching { SettingsDocument(it.toJsonObject()) }.getOrNull()
                }
                val history = restored.user?.let { user ->
                    withContext(Dispatchers.IO) { loadReleaseHistory(target.savedAddress, user.accountKey) }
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
            if (creds == null) {
                // (L-06 web-session restore block goes here; plain version:)
                _state.update { it.copy(phase = Phase.SignedOut, host = target.displayHost) }
                return@launch
            }
            // signIn() itself sets phase = Working + auth = Restoring synchronously.
            signIn(target, creds, announce = false)
        }
    }
```

```kotlin
// ---- data/store/SecureStore.kt: make the suspend API actually leave the caller's thread ---------------

    override suspend fun load(): List<String> = withContext(Dispatchers.IO) {
        if (encryptedAtRest) prefs.getStringSet(KEY_COOKIES, emptySet())?.toList().orEmpty() else emptyList()
    }

    override suspend fun save(entries: List<String>) = withContext(Dispatchers.IO) {
        if (encryptedAtRest) prefs.edit().putStringSet(KEY_COOKIES, entries.toSet()).apply()
    }

    override suspend fun clear() = withContext(Dispatchers.IO) {
        prefs.edit().clear().apply()
    }

    // imports: kotlinx.coroutines.Dispatchers, kotlinx.coroutines.withContext
```

Further notes, no patch: `trustPendingCertificate` and `saveReleaseHistory` still touch `secrets` on main. That is cheap
once the store is initialised, but they could also move to IO. `androidx.security:security-crypto` is deprecated
upstream. Plan a migration to a Keystore-wrapped AES-GCM key over DataStore when convenient.

---

### L-13 · P2 · "Keep me signed in" promises encrypted storage when there is none

**Where:** `ui/AuthScreens.kt:389-401`, `data/store/SecureStore.kt:38-43, 76-81`.

**What the user sees:** On a device where the Keystore failed (the fallback branch), the checkbox is ticked by default and
the copy says "Your password is saved in encrypted storage on this phone". `saveCredentials` then returns without saving.
The student learns this only from a post-sign-in snackbar, and again at the next launch when they are asked to sign in.

**Fix:** Pass `canRemember = session.canRememberPassword` to SignInScreen. When false, disable the toggle, untick it and
say why (SignInScreen patch).

---

### L-14 · P2 · Connect: host persisted before validation, stale error visible during retry, two sequential calls

**Where:** `core/Session.kt:515-548`, `core/AppGraph.kt:79-82`.

**What the user sees:**
- They type a typo host, it fails, and they kill the app. Next launch boots straight to the sign-in form for the typo
  host, because `useTarget` persisted it before the probe. Combined with L-10, they cannot get back.
- They press Connect again after a failure. The previous red card stays on screen under "Contacting…" until the new
  result arrives.
- `probe` then `settings` run sequentially, each with a 30 s timeout.
- `connect()` cancels the queue/receipt watchers *before* its busy guard returns, so a rejected double-tap still stops
  background work.

**Fix:** In the L-02 `connect()` patch: guard first, `failure = null` at start, `useTarget(persist = false)` until
success, settings capped at 10 s with the probe body as fallback.

---

### L-15 · P1 · Sign-out: unconfirmed in the queue menu; can crash or hang on the WebView wipe

**Where:** `ui/QueueScaffold.kt:411-419` (Log off → `session.signOut()` directly), `ui/AccountScreen.kt:292-303` and
`ui/DiagnosticsScreen.kt:262-269` (both confirm), `core/Session.kt:1611-1638`, `core/Session.kt:1703-1712`
(`forgetWebSession`).

**What the user sees:**
- One mis-tap on "Log off" in the overflow menu, next to Diagnostics, signs out immediately. That wipes the saved
  password, the cached queue and the **release receipts** (`SecureStore.clear()` clears the whole file), and cancels an
  in-flight upload. Account and Diagnostics both ask first, so the behaviour is inconsistent.
- During a WebView update, or on devices with no WebView provider, `CookieManager.getInstance()` throws. The throw
  happens inside `scope.launch`, which has no handler, so the app crashes mid-sign-out. If `removeAllCookies` never calls
  back (seen with some provider bugs), the coroutine never finishes. `busy` stays `"Signing out"`, and AppRoot shows
  `Waiting("Signing out")` **forever** with no escape.
- The wait says only "Signing out", for up to 5 s (logout timeout), plus the WebView wipe.

**Fix (core/Session.kt):**

```kotlin
    fun signOut() {
        val target = graph.target ?: return
        if (_state.value.busy == "Signing out") return
        authJob?.cancel()
        authJob = null
        pendingCreds = null
        val watcher = notificationJob
        watcher?.cancel()
        val receipts = receiptWatcher
        receipts?.cancel()
        val previous = scope
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        _state.update { it.copy(phase = Phase.Working, busy = "Signing out", user = null, auth = null) }
        scope.launch {
            try {
                previous.coroutineContext.job.cancelAndJoin()
                watcher?.join()
                receipts?.join()
                withTimeoutOrNull(5_000) { graph.api.logout(target) }
                try {
                    graph.forgetSession()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    MpLog.warn("session", "local session wipe failed", e)
                }
                // Bounded: a WebView provider that never calls back must not pin the app on "Signing out".
                try {
                    withTimeoutOrNull(3_000) { forgetWebSession() }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // No WebView provider, or one mid-update: there is no web session to clear.
                    MpLog.warn("session", "web session not cleared", e)
                }
            } finally {
                settings = null
                savedJobsPage = null
                _state.value = AppState(
                    phase = Phase.SignedOut,
                    host = target.displayHost,
                    apiVersion = graph.prefs.lastApiVersion,
                    notice = "Signed out. This phone's session, cached queue, and release receipts were cleared.",
                )
            }
        }
    }
```

**Fix (ui/QueueScaffold.kt, `QueueOverflow`):** Confirm, and name the in-flight upload.

```kotlin
    var confirmLogOff by rememberSaveable { mutableStateOf(false) }
    val uploading = session.state.collectAsState().value.upload != null

    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        // … existing items …
        DropdownMenuItem(
            text = { Text("Log off") },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, null) },
            onClick = {
                onDismiss()
                confirmLogOff = true
            },
        )
    }

    if (confirmLogOff) {
        AlertDialog(
            onDismissRequest = { confirmLogOff = false },
            title = { Text("Log off?") },
            text = {
                Text(
                    (if (uploading) "A document is still uploading. Logging off stops it. " else "") +
                        "This ends your session on the server and clears this phone's saved password, " +
                        "cached queue and release receipts.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogOff = false
                    session.signOut()
                }) { Text("Log off") }
            },
            dismissButton = {
                TextButton(onClick = { confirmLogOff = false }) { Text("Cancel") }
            },
        )
    }
    // imports: androidx.compose.material3.AlertDialog, androidx.compose.runtime.collectAsState,
    //          androidx.compose.runtime.saveable.rememberSaveable, getValue/setValue/mutableStateOf
```

The sign-out Waiting gets a detail line (AppRoot patch).

---

### L-16 · P3 · Session cookies are written to disk even when "Keep me signed in" is off

**Where:** `data/net/PersistentCookieJar.kt:57-66, 82-89`.

**What happens:** Every cookie is persisted, including non-persistent (session) cookies, and they are restored at the
next boot. With "Keep me signed in" unticked, the copy says "You will need to sign in again after restarting the app",
yet a live server session cookie sits in storage. With L-06's cookie restore enabled, this would silently sign a user
back in after they chose not to be remembered.

**Fix:**

```kotlin
class PersistentCookieJar(
    private val store: CookieSnapshotStore,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    /** Whether browser-session cookies may outlive the process (remembered password or adopted SSO). */
    private val persistSessionCookies: () -> Boolean = { false },
) : CookieJar {
    // …
    internal suspend fun persist() = persistence.withLock {
        val keepSession = runCatching(persistSessionCookies).getOrDefault(false)
        val entries = synchronized(lock) {
            cookies.values
                .filter { it.expiresAt > System.currentTimeMillis() && (it.persistent || keepSession) }
                .map { cookie ->
                    val origin = HttpUrl.Builder().scheme(if (cookie.secure) "https" else "http")
                        .host(cookie.domain).encodedPath(cookie.path).build()
                    "$origin\n$cookie"
                }
        }
        try { store.save(entries) } catch (error: Exception) {
            if (error is CancellationException) throw error
        }
    }
}

// core/AppGraph.kt
    val cookieJar: PersistentCookieJar by lazy {
        PersistentCookieJar(secrets, persistSessionCookies = { secrets.rememberMe || secrets.webSessionAdopted })
    }
```

---

### L-17 · P3 · Error presentation on Connect and Sign in

**Where:** `ui/AuthScreens.kt:177, 410` (card under the button and the Print Center block), `:489-516`.

**What the user sees:** The failure card appears *below* the primary button, and on small phones below the fold. A bad
password is not marked on the password field. "This one is usually temporary. Try again." has no button. TalkBack users
are not told the attempt failed.

**Fix:** In the screen patches below: the card moves directly above the primary button, the password field gets
`isError` + supporting text for `Unauthenticated`, and the card gets a polite live region. For `FailureSummary`, add an
optional retry:

```kotlin
@Composable
fun FailureSummary(failure: PharosFailure?, onRetry: (() -> Unit)? = null) {
    if (failure == null) return
    Card(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(failure.headline(), style = MaterialTheme.typography.titleSmall)
            failure.detailLine()?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            }
            if (failure.retryable) {
                if (onRetry != null) {
                    TextButton(onClick = onRetry, contentPadding = PaddingValues(0.dp)) { Text("Try again") }
                } else {
                    Text(
                        "This one is usually temporary. Try again.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
    }
}
```

---

### L-18 · P3 · Host suggestions are not tappable

**Where:** `ui/AuthScreens.kt:169-175`. Fix: `AssistChip`s that fill the field (ConnectScreen patch).

### L-19 · P3 · Restore always replays the password

**Where:** `core/Session.kt:450-505` → `signIn(…, announce = false)` → `/logon` with the password header. `refreshUser`'s
own KDoc (PharosClient.kt:189-193) describes the intended cheaper path: validate the restored cookie first. Suggested
follow-up: on restore, try `refreshUser` with the restored jar, and fall back to `logon` only on `Unauthenticated`. That
gives a faster warm start and less credential traffic. No patch here, because it changes the restore error matrix and
needs the tests #33 asks for.

---

## Screen patches

### ConnectScreen (replace `ConnectScreen`, AuthScreens.kt:114-190)

```kotlin
@Composable
internal fun ConnectScreen(
    state: AppState,
    onConnect: (String) -> Unit,
    onCancel: () -> Unit,
    onOpenPrintCenter: () -> Unit,
    canOpenPrintCenter: Boolean = false,
) {
    var host by rememberSaveable { mutableStateOf(state.host.ifBlank { BuildConfig.GMU_HOST }) }
    val attempt = state.auth?.takeIf { it.kind == AuthAttempt.Kind.Connecting }
    val canSubmit = host.isNotBlank() && state.busy == null && attempt == null

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            MasonWordmark()
            Spacer(Modifier.height(12.dp))
            Text("Mason Print", style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        Text(
            "Upload documents, choose a campus printer, and review the cost before printing.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = host,
            onValueChange = { host = it.replace("\n", "") },
            label = { Text("Print server") },
            supportingText = { Text("Enter your campus print server or paste its Print Center link.") },
            singleLine = true,
            readOnly = attempt != null,
            shape = MaterialTheme.shapes.medium,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Go,
                autoCorrectEnabled = false,
                capitalization = KeyboardCapitalization.None,
            ),
            keyboardActions = KeyboardActions(onGo = { if (canSubmit) onConnect(host) }),
            modifier = Modifier.fillMaxWidth(),
        )

        // The stock app hard-coded its server; here the known ones are one tap away.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            BuildConfig.SUGGESTED_HOSTS.split(',').map(String::trim).filter(String::isNotEmpty).forEach { suggestion ->
                AssistChip(
                    onClick = { host = suggestion },
                    enabled = attempt == null,
                    label = { Text(suggestion, style = MaterialTheme.typography.labelMedium) },
                )
            }
        }

        // Directly above the action it is about (L-17).
        FailureSummary(state.failure, onRetry = if (canSubmit) ({ onConnect(host) }) else null)

        if (attempt == null) {
            Button(
                onClick = { onConnect(host) },
                enabled = canSubmit,
                shape = MasonPillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("Connect") }
        } else {
            InlineWait(label = "Contacting ${attempt.host}…", attempt = attempt, onCancel = onCancel)
        }

        if (canOpenPrintCenter) {
            OutlinedButton(onClick = onOpenPrintCenter, modifier = Modifier.fillMaxWidth()) {
                Text("Sign in through the Print Center instead")
            }
            Text(
                "Needed only if your campus requires single sign-on (CAS/MFA) that this app cannot complete natively.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
```

If more than two suggestions are configured, swap the `Row` for `FlowRow` (`androidx.compose.foundation.layout.FlowRow`).

### SignInScreen (replace `SignInScreen`, AuthScreens.kt:290-443)

```kotlin
@Composable
internal fun SignInScreen(
    state: AppState,
    password: String,
    onPasswordChange: (String) -> Unit,
    initialUser: String,
    canRemember: Boolean,
    onSignIn: (username: String, password: String, remember: Boolean) -> Unit,
    onCancel: () -> Unit,
    onChangeServer: () -> Unit,
    onOpenPrintCenter: () -> Unit,
    onHelp: () -> Unit,
    canOpenPrintCenter: Boolean,
) {
    // Saveable (with the route-keyed SaveableStateProvider in AppRoot) so Help / Print Center / the
    // certificate screen no longer wipe them. The password is hoisted and in-memory only (AppRoot).
    var user by rememberSaveable { mutableStateOf(initialUser) }
    var rememberMe by rememberSaveable { mutableStateOf(canRemember) }
    // Not rememberSaveable: a revealed password must not survive the app going to the background.
    var showPass by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { showPass = false }

    val attempt = state.auth?.takeIf { it.kind == AuthAttempt.Kind.SigningIn }
    val signingIn = attempt != null
    val canSubmit = user.isNotBlank() && password.isNotEmpty() && state.busy == null && !signingIn
    val submit: () -> Unit = { if (canSubmit) onSignIn(user.trim(), password, rememberMe && canRemember) }
    val passwordFocus = remember { FocusRequester() }
    val rejected = state.failure is PharosFailure.Unauthenticated

    // A rejected password: keep the username, empty the password, put the cursor back in it.
    LaunchedEffect(state.failure) {
        if (state.failure is PharosFailure.Unauthenticated) {
            onPasswordChange("")
            passwordFocus.requestFocus()
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Column(modifier = Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            MasonWordmark()
            Spacer(Modifier.height(12.dp))
            Text("Mason Print", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    state.host + if (state.apiVersion != null) "  ·  API ${state.apiVersion}" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onChangeServer, enabled = !signingIn) { Text("Change") }
            }
        }

        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("What this app is for", style = MaterialTheme.typography.titleMedium)
                Text(
                    "It holds documents you upload, then prints them when you release one at a campus " +
                        "printer. You pay at the printer, not when you upload.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onHelp, contentPadding = PaddingValues(0.dp)) { Text("How this works") }
            }
        }

        OutlinedTextField(
            value = user,
            onValueChange = { user = it.replace("\n", "") },
            label = { Text("Mason username") },
            supportingText = {
                Text(
                    if (user.contains('@')) "Use your username only — the part before @."
                    else "Your Mason username, without @gmu.edu.",
                )
            },
            singleLine = true,
            readOnly = signingIn,
            shape = MaterialTheme.shapes.medium,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Email,
                imeAction = ImeAction.Next,
                autoCorrectEnabled = false,
                capitalization = KeyboardCapitalization.None,
            ),
            keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            label = { Text("Password") },
            singleLine = true,
            readOnly = signingIn,
            isError = rejected,
            supportingText = if (rejected) {
                { Text("That username and password were not accepted.") }
            } else null,
            shape = MaterialTheme.shapes.medium,
            visualTransformation = if (showPass) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showPass = !showPass }) {
                    Icon(
                        if (showPass) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                        contentDescription = if (showPass) "Hide the password" else "Show the password",
                    )
                }
            },
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
                autoCorrectEnabled = false,
            ),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(passwordFocus)
                .semantics { contentType = ContentType.Password },
        )

        Row(
            Modifier.fillMaxWidth().toggleable(
                value = rememberMe && canRemember,
                enabled = canRemember && !signingIn,
                role = Role.Checkbox,
                onValueChange = { rememberMe = it },
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = rememberMe && canRemember, onCheckedChange = null, enabled = canRemember && !signingIn)
            Text("Keep me signed in", style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            when {
                !canRemember -> "Secure storage is not working on this phone, so your password cannot be saved. " +
                    "You will need to sign in each time you open the app."
                rememberMe -> "Your password is saved in encrypted storage on this phone to restore your session."
                else -> "Your password will not be saved. You will need to sign in again after restarting the app."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Above the action it is about (L-17); the bad-password case is already on the field itself.
        if (!rejected) FailureSummary(state.failure, onRetry = if (canSubmit) submit else null)

        if (attempt == null) {
            Button(
                onClick = submit,
                enabled = canSubmit,
                shape = MasonPillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("Sign in") }
        } else {
            InlineWait(label = "Signing in…", attempt = attempt, onCancel = onCancel)
        }

        if (canOpenPrintCenter) {
            val single = state.capabilities?.sso is Sso.Cas
            OrDivider()
            FilledTonalButton(
                onClick = onOpenPrintCenter,
                enabled = !signingIn,
                shape = MasonPillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                ButtonGlyph(Icons.Filled.Language)
                Text(
                    if (single) "Sign in with Mason single sign-on" else "Use the web Print Center",
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                if (single) {
                    "Opens the university's own sign-in page inside this app. When you finish there, " +
                        "Mason Print signs in with it too."
                } else {
                    "Opens the university's own print page inside this app."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
```

The new SSO copy ("Mason Print signs in with it too") is only true once L-06 lands. Ship them together.

---

## AppRoot patch (ui/AppRoot.kt)

Imports to add:

```kotlin
import android.os.SystemClock
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.platform.LocalAutofillManager
import dev.ahnafnafee.masonprint.core.AuthAttempt
```

Replace the phase effect (AppRoot.kt:115-128), the Waiting gate (:152-155) and the route `when` (:161-245) as follows.
The other effects (queue watcher, notices, certificate push, code resolution) are unchanged.

```kotlin
    val saveable = rememberSaveableStateHolder()
    val autofill = LocalAutofillManager.current

    // In memory only — never in the saved-state Bundle — but it survives Help, Print Center and the
    // certificate screen (L-08). Cleared as soon as it has done its job or the context changes.
    var password by remember { mutableStateOf("") }

    // ---- the phase decides the root of the stack; the user decides what sits above it --------
    LaunchedEffect(state.phase) {
        val root = when (state.phase) {
            Phase.Connect -> Route.Campus
            Phase.SignedOut -> Route.SignIn
            Phase.Ready -> Route.Queue
            // Working: the sign-in form shows its own inline wait; a restore is covered by the full-screen
            // Waiting below, so whatever frame sits underneath is never seen (L-01).
            Phase.Boot, Phase.Working -> return@LaunchedEffect
        }
        if (root == Route.Queue && router.current == Route.SignIn) {
            // Tell the password manager the sign-in succeeded, so it offers to save (L-11).
            autofill?.commit()
        }
        if (root != Route.SignIn) password = ""
        if (root != Route.Queue) {
            // A new account must not inherit the previous one's scroll positions and half-typed searches.
            Route.entries
                .filter { it != Route.Campus && it != Route.SignIn && it != Route.Help }
                .forEach { saveable.removeState(it.id) }
        }
        keyboard?.hide()
        router.reset(root)
    }

    // … certificate / code / notice effects unchanged …

    // ---- full-screen waits ---------------------------------------------------------------------
    val auth = state.auth
    if (state.phase == Phase.Boot) {
        Waiting("Opening Mason Print")
        return
    }
    if (state.busy == "Signing out") {
        val started = remember { SystemClock.elapsedRealtime() }
        Waiting(
            label = "Signing out",
            detail = "Ending your session on ${state.host} and clearing this phone.",
            startedAt = started,
        )
        return
    }
    if (auth?.kind == AuthAttempt.Kind.Restoring) {
        val canShowSaved = state.user != null && state.jobs.isNotEmpty()
        Waiting(
            label = "Signing you back in",
            detail = auth.host,
            startedAt = auth.startedAt,
            host = auth.host,
            extraAction = if (canShowSaved) {
                WaitAction("Show my saved queue") { session.cancelAuth(showSavedQueue = true) }
            } else null,
            onCancel = { session.cancelAuth() },
            cancelLabel = "Sign in manually",
        )
        return
    }

    Box(Modifier.fillMaxSize()) {
        val route = router.current
        // Route-keyed saved state: leaving a screen no longer throws its rememberSaveable state away (L-08).
        saveable.SaveableStateProvider(route.id) {
            when (route) {
                Route.Campus -> ConnectScreen(
                    state = state,
                    onConnect = { host ->
                        keyboard?.hide()
                        session.connect(host)
                    },
                    onCancel = { session.cancelAuth() },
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
                    password = password,
                    onPasswordChange = { password = it },
                    initialUser = remember { session.lastUserName() },
                    canRemember = session.canRememberPassword,
                    onSignIn = { user, pass, remember ->
                        keyboard?.hide()
                        session.signIn(user, pass, remember)
                    },
                    onCancel = { session.cancelAuth() },
                    onChangeServer = { session.changeServer() },
                    onOpenPrintCenter = { router.push(Route.MasonLogin) },
                    onHelp = { router.push(Route.Help) },
                    canOpenPrintCenter = session.printCenterUrl() != null,
                )

                Route.MasonLogin, Route.PrintCenter -> {
                    val url = remember(route) { session.printCenterUrl() }
                    if (url == null) {
                        NotReady(
                            "This server did not report a Print Center address.",
                            onBack = { router.pop() },
                        )
                    } else {
                        PrintCenterWebView(
                            url = url,
                            cookies = remember(route) { session.printCenterCookies() },
                            onBack = { router.pop() },
                            title = if (route == Route.MasonLogin) "Mason sign-in" else "Print Center",
                            isTrusted = { host, fp -> graph.trusts.isTrusted(host, fp) },
                            // Only while signed out: a signed-in Print Center visit must not re-enter Ready.
                            onWebSession = if (!state.signedIn) {
                                { header -> session.adoptWebSession(header) }
                            } else null,
                        )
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

                Route.Diagnostics -> DiagnosticsScreen(
                    state = state,
                    graph = graph,
                    session = session,
                    onBack = { router.pop() },
                )

                Route.Release -> ReleaseScreen(state, session, router)
                Route.PrinterFilter -> PrinterFilterScreen(state, onBack = { router.pop() })
                Route.Help -> HelpScreen(onBack = { router.pop() })
                Route.Preview -> PreviewScreen(state, session, onBack = { router.pop() })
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

Notes on the AppRoot patch:
- `remember(route) { session.printCenterUrl() }` also fixes a latent bug. `printCenterUrl()` puts
  `System.nanoTime()` into `cachebuster`, so every recomposition (e.g. a progress tick from the WebView writing state
  above) produced a new `url` string. The WebView ignores it today because `factory` runs once, but any `update` block
  added later would reload the page in a loop.
- When SSO succeeds, `adoptWebSession` → `enterReady` → `Phase.Ready` → the phase effect resets to `Route.Queue`. The
  WebView is popped as a side effect, so the user lands on their queue.

---

## Proposed ideal login flow

**Cold launch**
1. `onCreate` paints the themed window background and calls `setContent` immediately. No Keystore, prefs decrypt or JSON
   decode on main (L-12).
2. `Waiting("Opening Mason Print")` while `boot()` reads host, credentials and cookies on IO. This is normally under
   200 ms and invisible.
3. Branch:
   - **No host** → Connect screen.
   - **Host, no saved password, no adopted web session** → Sign-in form, username prefilled from `lastUserName` (L-10).
   - **Host + saved password** → step 4.
   - **Host + adopted SSO session** → step 4 with `refreshUser` instead of `logon` (L-06).

**Silent restore**

4. Full-screen `Waiting("Signing you back in", host)` with an elapsed counter after 3 s. "This is taking longer than
   usual…" appears at 8 s and the captive-portal / connection hint at 20 s. **"Show my saved queue"** is offered from the
   first frame when a snapshot exists, and **"Sign in manually"** (also on system Back) cancels the request at the socket
   (L-01/L-02/L-03).
5. Outcomes:
   - OK → Queue, live.
   - Offline / timeout with snapshot → Queue, stale, offline card (L-04).
   - Server rejected → Sign-in form, username prefilled, password focused, field-level error.
   - Certificate changed → Certificate screen (real fingerprint only, L-05) → Trust retries the saved credential.

**Connect (first run / change server)**

6. Host field with tappable suggestion chips and autocorrect off. Connect → inline "Contacting host…" with elapsed time,
   slow hints and **Cancel**. The old error is cleared at start (L-14).
7. Outcomes:
   - Pharos answered → host persisted → Sign-in form.
   - Not Pharos / offline / timeout → error card above the Connect button with Try again. The host is *not* persisted.
   - Untrusted certificate → Certificate screen → Trust → re-probe of the *same* host (L-09).

**Password sign-in**

8. Username (Username autofill hint, "without @gmu.edu" hint), password (Password autofill hint, reveal toggle that
   resets on pause), "Keep me signed in" (disabled with a reason if the Keystore is broken, L-13), "Change" server link.
   Help and Print Center are reachable without losing anything typed (L-08).
9. Sign in → fields go read-only and the button becomes the inline wait with **Cancel** and the 8 s / 20 s hints.
10. Outcomes:
    - OK → `autofill.commit()` (password manager offers to save) → password cleared from memory → Queue. The credential is
      written to encrypted storage off main.
    - Bad password → password cleared, focused, field in error.
    - Certificate → Certificate screen → Trust **retries the typed credential** without retyping (L-09).
    - Cancel → back to an editable form, nothing persisted.

**Single sign-on**

11. "Sign in with Mason single sign-on" → `Mason sign-in` WebView. It honours the user's TOFU approvals and nothing else,
    blocks mixed content, and hands `mailto:`/`intent:` to the system. On each main-frame load back on the Pharos host,
    the cookie is offered to `adoptWebSession`. When it authenticates, the app enters Ready and the WebView is popped onto
    the Queue (L-06/L-07).
12. When the SSO web session later expires, the app routes back to the SSO page, not to a password form the user cannot
    use.

**Sign-out**

13. Every Log off entry point confirms and names what will be cleared, including an in-flight upload (L-15).
14. `Waiting("Signing out", "Ending your session on host and clearing this phone.")`. Server logout is capped at 5 s and
    the WebView wipe at 3 s. Both are wrapped, so a missing or updating WebView cannot crash or pin the screen. The `finally`
    always lands on the sign-in form with the "Signed out…" snackbar. The username is still prefilled unless the user chose
    "forget this device".

---

## Tests to add (pairs with #33)

- `SessionAuthTest` (coroutines-test, fake `PharosClient` over a `ServerSocket` that never answers):
  - restore → `auth.kind == Restoring`.
  - `cancelAuth()` → `SignedOut`, no credential saved.
  - `cancelAuth(showSavedQueue = true)` with a snapshot → `Ready && stale`.
  - connect cancel → still `Connect`, `prefs.host` unchanged.
- `toPharosFailure`: `InterruptedIOException("timeout")` → `Timeout`; bare `SSLException` → not `TlsNotTrusted`;
  `SSLPeerUnverifiedException` → `NotAPharosServer`.
- `trustPendingCertificate` with `pendingCreds` set → `logon` called with the typed credential; with a malformed
  fingerprint → nothing stored.
- Compose UI test:
  - type username/password → open Help → Back → both still present.
  - `Unauthenticated` → password empty and focused.
  - `Waiting` shows the slow hint after advancing the clock 20 s.
- Robolectric: `AppRoot` with `Phase.Working` + `auth = Restoring` never composes `ConnectScreen` (L-01 regression).
