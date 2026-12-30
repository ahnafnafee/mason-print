package dev.ahnafnafee.masonprint.core

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import dev.ahnafnafee.masonprint.BuildConfig
import dev.ahnafnafee.masonprint.MasonPrintApp
import dev.ahnafnafee.masonprint.data.net.PharosClient
import dev.ahnafnafee.masonprint.data.net.PharosTarget
import dev.ahnafnafee.masonprint.data.net.PersistentCookieJar
import dev.ahnafnafee.masonprint.data.prefs.AppPrefs
import dev.ahnafnafee.masonprint.data.prefs.PrefsTlsTrustStore
import dev.ahnafnafee.masonprint.data.net.HttpComponents
import dev.ahnafnafee.masonprint.data.net.HttpFactory
import dev.ahnafnafee.masonprint.data.store.SecureStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The whole dependency graph, built by hand.
 *
 * CLONE-PLAN §5 named Hilt. It was dropped deliberately: the object graph is six nodes deep, all
 * of them constructed once, and every reason to want a DI container here — scoped lifetimes,
 * multibindings, a test override of the transport — is answered by a `by lazy` block and a
 * constructor. The same reasoning dropped Retrofit: this API's contract is a set of transport
 * quirks (see `PharosClient`), and an annotation layer over it hides exactly the things that need
 * to be visible.
 */
class AppGraph(
    val app: Application,
    /** Replaceable so a test can run [Session] and the stores on virtual time. */
    val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    val prefs: AppPrefs by lazy { AppPrefs(app, ioDispatcher) }

    /** Cookies + credentials at rest. The stock app kept these in plaintext SharedPreferences. */
    val secrets: SecureStore by lazy {
        SecureStore(app, ioDispatcher).also { it.onRememberChanged = { cookieJar.persistLater() } }
    }

    /** Approved certificate fingerprints. Public so the TLS prompt and Diagnostics can write it. */
    val trusts: PrefsTlsTrustStore by lazy { PrefsTlsTrustStore(prefs) }

    val cookieJar: PersistentCookieJar by lazy {
        PersistentCookieJar(
            store = secrets,
            scope = CoroutineScope(SupervisorJob() + ioDispatcher),
            io = ioDispatcher,
            persistSessionCookies = { secrets.rememberMe },
        )
    }

    private val httpOnce: Lazy<HttpComponents> = lazy {
        HttpFactory.build(
            cookieJar = cookieJar,
            trusts = trusts,
            // Published from every response header, so the version is known before the first
            // authenticated call and can be shown in Diagnostics — the stock app only learned it
            // when a request failed.
            onApiVersion = { version -> if (version != null) prefs.lastApiVersion = version },
            logging = BuildConfig.DEBUG,
        )
    }
    val http: HttpComponents by httpOnce

    val api: PharosClient by lazy { PharosClient(http.api, http.upload) }

    /**
     * The offline snapshot of the queue + balance + settings, written after every successful
     * refresh and read back on cold boot. Cleared with the session in [forgetSession].
     */
    val snapshot: SnapshotCache by lazy { SnapshotCache(app) }

    /** Shared and picked documents not yet confirmed in the queue. Cleared in [forgetSession]. */
    val pendingUploads: PendingUploads by lazy { PendingUploads(app, ioDispatcher) }

    /** App-scoped work scope: uploads and refreshes outlive the screen that started them. */
    val scope: CoroutineScope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    val session: Session by lazy { Session(this) }

    private val _networkChanges = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Fires after the default network changes, for work that holds a connection open. */
    val networkChanges: SharedFlow<Unit> = _networkChanges.asSharedFlow()

    /** Slow first touches, begun off the main thread so the first frame does not wait on them. */
    fun start() {
        scope.launch(ioDispatcher) {
            runCatching { secrets.awaitEncryption() }
                .onFailure { MpLog.warn("app", "secure storage did not open", it) }
        }
        scope.launch(ioDispatcher) {
            runCatching { pendingUploads.restore() }
                .onFailure { MpLog.warn("app", "waiting documents could not be read", it) }
        }
        scope.launch(ioDispatcher) { watchNetwork() }
    }

    private fun watchNetwork() {
        try {
            app.getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkCallback)
        } catch (e: RuntimeException) {
            // SecurityException, or the per-app callback limit: requests still work, just recover slower.
            MpLog.warn("app", "network changes are not being watched", e)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null
        private var lost = false

        override fun onAvailable(network: Network) {
            val changed = last != null && (lost || last != network)
            last = network
            lost = false
            if (changed) onNetworkChanged()
        }

        override fun onLost(network: Network) {
            if (network != last) return
            lost = true
            onNetworkChanged()
        }
    }

    /** Idle sockets stay bound to the network they were opened on and would stall the next request. */
    private fun onNetworkChanged() {
        if (httpOnce.isInitialized()) {
            http.api.connectionPool.evictAll()
            http.upload.connectionPool.evictAll()
        }
        _networkChanges.tryEmit(Unit)
    }

    /**
     * Sign-out. Wipes the session, the credential, the cached queue and any waiting documents;
     * keeps the TLS approvals.
     */
    suspend fun forgetSession() {
        api.credentials = null
        target?.forgetSession()
        cookieJar.clearAll()
        withContext(ioDispatcher) { secrets.forgetCredentialOnly() }
        snapshot.clearAsync()
        pendingUploads.clear()
    }

    /** The server in use, or null until the user configures one. */
    @Volatile var target: PharosTarget? = null
        private set

    fun useTarget(target: PharosTarget) {
        this.target = target
        // Another server's printers must not count as fresh.
        if (prefs.host != target.savedAddress) prefs.cachedDevicesAt = 0L
        prefs.host = target.savedAddress
    }

    /** Rebuild everything that caches per-host state after the server changes. */
    fun resetForNewServer() {
        target = null
    }

    companion object {
        /** Reach the graph from anywhere that has a Context, without a DI framework. */
        fun of(context: Context): AppGraph = (context.applicationContext as MasonPrintApp).graph
    }
}
