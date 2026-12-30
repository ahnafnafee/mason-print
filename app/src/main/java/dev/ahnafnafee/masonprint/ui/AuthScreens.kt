@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.ahnafnafee.masonprint.ui

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.verticalScroll
import dev.ahnafnafee.masonprint.ui.theme.LocalMasonDarkTheme
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.runtime.remember
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import dev.ahnafnafee.masonprint.R
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Print
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ahnafnafee.masonprint.BuildConfig
import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.AuthAttempt
import dev.ahnafnafee.masonprint.data.model.Sso
import dev.ahnafnafee.masonprint.ui.theme.MasonPillShape
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import dev.ahnafnafee.masonprint.data.net.PharosTarget
import dev.ahnafnafee.masonprint.data.net.isSha256Fingerprint
import kotlinx.coroutines.delay

/**
 * The three screens that exist before a queue does: what server, do I trust it, and who are you.
 *
 * All three are *destinations*, not dialogs. That is deliberate and it is the design spec's rule
 * (§2.0.6, "Not an `AlertDialog`: the fingerprint must be selectable, copyable and comparable
 * against a published value") — the vendor app's silent `OnReceivedSslError → Proceed()` is the
 * single security decision this clone exists to undo, and a dialog whose only affordance is "OK"
 * does not exactly invite comparison.
 */

/** Milliseconds since [startedAt] (`SystemClock.elapsedRealtime()`), updated once a second. */
@Composable
private fun rememberElapsedMs(startedAt: Long?): Long {
    val elapsed by produceState(0L, startedAt) {
        value = 0L
        if (startedAt == null) return@produceState
        while (true) {
            value = SystemClock.elapsedRealtime() - startedAt
            delay(1_000)
        }
    }
    return elapsed
}

/** What to say about a network wait that runs long. On campus Wi-Fi an unaccepted sign-in page is the usual cause. */
internal fun slowHint(elapsedMs: Long, host: String): String? = when {
    elapsedMs >= 20_000 ->
        "Still no answer from $host. Check your connection. On campus or public Wi-Fi, open a browser " +
            "in case the network wants you to sign in first."
    elapsedMs >= 8_000 -> "This is taking longer than usual."
    else -> null
}

/** Seconds waited, once there are enough to matter. Silent to TalkBack, which would read every tick. */
@Composable
private fun ElapsedText(elapsedMs: Long) {
    if (elapsedMs < 3_000) return
    Text(
        "${elapsedMs / 1_000} s",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.clearAndSetSemantics {},
    )
}

/** Always composed, because TalkBack announces a change inside a live region and not its arrival. */
@Composable
private fun SlowHint(hint: String?, textAlign: TextAlign = TextAlign.Start) {
    Box(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        contentAlignment = Alignment.Center,
    ) {
        hint?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = textAlign,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/**
 * Boot, restore and sign-out wait. Expressive makes a wait something to look at, not something to
 * stare through. [onCancel] also takes the system Back button; [host] turns on the slow-network hints.
 */
@Composable
internal fun Waiting(
    label: String,
    detail: String? = null,
    startedAt: Long? = null,
    host: String? = null,
    onShowSavedQueue: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    cancelLabel: String = "Cancel",
) {
    BackHandler(enabled = onCancel != null) { onCancel?.invoke() }
    val elapsed = rememberElapsedMs(startedAt)
    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 2.dp,
        ) {
            Column(
                Modifier.padding(horizontal = 34.dp, vertical = 30.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(44.dp), strokeWidth = 4.dp)
                Spacer(Modifier.height(4.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                detail?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
                ElapsedText(elapsed)
            }
        }
        if (host != null) SlowHint(slowHint(elapsed, host), TextAlign.Center)
        if (onShowSavedQueue != null) {
            FilledTonalButton(
                onClick = onShowSavedQueue,
                shape = MasonPillShape,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("Show my saved queue") }
        }
        if (onCancel != null) {
            TextButton(onClick = onCancel, modifier = Modifier.heightIn(min = 48.dp)) { Text(cancelLabel) }
        }
    }
}

/** [Waiting] for a form: stands in for the main button, so what was typed stays readable. */
@Composable
private fun InlineWait(label: String, attempt: AuthAttempt, onCancel: () -> Unit) {
    BackHandler(onBack = onCancel)
    val elapsed = rememberElapsedMs(attempt.startedAt)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
            Text(
                label,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            )
            ElapsedText(elapsed)
            OutlinedButton(onClick = onCancel, shape = MasonPillShape) { Text("Cancel") }
        }
        SlowHint(slowHint(elapsed, attempt.host))
    }
}

/** Documents shared from another app before anyone signed in. */
@Composable
private fun WaitingDocuments(count: Int) {
    if (count <= 0) return
    NoteCard(
        title = if (count == 1) "1 document is waiting" else "$count documents are waiting",
        body = "Sign in to add ${if (count == 1) "it" else "them"} to your queue.",
        icon = Icons.Filled.Print,
    )
}

/** A web sign-in is only being checked in the background, so it never holds up the form. */
private val AppState.formReady: Boolean
    get() = busy == null || auth?.kind == AuthAttempt.Kind.WebSession

// ------------------------------------------------------------------ 1. connect

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ConnectScreen(
    state: AppState,
    onConnect: (String) -> Unit,
    onCancel: () -> Unit,
    onOpenPrintCenter: () -> Unit,
    canOpenPrintCenter: Boolean = false,
    waitingDocuments: Int = 0,
) {
    var host by rememberSaveable { mutableStateOf(state.host.ifBlank { BuildConfig.GMU_HOST }) }
    val attempt = state.auth?.takeIf { it.kind == AuthAttempt.Kind.Connecting }
    val canSubmit = host.isNotBlank() && state.formReady
    val submit: () -> Unit = { if (canSubmit) onConnect(host) }
    // The configured list can name one server twice, with and without its default port.
    val suggestions = remember {
        BuildConfig.SUGGESTED_HOSTS.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { PharosTarget.parse(it)?.displayHost ?: it }
    }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(24.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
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

        WaitingDocuments(waitingDocuments)

        OutlinedTextField(
            value = host,
            onValueChange = { host = it },
            label = { Text("Print server") },
            supportingText = {
                Text("Enter your campus print server or paste its Print Center link.")
            },
            singleLine = true,
            readOnly = attempt != null,
            shape = MaterialTheme.shapes.medium,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Go,
            ),
            keyboardActions = KeyboardActions(onGo = { submit() }),
            modifier = Modifier.fillMaxWidth(),
        )

        // The stock app hard-coded its server with no way to change it, which is why a student whose
        // campus used a different host could not use the app at all.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Suggested",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            suggestions.forEach { suggestion ->
                AssistChip(
                    onClick = { host = suggestion },
                    enabled = attempt == null,
                    label = { Text(suggestion) },
                )
            }
        }

        FailureSummary(state.failure, onRetry = if (canSubmit) submit else null)

        if (attempt == null) {
            Button(
                onClick = submit,
                enabled = canSubmit,
                shape = MasonPillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("Connect") }
        } else {
            InlineWait("Contacting ${attempt.host}", attempt, onCancel)
        }

        if (canOpenPrintCenter) {
            OutlinedButton(onClick = onOpenPrintCenter, enabled = attempt == null, modifier = Modifier.fillMaxWidth()) {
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

// ------------------------------------------------------------------ 2. certificate

/**
 * The certificate prompt, as a destination in the back stack.
 *
 * Everything on this screen exists so the SHA-256 can be *read and compared*: the fingerprint is a
 * selectable mono block, and the copy says plainly that a captive portal can forge one — the thing
 * the vendor's unconditional `Proceed()` never mentioned to anyone.
 */
@Composable
internal fun CertPrompt(
    failure: PharosFailure,
    onTrust: () -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)
    val tls = failure as? PharosFailure.TlsNotTrusted
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Unrecognised certificate") },
                navigationIcon = {
                    // Back = "not now": the same decision, one fewer target to find.
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Not now")
                    }
                },
            )
        },
    ) { insets ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(insets)
                .verticalScroll(rememberScrollState())
                .padding(MasonScreenPadding),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                failure.headline(),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                "A captive portal, or a network sitting in the middle, can present a certificate that " +
                    "looks like this one. Compare the fingerprint below with the one your campus publishes " +
                    "before trusting it.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (tls != null) {
                tls.subject?.let {
                    SectionLabel("Issued to")
                    MonoBlock(it)
                }
                SectionLabel("SHA-256 fingerprint")
                MonoBlock(tls.fingerprint)
                SectionLabel("Server")
                MonoBlock(tls.host)
            } else {
                // Defensive: the route is only pushed for a TLS failure, but the state machine is
                // asynchronous and a later failure must not crash the screen that opened for it.
                FailureSummary(failure)
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Text(
                "Mason Print asks once per fingerprint, remembers your answer in app storage, and " +
                    "lets you revoke it later from Diagnostics. The vendor's app accepted any " +
                    "certificate for this host without asking.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val approvable = tls != null && tls.host.isNotBlank() && tls.fingerprint.isSha256Fingerprint()
            if (tls != null && !approvable) {
                Text(
                    "No certificate was received, so there is nothing to approve. Go back and try again.",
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
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Not now")
            }
        }
    }
}

@Composable
private fun MasonWordmark() {
    val artwork = if (LocalMasonDarkTheme.current) R.drawable.mason_logo_vector_dark else R.drawable.mason_logo_vector
    Image(
        painter = painterResource(artwork),
        contentDescription = "George Mason University",
        modifier = Modifier.width(212.dp),
    )
}

// ------------------------------------------------------------------ 3. sign in

/**
 * [password] belongs to the caller, which keeps it in memory only: it has to outlive a trip to Help
 * or the certificate prompt, and must never reach a saved-state Bundle.
 */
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
    waitingDocuments: Int = 0,
) {
    var user by rememberSaveable { mutableStateOf(initialUser) }
    var rememberMe by rememberSaveable { mutableStateOf(true) }
    // Not rememberSaveable: a revealed password must not survive the app going to the background.
    var showPass by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { showPass = false }

    val attempt = state.auth?.takeIf { it.kind == AuthAttempt.Kind.SigningIn }
    val signingIn = attempt != null
    val keepSignedIn = rememberMe && canRemember
    val canSubmit = user.isNotBlank() && password.isNotEmpty() && state.formReady
    val submit: () -> Unit = { if (canSubmit) onSignIn(user.trim(), password, keepSignedIn) }

    val rejection = state.failure as? PharosFailure.Unauthenticated
    val passwordFocus = remember { FocusRequester() }
    val retype = rejection != null && password.isEmpty()
    LaunchedEffect(retype) { if (retype) passwordFocus.requestFocus() }

    Column(
        modifier = Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            MasonWordmark()
            Spacer(Modifier.height(12.dp))
            Text("Mason Print", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(
                state.host + if (state.apiVersion != null) "  ·  API ${state.apiVersion}" else "",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            TextButton(onClick = onChangeServer, enabled = !signingIn) { Text("Change server") }
        }

        WaitingDocuments(waitingDocuments)

        /*
         * Two sentences of orientation. This is the first screen a student ever sees, and until now
         * it asked for a university password without once saying what the app was for. Kept short on
         * purpose: the full explanation is one tap away rather than printed here.
         */
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ) {
            Column(
                Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("What this app is for", style = MaterialTheme.typography.titleMedium)
                Text(
                    "It holds documents you upload, then prints them when you release one at a campus " +
                        "printer. You pay at the printer, not when you upload.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = onHelp, contentPadding = PaddingValues(0.dp)) {
                    Text("How this works")
                }
            }
        }

        OutlinedTextField(
            value = user,
            onValueChange = { user = it },
            label = { Text("Mason username") },
            supportingText = if ('@' in user) {
                { Text("Use only the part before the @.") }
            } else null,
            singleLine = true,
            readOnly = signingIn,
            shape = MaterialTheme.shapes.medium,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Email,
                imeAction = ImeAction.Next,
            ),
            keyboardActions = KeyboardActions(onNext = { passwordFocus.requestFocus() }),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
        )
        /*
         * `KeyboardType.Password` only tells the keyboard what to do. Without a visualTransformation
         * the field drew the characters, so a university password sat on screen in the clear for
         * anyone standing behind the student. It is masked by default now, and the eye reveals it
         * deliberately — which is the point of the control.
         */
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            label = { Text("Password") },
            supportingText = if (rejection != null) {
                { Text(rejection.headline(), Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            } else null,
            isError = rejection != null,
            singleLine = true,
            readOnly = signingIn,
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
                autoCorrectEnabled = false,
                keyboardType = KeyboardType.Password,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { submit() }),
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(passwordFocus)
                .semantics { contentType = ContentType.Password },
        )
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                value = keepSignedIn,
                enabled = canRemember && !signingIn,
                role = Role.Checkbox,
                onValueChange = { rememberMe = it },
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(checked = keepSignedIn, onCheckedChange = null, enabled = canRemember && !signingIn)
            Spacer(Modifier.width(8.dp))
            Text("Keep me signed in", style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            // Was: "sends KeepMeLoggedIn=yes, exactly like the vendor app". A student is not choosing
            // a query parameter, and has never seen the vendor app. What they are choosing is whether
            // to type the password again next week.
            when {
                !canRemember -> "Secure storage is not working on this phone, so your password cannot be saved. " +
                    "You will need to sign in each time you open the app."
                rememberMe -> "Your password is saved in encrypted storage on this phone to restore your session."
                else -> "Your password will not be saved. You will need to sign in again after restarting the app."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // A rejected password is reported on its own field.
        if (rejection == null) FailureSummary(state.failure, onRetry = if (canSubmit) submit else null)

        if (attempt == null) {
            Button(
                onClick = submit,
                enabled = canSubmit,
                shape = MasonPillShape,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) { Text("Sign in") }
        } else {
            InlineWait("Signing in", attempt, onCancel)
        }
        if (state.auth?.kind == AuthAttempt.Kind.WebSession) {
            Text(
                "Checking your web sign-in…",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }

        /*
         * The web portal, offered up front rather than only after a failure.
         *
         * It used to appear solely when a sign-in had already been rejected *and* the server reported
         * CAS, so the one route that works when the app's own login will not was invisible to anyone
         * who had not failed yet. It is the university's own page and it can do things this app
         * cannot, so it belongs on screen whenever there is an address to open.
         */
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
                Text(if (single) "Sign in with Mason single sign-on" else "Use the web Print Center", textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            }
            Text(
                if (single) {
                    "Opens the university's own sign-in page inside this app. Finish there and Mason Print " +
                        "signs in too."
                } else {
                    "Opens the university's own print page inside this app. Sign in there and Mason Print signs in too."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ------------------------------------------------------------------ shared bits

/**
 * A rule with a word set into it, for a genuine either/or.
 *
 * Used between signing in here and signing in on the university's own page: they are two ways to do
 * the same thing, not a primary action and an afterthought, and a plain stack of two buttons does
 * not say that.
 */
@Composable
private fun OrDivider(label: String = "or") {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Rule(Modifier.weight(1f))
        Text(
            label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Rule(Modifier.weight(1f))
    }
}

/** One hairline, in the colour the design reserves for exactly this. */
@Composable
private fun Rule(modifier: Modifier) {
    Box(
        modifier
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outlineVariant),
    )
}

/**
 * One place that turns a [PharosFailure] into sentences.
 *
 * Every branch quotes what the server said rather than a canned string. The stock app resolved
 * failures by *exception class name* to a fixed Android string resource, so a 413 that arrived with
 * "the document exceeds the 50 MB limit" in the body was shown as "Upload failed"
 * (docs/FINDINGS.md §11) — the single change with the biggest effect on support load.
 *
 * [onRetry] is offered only for a failure that trying again could fix.
 */
@Composable
fun FailureSummary(failure: PharosFailure?, onRetry: (() -> Unit)? = null, onDismiss: (() -> Unit)? = null) {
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
            val retry = onRetry?.takeIf { failure.retryable }
            if (failure.retryable && retry == null) {
                Text(
                    "This one is usually temporary. Try again.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
            if (retry != null || onDismiss != null) {
                val ink = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    retry?.let { TextButton(onClick = it, colors = ink) { Text("Try again") } }
                    onDismiss?.let { TextButton(onClick = it, colors = ink) { Text("Dismiss") } }
                }
            }
        }
    }
}
