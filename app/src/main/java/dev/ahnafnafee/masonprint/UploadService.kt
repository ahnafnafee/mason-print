package dev.ahnafnafee.masonprint

import android.app.Notification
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
import dev.ahnafnafee.masonprint.core.AppGraph
import dev.ahnafnafee.masonprint.core.AppState
import dev.ahnafnafee.masonprint.core.MpLog
import dev.ahnafnafee.masonprint.core.Session
import dev.ahnafnafee.masonprint.core.UploadPhase
import dev.ahnafnafee.masonprint.data.model.humanBytes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keeps the process awake while [Session] uploads, so Android does not freeze the transfer when the
 * user switches apps. It owns no work: without it, the upload simply continues in process.
 */
class UploadService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null
    private var latestStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = AppGraph.of(this).session
        latestStart = startId
        if (intent?.action == ACTION_CANCEL) session.cancelUpload()
        if (watcher?.isActive == true) return START_NOT_STICKY
        // Even if the upload has already ended: the watcher then stops the service at once.
        if (enterForeground(session)) watch(session) else stopSelf(startId)
        return START_NOT_STICKY
    }

    /** Android 15 and later: the daily allowance for this kind of service has run out. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        MpLog.warn("upload", "background time ran out; the upload continues without the service")
        watcher?.cancel()
        leave()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun enterForeground(session: Session): Boolean = try {
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            build(progressOf(session.state.value, session.uploadFraction.value, session.uploadBytes.value)),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        true
    } catch (e: RuntimeException) {
        // SecurityException, or ForegroundServiceStartNotAllowedException, which needs API 31 to name.
        MpLog.warn("upload", "the upload service was not allowed to run", e)
        false
    }

    private fun watch(session: Session) {
        watcher = scope.launch {
            val updates = launch {
                val manager = getSystemService(NotificationManager::class.java)
                combine(session.state, session.uploadFraction, session.uploadBytes) { state, fraction, bytes ->
                    progressOf(state, fraction, bytes)
                }
                    .distinctUntilChanged()
                    .conflate()
                    .collect {
                        manager.notify(NOTIFICATION_ID, build(it))
                        delay(UPDATE_MS)
                    }
            }
            session.state.first { it.upload == null }
            updates.cancel()
            leave()
        }
    }

    private fun leave() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // With the id, a start that is already on its way keeps the service alive.
        stopSelf(latestStart)
    }

    private data class Progress(
        val index: Int,
        val total: Int,
        val phase: UploadPhase,
        val percent: Int?,
        val bytes: Long?,
        val cancelling: Boolean,
    )

    private fun progressOf(state: AppState, fraction: Float, bytes: Long): Progress {
        val sending = state.uploadPhase == UploadPhase.Sending
        return Progress(
            index = state.uploadIndex,
            total = state.uploadFiles.size,
            phase = state.uploadPhase,
            percent = if (sending && fraction >= 0f) (fraction.coerceAtMost(1f) * 100).toInt() else null,
            bytes = bytes.takeIf { sending && fraction < 0f && it > 0L },
            cancelling = state.uploadCancelling,
        )
    }

    /** Counts only, never file names: the lock screen can show this to anyone. */
    private fun build(progress: Progress): Notification {
        val finishing = progress.phase == UploadPhase.Finishing
        val title = if (progress.total > 1 && progress.index > 0) {
            getString(R.string.upload_title_batch, progress.index, progress.total)
        } else {
            getString(R.string.upload_title)
        }
        val text = when {
            progress.cancelling -> getString(R.string.upload_cancelling)
            finishing -> getString(R.string.upload_finishing)
            progress.percent != null -> getString(R.string.upload_percent, progress.percent)
            progress.bytes != null -> getString(R.string.upload_bytes, humanBytes(progress.bytes))
            else -> getString(R.string.upload_opening)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_upload)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, progress.percent ?: 0, progress.percent == null)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
        if (!progress.cancelling) {
            val cancel = PendingIntent.getService(
                this,
                0,
                Intent(this, UploadService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, getString(if (finishing) R.string.upload_stop_waiting else R.string.upload_cancel), cancel)
        }
        return builder.build()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.upload_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        channel.description = getString(R.string.upload_channel_description)
        channel.setShowBadge(false)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL_ID = "uploads"
        private const val NOTIFICATION_ID = 4101
        private const val UPDATE_MS = 1_000L
        private const val ACTION_CANCEL = "dev.ahnafnafee.masonprint.action.CANCEL_UPLOAD"

        /** Never throws. If Android refuses, the upload goes on without the service. */
        fun start(context: Context) {
            try {
                // Not startForegroundService: that crashes the app if the service is slow to come up.
                context.startService(Intent(context, UploadService::class.java))
            } catch (e: RuntimeException) {
                MpLog.warn("upload", "the upload service could not start", e)
            }
        }
    }
}
