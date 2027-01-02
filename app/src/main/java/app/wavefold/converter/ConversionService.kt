package app.wavefold.converter

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.text.NumberFormat
import kotlinx.coroutines.*

/** Explicitly user-initiated local encoding, allowed to continue with the UI closed. */
class ConversionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var lastNotice = 0L
    private var lastFrame: NoticeFrame? = null
    private var pendingNotice: Job? = null
    private val progressCache = BatchProgress.Companion.Cache()

    private data class NoticeFrame(
        val processed: Int, val total: Int, val percent: Int,
        val activeUri: String?, val activeTitle: String?, val activePercent: Int, val checking: Boolean, val checkedFiles: Int,
        val pauseRequested: Boolean, val paused: Boolean,
        val validating: Boolean, val validated: Int, val validationTotal: Int, val conflict:Boolean,
    ) {
        companion object {
            fun from(snapshot: QueueSnapshot, cache: BatchProgress.Companion.Cache): NoticeFrame {
                val p = cache.from(snapshot)
                return NoticeFrame(p.processed, p.total, p.percent,
                    p.active?.localUri, p.active?.title, p.activePercent, snapshot.current?.checking == true, snapshot.current?.checkedFiles ?: 0, snapshot.pauseRequested, snapshot.paused, snapshot.validating, snapshot.validated, snapshot.validationTotal,snapshot.conflict!=null)
            }
        }
    }
    private var cancelRequested = false
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.queue_title), NotificationManager.IMPORTANCE_LOW))
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == PAUSE || intent?.action == RESUME) {
            if (ConversionSession.state.value.running) {
                ConversionSession.requestPause(intent.action == PAUSE)
                refreshNotice(true)
            } else stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == CANCEL) {
            cancelRequested = true
            job?.cancel()
            if (job != null) return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY
        if (intent?.action != CANCEL) cancelRequested = false
        val request = ConversionSession.pending
        if (request == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ConversionSession.pending = null
        try {
            val frame = NoticeFrame.from(ConversionSession.state.value, progressCache)
            val initial = notification(frame)
            if (Build.VERSION.SDK_INT >= 35)
                startForeground(NOTICE, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            else if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTICE, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTICE, initial)
            lastFrame = frame
            lastNotice = SystemClock.elapsedRealtime()
        } catch (_: Exception) {
            releaseTree(request)
            ConversionSession.update { it.batchFailure(getString(R.string.failed)).copy(running = false, pauseRequested = false, paused = false, validating = false) }
            stopSelf()
            return START_NOT_STICKY
        }

        job = scope.launch(start = CoroutineStart.LAZY) {
            var lock: PowerManager.WakeLock? = null
            try {
                if (cancelRequested || ConversionSession.cancelPending) throw CancellationException()
                val wakeLock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WavefoldConverter:encoding")
                lock = wakeLock
                wakeLock.setReferenceCounted(false)
                wakeLock.acquire(6L * 60 * 60 * 1000)
                LocalAudioConverter.convert(this@ConversionService, request.tracks, request.format, request.tree,
                    onProgress = { p -> withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update { BatchProgress.record(it,p) }
                        refreshNotice()
                    } },
                    onResult = { r -> withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update {
                            BatchProgress.retire(it.copy(results = it.results + (r.song.localUri to r)),r.song)
                        }
                        refreshNotice(force=!ConversionSession.state.value.validating)
                    } },
                    onDeferred = { track -> withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update { BatchProgress.retire(it,track) }
                    } },
                    onValidated = { index, track -> withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update { BatchProgress.retire(it.copy(validated = index + 1),track) }
                        refreshNotice()
                    } },
                    onValidationFinished = { withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update { it.copy(validating = false, current = null, activeProgress = emptyMap()) }
                        refreshNotice(true)
                    } },
                    organizeLibrary = request.organizeLibrary,
                    shouldProcess = { track -> QueueMembership.contains(ConversionSession.state.value.tracks,track.localUri) },
                    cleanupVerifiedFlac = request.cleanupVerifiedFlac,
                    verifyDuplicates = request.verifyDuplicates,
                    resolveConflict = { conflict -> withContext(Dispatchers.Main.immediate) {
                        val choice=CompletableDeferred<ConflictChoice>()
                        ConversionSession.conflictDecision=choice
                        ConversionSession.update{it.copy(conflict=conflict)}
                        if(wakeLock.isHeld)wakeLock.release()
                        refreshNotice(true)
                        try { choice.await() }
                        finally {
                            ConversionSession.conflictDecision=null
                            ConversionSession.update{it.copy(conflict=null)}
                            if(!wakeLock.isHeld && currentCoroutineContext().isActive)wakeLock.acquire(6L*60*60*1000)
                            refreshNotice(true)
                        }
                    } },
                    beforeTrack = { withContext(Dispatchers.Main.immediate) {
                        awaitBatchResume(ConversionSession.state,
                            onPaused = {
                                if (wakeLock.isHeld) wakeLock.release()
                                ConversionSession.update { it.copy(paused = true) }
                                refreshNotice(true)
                            }, onResumed = {
                                if (!wakeLock.isHeld) wakeLock.acquire(6L * 60 * 60 * 1000)
                                ConversionSession.update { it.copy(paused = false) }
                                refreshNotice(true)
                            })
                    } })
            } catch (_: CancellationException) {
                // A lifecycle or platform interruption is not a user cancellation.
                ConversionSession.update { if(cancelRequested || ConversionSession.cancelPending) it.batchCancellation()
                    else it.batchFailure(getString(R.string.failed)) }
            } catch (e: Exception) {
                // Keep diagnostics actionable without logging file paths, tags or audio data.
                val state=ConversionSession.state.value
                android.util.Log.e("WavefoldConverter", "Batch failed: ${e.javaClass.simpleName}; validating=${state.validating}; validated=${state.validated}")
                ConversionSession.update { it.batchFailure(getString(R.string.failed)) }
            } finally {
                if (lock?.isHeld == true) lock.release()
                releaseTree(request)
                ConversionSession.cancel = null
                ConversionSession.pauseChanged = null
                ConversionSession.cancelPending = false
                ConversionSession.update { it.copy(running = false, current = null, activeProgress = emptyMap(), pauseRequested = false, paused = false, validating = false,conflict=null) }
                pendingNotice?.cancel()
                pendingNotice = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                showCompletion()
                stopSelf()
            }
        }
        ConversionSession.cancel = { cancelRequested=true; job?.cancel() }
        ConversionSession.pauseChanged = { refreshNotice(true) }
        job?.start()
        return START_NOT_STICKY
    }

    private fun releaseTree(request: BatchRequest) {
        if (request.releaseTree) runCatching {
            contentResolver.releasePersistableUriPermission(request.tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    private fun notification(frame: NoticeFrame): Notification {
        val number = NumberFormat.getIntegerInstance()
        val percent = NumberFormat.getPercentInstance()
        fun fmtPercent(value: Int) = percent.format(value / 100.0)
        val count = if (frame.validating) "${number.format(frame.validated)}/${number.format(frame.validationTotal)}" else "${number.format(frame.processed)}/${number.format(frame.total)}"
        val stateLabel = when {
            frame.conflict -> R.string.direct_conflict_title
            frame.paused -> R.string.queue_paused
            frame.pauseRequested -> R.string.queue_pausing
            frame.validating || frame.checking -> R.string.duplicate_checking
            else -> R.string.converting
        }
        val title = if (frame.validating) "${getString(stateLabel)} · $count" else "${getString(stateLabel)} · $count · ${fmtPercent(frame.percent)}"
        val activeText = frame.activeTitle?.let { if (frame.checking) "$it · ${number.format(frame.checkedFiles)}" else "$it · ${fmtPercent(frame.activePercent)}" }
            ?: getString(R.string.queue_title)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1, Intent(this, ConversionService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause = PendingIntent.getService(this, 2, Intent(this, ConversionService::class.java)
            .setAction(if (frame.pauseRequested) RESUME else PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(activeText)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, frame.percent, frame.validating || frame.checking)
            .addAction(Notification.Action.Builder(null,
                getString(if (frame.pauseRequested) R.string.queue_resume else R.string.queue_pause), pause).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.cancel), cancel).build())
            .build()
    }

    private fun refreshNotice(force: Boolean = false) {
        val snapshot = ConversionSession.state.value
        if (!snapshot.running) return
        val frame = NoticeFrame.from(snapshot, progressCache)
        if (frame == lastFrame && !force) return
        val now = SystemClock.elapsedRealtime()
        // A queue of already-converted files can complete hundreds of checks rapidly.
        // Coalesce their notification IPC; terminal conversion/paused updates stay immediate.
        val boundary = !frame.validating && (frame.processed != lastFrame?.processed || frame.activeUri != lastFrame?.activeUri)
        val remaining = NOTICE_INTERVAL - (now - lastNotice)
        if (force || boundary || remaining <= 0L) {
            pendingNotice?.cancel()
            pendingNotice = null
            publishNotice(frame, now)
        } else if (pendingNotice?.isActive != true) {
            // Coalesce high-frequency encoder callbacks, but always deliver the newest state at
            // the trailing edge (including if the progress callback stream pauses).
            pendingNotice = scope.launch {
                delay(remaining)
                pendingNotice = null
                refreshNotice()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun publishNotice(frame: NoticeFrame, now: Long) {
        lastFrame = frame
        lastNotice = now
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            runCatching { notifications.notify(NOTICE, notification(frame)) }
    }

    @SuppressLint("MissingPermission")
    private fun showCompletion() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val s = ConversionSession.state.value
        val progress = BatchProgress.from(s)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = when {
            s.error != null -> getString(R.string.failed)
            s.cancelled -> getString(R.string.queue_stopped)
            progress.saved == 0 -> getString(R.string.queue_not_converted)
            else -> getString(R.string.queue_converted)
        }
        val completed = Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(getString(R.string.wavefold_convert_result, progress.saved, progress.processed))
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentIntent(open).setOnlyAlertOnce(true).setAutoCancel(true)
            .build()
        runCatching { notifications.notify(NOTICE, completed) }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        job?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val PAUSE = "app.wavefold.converter.PAUSE"
        private const val RESUME = "app.wavefold.converter.RESUME"
        const val CANCEL = "app.wavefold.converter.CANCEL"
        private const val CHANNEL = "conversion"
        private const val NOTICE = 100
        private const val NOTICE_INTERVAL = 200L
    }
}
