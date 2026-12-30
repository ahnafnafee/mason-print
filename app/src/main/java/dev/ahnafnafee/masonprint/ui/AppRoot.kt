package dev.ahnafnafee.masonprint.ui

import android.os.SystemClock
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.AppGraph
import dev.ahnafnafee.masonprint.core.AuthAttempt
import dev.ahnafnafee.masonprint.core.Op
import dev.ahnafnafee.masonprint.core.Phase
import dev.ahnafnafee.masonprint.core.Session
import dev.ahnafnafee.masonprint.core.SnackAction
import dev.ahnafnafee.masonprint.data.net.PharosFailure
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle

/**
 * The root of the app: one back stack, one snackbar host, and a switch over [Route].
 *
 * **Why a hand-written router instead of Navigation Compose.** The design spec lays the app out as
 * fourteen *screens*, several of which are steps of one flow (release → confirm → result) that must
 * share the state already sitting in [AppState], and one of which — the certificate prompt — has to
 * be a destination rather than a dialog so its fingerprint can be selected and copied. That is still
 * not a navigation *graph*: there are no arguments to serialise, no deep links to declare (the one
 * real deep link, a printer-station code from a QR payload, is resolved by [Session] into a device
 * before any screen is drawn), and no scene restoration to win, because every route here renders
 * from a `StateFlow` that already survives process death. A `NavHost` would add the navigation
 * library, a `Route`/`Directions` vocabulary, and a second copy of "where am I" — which is exactly
 * the two-sources-of-truth mistake that left the stock app showing the login page inside a
 * signed-out WebView header (docs/FINDINGS.md §8.2). [Router] is 111 lines and one `when`.
 *
 * The one thing this file does that a `NavHost` would do for free is keep the snackbar host above
 * every route. Notices go there rather than into an `AlertDialog` because a dialog makes the user
 * acknowledge a fact before they can act on it: "Signed in as A. Annafee" used to block the queue
 * until OK was pressed, and a release result used to block the balance that had just changed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(
    session: Session,
    state: AppState,
    graph: AppGraph,
    router: Router,
    onPickDocument: () -> Unit,
    preparingDocuments: Boolean = false,
) {
    val snackbar = remember { SnackbarHostState() }
    val keyboard = LocalSoftwareKeyboardController.current
    val lifecycle = LocalLifecycleOwner.current

    // Coming back reads the queue only if it has gone stale; the watcher asks refreshIfStale() itself.
    LaunchedEffect(state.signedIn, state.host, state.user?.accountKey, lifecycle) {
        if (state.signedIn) lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            session.watchQueueChanges()
        }
    }
    LaunchedEffect(state.signedIn, state.host, state.user?.accountKey, state.releaseHistory.map { it.id }, lifecycle) {
        if (state.signedIn) lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            session.pollReleaseHistory()
        }
    }

    // Building keys belong to a server; a previous campus must not hide another server's printers.
    LaunchedEffect(state.host) { ReleaseHandoff.clearFilter() }

    // ---- notices: a message with an action is a snackbar, never a modal ----------------------
    // `state.notice` is written by Session at the moments that used to deserve a dialog; the action
    // turns the acknowledgement into a navigation or a retry, which a dialog could not offer.
    LaunchedEffect(state.notice) {
        val text = state.notice ?: return@LaunchedEffect
        val action = state.noticeAction
        val slow = action != null || needsTimeToRead(text)
        val result = snackbar.showSnackbar(
            message = text,
            actionLabel = when (action) {
                SnackAction.ViewQueue -> "View queue"
                SnackAction.RetryRelease -> "Try again"
                null -> null
            },
            withDismissAction = slow,
            duration = if (slow) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        session.dismissNotice(text)
        if (result == SnackbarResult.ActionPerformed && action != null) {
            // Confirm goes straight to the Result screen while an old outcome is still there.
            session.clearOutcome()
            router.reset(Route.Queue)
            if (action == SnackAction.RetryRelease) router.push(Route.Confirm)
        }
    }

    // In memory only. It outlives Help, the web sign-in and the certificate prompt, and nothing else.
    var password by remember { mutableStateOf("") }
    val autofill = LocalAutofillManager.current

    // ---- the phase decides the root of the stack; the user decides what sits above it --------
    // `reset` on a phase change, not `push`: pressing Back out of the queue must not land on a
    // sign-in screen that no longer describes reality, and Back from the certificate prompt must not
    // return to a connection attempt that already failed. A phase that keeps the same root keeps
    // what the user has open, including a stack Android restored.
    LaunchedEffect(state.phase) {
        val root = when (state.phase) {
            Phase.Connect -> Route.Campus
            Phase.SignedOut -> Route.SignIn
            Phase.Ready -> Route.Queue
            Phase.Boot, Phase.Working -> return@LaunchedEffect
        }
        // Lets the password manager offer to save what has just worked.
        if (root == Route.Queue && password.isNotEmpty() && graph.api.credentials != null) autofill?.commit()
        if (root != Route.SignIn) password = ""
        if (router.frames.first() != root) {
            keyboard?.hide()
            router.reset(root)
        } else {
            router.cutAt { route ->
                when (route) {
                    Route.Confirm -> state.chosen.isEmpty() && state.outcome == null
                    Route.Result -> state.outcome == null
                    Route.Preview -> PreviewHandoff.location == null
                    else -> false
                }
            }
        }
    }

    // ---- each screen keeps its scroll, search and tabs for as long as it is in the stack ------
    val screens = rememberSaveableStateHolder()
    val open = router.frames.toSet()
    LaunchedEffect(open) {
        // This is also what stops the next account from inheriting them after a sign-out.
        Route.entries.filter { it !in open }.forEach { screens.removeState(it.id) }
    }

    // ---- the certificate prompt is pushed and popped by the failure it describes -------------
    LaunchedEffect(state.failure) {
        if (state.failure is PharosFailure.Unauthenticated) password = ""
        if (state.failure is PharosFailure.TlsNotTrusted) {
            if (router.current != Route.Certificate) router.push(Route.Certificate)
        } else if (router.current == Route.Certificate) {
            router.pop()
        }
    }

    LaunchedEffect(state.codeResolved) {
        if (state.codeResolved) {
            ReleaseHandoff.openedFromCode = true
            session.clearOutcome()
            // One waiting document is what someone at the printer came for, if it really is the only one.
            val only = state.jobs.filter { it.pending }.singleOrNull()?.takeIf { state.nextJobsPage == null }
            if (state.chosen.any { it.pending }) {
                router.reviewSelectedPrinter()
            } else if (only != null) {
                session.setSelection(setOf(only.location))
                router.reviewSelectedPrinter()
            } else {
                router.reset(Route.Queue)
                session.notify("Printer selected. Select the documents you want to print.")
            }
            session.consumeResolvedCode()
        }
    }

    val auth = state.auth
    if (state.phase == Phase.Boot) {
        Waiting("Opening Mason Print", startedAt = remember { SystemClock.elapsedRealtime() })
        return
    }
    if (Op.SignOut in state.ops) {
        Waiting(
            "Signing out",
            detail = "Ending your session and clearing this phone.",
            startedAt = remember { SystemClock.elapsedRealtime() },
        )
        return
    }
    if (auth?.kind == AuthAttempt.Kind.Restoring) {
        val hasSavedQueue = state.user != null && state.jobs.isNotEmpty()
        Waiting(
            "Signing you back in",
            detail = auth.host,
            startedAt = auth.startedAt,
            host = auth.host,
            onShowSavedQueue = if (hasSavedQueue) {
                { session.cancelAuth(showSavedQueue = true) }
            } else null,
            onCancel = { session.cancelAuth() },
            cancelLabel = "Sign in manually",
        )
        return
    }

    val canRemember by session.canRememberPassword.collectAsState()
    val kept by graph.pendingUploads.items.collectAsState()
    val waitingDocuments = kept.count { !it.handedOver }
    // A web sign-in still being checked gives way to whatever the user does on the form instead.
    val dropWebCheck = { if (auth?.kind == AuthAttempt.Kind.WebSession) session.cancelAuth() }

    /*
     * Screens with bottom actions host the snackbar in their own Scaffold so notices sit above the
     * controls. Other destinations share the overlay below.
     */
    Box(Modifier.fillMaxSize()) {
        val route = router.current
        screens.SaveableStateProvider(route.id) {
            when (route) {
                Route.Campus -> ConnectScreen(
                    state = state,
                    onConnect = { host ->
                        keyboard?.hide()
                        dropWebCheck()
                        session.connect(host)
                    },
                    onCancel = { session.cancelAuth() },
                    onOpenPrintCenter = { router.push(Route.MasonLogin) },
                    onAppearance = { router.push(Route.Appearance) },
                    canOpenPrintCenter = session.printCenterUrl() != null,
                    waitingDocuments = waitingDocuments,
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
                    // Null while the keystore is still opening, which is no reason to refuse.
                    canRemember = canRemember != false,
                    onSignIn = { user, pass, remember ->
                        keyboard?.hide()
                        session.signIn(user, pass, remember)
                    },
                    onCancel = { session.cancelAuth() },
                    onChangeServer = {
                        dropWebCheck()
                        session.changeServer()
                    },
                    onOpenPrintCenter = { router.push(Route.MasonLogin) },
                    onAppearance = { router.push(Route.Appearance) },
                    onHelp = { router.push(Route.Help) },
                    // Only offered when there is somewhere to go: the route renders NotReady otherwise,
                    // and a button that leads to "not available" is worse than no button.
                    canOpenPrintCenter = session.printCenterUrl() != null,
                    waitingDocuments = waitingDocuments,
                )

                Route.MasonLogin, Route.PrintCenter -> {
                    // Remembered: the address carries a cache-buster and is different on every read.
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
                            isTrusted = { host, fingerprint -> graph.trusts.isTrusted(host, fingerprint) },
                            onWebSession = if (state.signedIn) null else {
                                { page, cookieHeader -> session.adoptWebSession(page, cookieHeader) }
                            },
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
                    waitingDocuments = waitingDocuments,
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
                Route.Preview -> PreviewScreen(state, session, onBack = { router.pop() }, router = router)
                Route.Confirm -> ConfirmRelease(state, session, router, snackbar)
                Route.Result -> ReleaseResult(state, session, router)
                Route.ReleasedJobs -> ReleasedJobsScreen(state, session, router)

                Route.Account, Route.Statement -> AccountScreen(state, session, router, initialHistory = route == Route.Statement)
                Route.Appearance -> AppearanceScreen(graph.prefs, onBack = { router.pop() })
                Route.CostCenters -> CostCentersScreen(state, session, router)
                Route.AddFunds -> AddFundsScreen(state, session, router)
            }
        }
        if (router.current != Route.Queue && router.current != Route.Confirm) {
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().imePadding())
        }
    }
}

/** Warnings and anything longer than a glance. */
private fun needsTimeToRead(text: String): Boolean =
    text.length > 60 || listOf("could not", "refused", "again").any { text.contains(it, ignoreCase = true) }

/** Honest placeholder for a route whose screen has not been ported yet — not a blank frame. */
@Composable
internal fun NotReady(what: String, onBack: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(
            Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Print Center unavailable", style = MaterialTheme.typography.titleLarge)
            Text(
                what,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onClick = onBack) { Text("Back") }
        }
    }
}
