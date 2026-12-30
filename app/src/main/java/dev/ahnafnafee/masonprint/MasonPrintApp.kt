package dev.ahnafnafee.masonprint

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ahnafnafee.masonprint.core.AppGraph
import dev.ahnafnafee.masonprint.core.MpLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Process entry point. Its only job is to own [AppGraph], so the dependency graph and the session
 * outlive every Activity.
 */
class MasonPrintApp : Application() {

    lateinit var graph: AppGraph
        private set

    val intake: DocumentIntake by lazy { DocumentIntake(graph) }

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.start()
        // Watched here rather than started by a screen, so a retry is covered as well as a new pick.
        graph.scope.launch(Dispatchers.Main) {
            graph.session.state.map { it.upload != null }.distinctUntilChanged().collect { uploading ->
                if (uploading) UploadService.start(this@MasonPrintApp)
            }
        }
        // Deliberately not StrictMode or a crash handler: the useful failure information for this
        // app is which request happened in which order, and MpLog already carries that.
        MpLog.info("app", "Mason Print ${BuildConfig.VERSION_NAME} starting (debug=${BuildConfig.DEBUG})")
    }
}

/**
 * Takes picked and shared documents in and hands them to the session once.
 *
 * App-scoped, so a rotation can neither interrupt a copy nor submit the same documents twice. Call
 * it on the main thread.
 */
class DocumentIntake(private val graph: AppGraph) {

    private var receiving by mutableIntStateOf(0)

    /** Documents are still being copied or opened. */
    val preparing: Boolean get() = receiving > 0

    /** The session has the documents, but the disk does not say so yet. */
    var submitting by mutableStateOf(false)
        private set

    /** Keep [uris] at once, while the access another app granted is certainly valid. */
    fun receive(uris: List<Uri>, fromPicker: Boolean) {
        if (uris.isEmpty()) return
        receiving += 1
        graph.scope.launch(graph.mainDispatcher) {
            try {
                val failed = graph.pendingUploads.add(uris, fromPicker).failed
                if (failed.isNotEmpty()) graph.session.notify(notKept(failed))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MpLog.warn("share", "documents could not be kept (${e.javaClass.simpleName})")
                graph.session.notify("Those documents could not be opened. Try adding them again.")
            } finally {
                receiving -= 1
            }
        }
    }

    /** Send every waiting document. False when the session took none; they then stay waiting. */
    fun submit(): Boolean {
        if (submitting) return false
        val sources = graph.pendingUploads.sources()
        if (sources.isEmpty() || !graph.session.uploadAll(sources)) return false
        submitting = true
        graph.scope.launch(graph.mainDispatcher) {
            try {
                graph.pendingUploads.markHandedOver(sources.mapNotNull { it.pendingId })
            } finally {
                submitting = false
            }
        }
        return true
    }

    private fun notKept(names: List<String>): String =
        if (names.size == 1) "\"${names.single()}\" could not be opened, or is too large to keep. Try adding it again."
        else "${names.size} documents could not be opened, or are too large to keep. Try adding them again."
}
