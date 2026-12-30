package dev.ahnafnafee.masonprint.ui

import android.annotation.SuppressLint
import android.content.Context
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
import android.widget.Toast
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
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.ahnafnafee.masonprint.core.MpLog
import dev.ahnafnafee.masonprint.data.net.TofuTrustManager.Companion.fingerprint
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The escape hatch: the server-hosted Print Center SPA, in a WebView, with the app's own cookies
 * handed over — which is precisely what the stock app *was*, kept here as a fallback rather than
 * as the product.
 *
 * Four deliberate differences from the vendor's WebView:
 *
 * 1. **The certificate decision is made once, for the API, by [dev.ahnafnafee.masonprint.data.net.TofuTrustManager].**
 *    The stock app had two trust stores — Mono's `btls` for `/PharosAPI` and Android's system store
 *    for the WebView — and approved everything in both (docs/FINDINGS.md §10 S1/S2). Here
 *    [isTrusted] answers from the app's own approvals, for one exact host and fingerprint, and every
 *    other certificate error stops the load.
 * 2. **Cookies are copied from the app's jar**, so signing in natively signs in the SPA. The vendor
 *    did this too (`GetAuthWebUrl`) — the reason it works is that Pharos authenticates by cookie,
 *    not by anything the WebView has to negotiate.
 * 3. **`NoHeaderMode=1` and the cache-buster are preserved** (see [dev.ahnafnafee.masonprint.core.Session.printCenterUrl]),
 *    so the page renders inside this app the way it renders inside the vendor's.
 * 4. **A sign-in finished here signs in the app**: [onWebSession] gets each finished page's address
 *    and cookies, and the session decides whether they belong to its server.
 *
 * This is also the answer to the one thing a native client cannot promise: if GMU ever turns on
 * MFA at `login.gmu.edu` (risk R1), CAS completes here and the native screens stay usable for
 * everything that does not need the IdP.
 */
@OptIn(ExperimentalMaterial3Api::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun PrintCenterWebView(
    url: String,
    cookies: List<String>,
    onBack: () -> Unit,
    title: String = "Print Center",
    isTrusted: (host: String, fingerprint: String) -> Boolean = { _, _ -> false },
    onWebSession: ((pageUrl: String, cookieHeader: String) -> Unit)? = null,
) {
    var progress by remember { mutableStateOf(0) }
    var pageError by remember { mutableStateOf<String?>(null) }
    var webView by remember { mutableStateOf<WebView?>(null) }
    // The WebView outlives any one composition, so its callbacks read these.
    val trusted by rememberUpdatedState(isTrusted)
    val webSession by rememberUpdatedState(onWebSession)

    var fileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    // The page waits for exactly one answer, and null is how it hears "cancelled".
    fun answerFiles(uris: List<Uri>) {
        fileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        fileCallback = null
    }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        answerFiles(listOfNotNull(uri))
    }
    val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        answerFiles(uris)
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
                    factory = { context ->
                        WebView(context).apply {
                            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            settings.allowFileAccess = false
                            // A page that takes a university password loads nothing over plain HTTP.
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            // WebView remembers an earlier "proceed", which would outlive a revoked approval.
                            clearSslPreferences()

                            // Hand the native session over before the first request goes out.
                            val cm = CookieManager.getInstance()
                            cm.setAcceptCookie(true)

                            webViewClient = object : WebViewClient() {
                                /** Host of the page itself, so a blocked image does not replace the page. */
                                private var pageHost = hostOf(url)

                                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                                    pageHost = hostOf(url)
                                    pageError = null
                                }

                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                    val scheme = request.url.scheme?.lowercase()
                                    if (scheme == "https" || scheme == "http") {
                                        if (request.isForMainFrame) pageHost = hostOf(request.url.toString())
                                        return false
                                    }
                                    // An embedded frame may not open other apps without a tap.
                                    if (request.isForMainFrame || request.hasGesture()) openOutside(view.context, request.url)
                                    return true
                                }

                                @SuppressLint("WebViewClientOnReceivedSslError")
                                override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                                    val host = hostOf(error.url)
                                    val fingerprint = error.certificate?.x509()?.fingerprint()
                                    // The app's own client refuses a certificate made for another address, approved or not.
                                    if (host != null && fingerprint != null &&
                                        !error.hasError(SslError.SSL_IDMISMATCH) && trusted(host, fingerprint)) {
                                        handler.proceed()
                                        return
                                    }
                                    handler.cancel()
                                    MpLog.warn("web", "certificate refused for $host")
                                    if (host == pageHost) {
                                        pageError = "The certificate for ${host ?: "this page"} is not one you have approved."
                                    }
                                }

                                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                    if (request.isForMainFrame) pageError = "The page returned an error (${response.statusCode})."
                                }

                                override fun onPageFinished(view: WebView, finishedUrl: String) {
                                    MpLog.info("web", "Print Center page loaded")
                                    val adopt = webSession ?: return
                                    cm.getCookie(finishedUrl)?.takeIf { it.isNotBlank() }?.let { adopt(finishedUrl, it) }
                                }

                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) {
                                        MpLog.error("web", "Print Center failed: ${error.description}")
                                        // A refused certificate has already said something more useful.
                                        if (pageError == null) pageError = "Check your connection and try loading the page again."
                                    }
                                }
                            }
                            webChromeClient = object : WebChromeClient() {
                                override fun onProgressChanged(view: WebView, newProgress: Int) {
                                    progress = newProgress
                                }

                                override fun onShowFileChooser(
                                    view: WebView,
                                    callback: ValueCallback<Array<Uri>>,
                                    params: WebChromeClient.FileChooserParams,
                                ): Boolean {
                                    answerFiles(emptyList())
                                    fileCallback = callback
                                    val many = params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
                                    try {
                                        // Any type, as in the app's own picker: the server decides what it prints.
                                        (if (many) pickMany else pickOne).launch(arrayOf("*/*"))
                                    } catch (e: RuntimeException) {
                                        MpLog.warn("web", "no file picker", e)
                                        answerFiles(emptyList())
                                    }
                                    return true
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
                        answerFiles(emptyList())
                        webView = null
                        wv.stopLoading()
                        wv.destroy()
                    },
                )
                pageError?.let { error ->
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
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

/** Parsed the way the app's own client does, so both compare the same host with an approval. */
private fun hostOf(address: String?): String? = address?.toHttpUrlOrNull()?.host

/** The certificate itself. `getX509Certificate()` arrived in API 29; before that only the saved state has it. */
private fun SslCertificate.x509(): X509Certificate? =
    if (Build.VERSION.SDK_INT >= 29) x509Certificate
    else runCatching {
        SslCertificate.saveState(this)?.getByteArray("x509-certificate")?.let { der ->
            CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as? X509Certificate
        }
    }.getOrNull()

/** Addresses that point inside this app or phone and are never handed to another app. */
private val LocalSchemes = setOf("javascript", "data", "file", "content", "about", "blob", "filesystem", "android-app")

/**
 * Give a mail, phone or sign-in-app link to the app that owns it. Only the address and package of an
 * `intent:` link are kept: its component, flags and extras could reach screens never meant for the web.
 */
private fun openOutside(context: Context, link: Uri) {
    val opened = runCatching {
        val asked = if (link.scheme.equals("intent", ignoreCase = true)) {
            Intent.parseUri(link.toString(), Intent.URI_INTENT_SCHEME)
        } else Intent(Intent.ACTION_VIEW, link)
        val address = asked.data
        val scheme = address?.scheme?.lowercase()
        if (scheme == null || scheme == "intent" || scheme in LocalSchemes) return
        context.startActivity(
            Intent(Intent.ACTION_VIEW, address)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .setPackage(asked.`package`),
        )
    }
    if (opened.isFailure) {
        MpLog.warn("web", "no app opened a ${link.scheme} link")
        Toast.makeText(context, "No app on this phone can open that link.", Toast.LENGTH_LONG).show()
    }
}
