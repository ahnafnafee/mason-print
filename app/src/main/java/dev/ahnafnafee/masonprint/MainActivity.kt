package dev.ahnafnafee.masonprint

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color.TRANSPARENT
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.core.view.WindowCompat
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import dev.ahnafnafee.masonprint.core.AppGraph
import dev.ahnafnafee.masonprint.core.MpLog
import dev.ahnafnafee.masonprint.core.Op
import dev.ahnafnafee.masonprint.core.Session
import dev.ahnafnafee.masonprint.core.deviceTokenFromQr
import dev.ahnafnafee.masonprint.core.isPlausibleDeviceToken
import dev.ahnafnafee.masonprint.core.refusalFor
import dev.ahnafnafee.masonprint.ui.AppRoot
import dev.ahnafnafee.masonprint.ui.Route
import dev.ahnafnafee.masonprint.ui.Router
import dev.ahnafnafee.masonprint.ui.theme.MasonPrintTheme
import dev.ahnafnafee.masonprint.ui.theme.ThemeChoice
import dev.ahnafnafee.masonprint.ui.theme.colorScheme
import dev.ahnafnafee.masonprint.ui.theme.isDark

/**
 * One Activity, because there is one thing to do.
 *
 * The stock app used three Activities and a fragment stack whose only real job was to move a
 * session cookie from the native login form into a WebView (docs/FINDINGS.md §8.2). Here the
 * session lives in [Session], which the Activity does not own, so rotation and backgrounding cannot
 * lose an in-flight upload — the failure the vendor's UI produced most often.
 */
class MainActivity : ComponentActivity() {

    private lateinit var graph: AppGraph
    private lateinit var session: Session
    private lateinit var intake: DocumentIntake

    private var pendingCode by mutableStateOf<String?>(null)

    /**
     * Android's own document picker, in multiple mode.
     *
     * Long-press the first file and tap the rest, then the picker returns the whole selection at
     * once. This is the one place the clone goes past the supplied prototype, which only ever sent
     * one document (§3.6): printing four handouts one picker-open at a time was the complaint the
     * redesign exists to fix, and the wire can carry it — [Session.uploadAll] sends them one
     * `POST …/printjobs` after another, because Pharos has no batch upload.
     *
     * The filter handed to the picker is the wildcard rather than a list of extensions, deliberately:
     * the client's extension list is a hint about what a deployment prints, not authority
     * (docs/CLONE-PLAN.md §5), so the picker offers everything and the server refuses what it will
     * not take.
     */
    private val picker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        intake.receive(uris, fromPicker = true)
    }

    /** The answer changes nothing here: the upload is already running. */
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        graph = AppGraph.of(this)
        session = graph.session
        intake = (application as MasonPrintApp).intake
        pendingCode = savedInstanceState?.getString("pendingPrinterCode")
        // Before the first frame, so the app never paints the wrong theme and corrects itself.
        ThemeChoice.restore(graph.prefs)
        // The platform theme's windowBackground is a fixed light colour, so a dark-themed app would
        // flash white for the frame before Compose draws. Paint it to match the resolved theme.
        val startupDark = ThemeChoice.mode.isDark(resources.configuration)
        window.setBackgroundDrawable(
            ColorDrawable(ThemeChoice.palette.colorScheme(startupDark).surface.toArgb()),
        )
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(TRANSPARENT, TRANSPARENT) { ThemeChoice.mode.isDark(it.configuration) },
            navigationBarStyle = SystemBarStyle.auto(TRANSPARENT, TRANSPARENT) { ThemeChoice.mode.isDark(it.configuration) },
        )
        val systemBars = WindowCompat.getInsetsController(window, window.decorView)

        setContent {
            // Android can reset the glyph colors when the system theme changes, even in app override mode.
            val dark = ThemeChoice.mode.isDark(LocalConfiguration.current)
            SideEffect {
                systemBars.isAppearanceLightStatusBars = !dark
                systemBars.isAppearanceLightNavigationBars = !dark
            }

            MasonPrintTheme(darkTheme = dark, palette = ThemeChoice.palette, highContrast = ThemeChoice.highContrast) {
                val state by session.state.collectAsState()
                val router = rememberSaveable(saver = Router.Saver) { Router(Route.Campus) }

                val kept by graph.pendingUploads.items.collectAsState()
                val waiting = kept.filterNot { it.handedOver }.map { it.id }
                val takesUploads = state.signedIn && refusalFor(Op.Upload, state.ops) == null
                // A refused hand-over changes none of these keys, so it is not repeated in a loop.
                LaunchedEffect(takesUploads, state.capabilities?.canUpload, waiting, intake.preparing, intake.submitting) {
                    if (takesUploads && waiting.isNotEmpty() && !intake.preparing && intake.submit()) {
                        router.reset(Route.Queue)
                        askForNotificationsOnce()
                    }
                }

                val takesCode = state.signedIn && refusalFor(Op.ResolveCode, state.ops) == null
                LaunchedEffect(takesCode, pendingCode) {
                    val token = pendingCode
                    if (takesCode && token != null) {
                        pendingCode = null
                        session.resolveDeviceToken(token)
                    }
                }
                // The printer screen explains this beside its code field; a link can fail on any other.
                LaunchedEffect(state.codeFailure) {
                    if (state.codeFailure != null && router.current != Route.Release) {
                        session.notify("That printer code could not be looked up. Choose the printer from the list.")
                    }
                }

                // One back stack for the whole app. The phase resets its root (AppRoot does that);
                // everything else — the certificate prompt, Print Center, Diagnostics, the flow
                // screens — is a push, so the system Back button walks them in the order the user
                // arrived.
                BackHandler(enabled = router.canGoBack) { router.pop() }

                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    AppRoot(
                        session = session,
                        state = state,
                        graph = graph,
                        router = router,
                        preparingDocuments = intake.preparing,
                        onPickDocument = { picker.launch(arrayOf("*/*")) },
                    )
                }
            }
        }

        // A task reopened from Recents gets its old intent again, which was already dealt with.
        val replayed = ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !replayed) handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // Android may have refused or ended the service while the app was in the background.
        if (session.state.value.upload != null) UploadService.start(applicationContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingPrinterCode", pendingCode)
        super.onSaveInstanceState(outState)
    }

    /** Keep incoming work until sign-in completes, including across activity recreation. */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val uris = sharedStreams(intent)
                if (uris.isEmpty()) session.notify("That share did not include a document this app can open.")
                else intake.receive(uris, fromPicker = false)
            }

            Intent.ACTION_VIEW -> {
                val url = intent.data?.toString() ?: return
                if (!url.contains("code=", ignoreCase = true)) return
                val code = deviceTokenFromQr(url) ?: return
                if (isPlausibleDeviceToken(code)) pendingCode = code
            }
        }
    }

    /**
     * What another app actually handed over, as document addresses.
     *
     * `ACTION_SEND` carries one `Uri` *or* a `ParcelFileDescriptor`, and `ACTION_SEND_MULTIPLE` an
     * array of either; Google Files and Gmail use URIs, some readers use descriptors. Only URIs are
     * kept. Anything that is not a `Uri` is named in the log rather than silently dropped, and the
     * read itself is guarded: `getParcelableExtra` with a type throws on a share that carried a
     * descriptor instead, and a foreign app's oddity is not a reason to crash the print queue.
     */
    private fun sharedStreams(intent: Intent): List<Uri> {
        val multiple = intent.action == Intent.ACTION_SEND_MULTIPLE
        val single: Uri? = runCatching {
            if (multiple) {
                null
            } else if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
        }.getOrNull()
        val many: List<Uri> = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<android.os.Parcelable>(Intent.EXTRA_STREAM)
            }?.filterIsInstance<Uri>()
        }.getOrNull().orEmpty()
        val clips = intent.clipData?.let { data ->
            (0 until data.itemCount).mapNotNull { data.getItemAt(it).uri }
        }.orEmpty()
        val uris = (listOfNotNull(single) + many + clips).distinct()
        if (uris.isEmpty() && intent.hasExtra(Intent.EXTRA_STREAM)) {
            MpLog.warn("share", "the shared extra carried no readable document (a raw stream, not a content URI)")
        }
        return uris
    }

    /** Asked at the first upload, when progress outside the app has just become useful. */
    private fun askForNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33 || session.state.value.upload == null) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val asked = getPreferences(MODE_PRIVATE)
        if (asked.getBoolean(KEY_ASKED_NOTIFICATIONS, false)) return
        asked.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, true).apply()
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private companion object {
        const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"

        /** `MasonDarkScheme.background` and `MasonLightScheme.background`, for the first frame only. */
    }
}
