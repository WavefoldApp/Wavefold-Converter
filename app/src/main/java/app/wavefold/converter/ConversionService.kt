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
import kotlinx.coroutines.*

/** Explicitly user-initiated local encoding, allowed to continue with the UI closed. */
class ConversionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var lastNotice = 0L
    private var cancelRequested = false
    private val notifications get() = getSystemService(NotificationManager::class.java)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.queue_title), NotificationManager.IMPORTANCE_LOW))
    }

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == CANCEL) {
            cancelRequested = true
            job?.cancel()
            if (job != null) return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY
        val request = ConversionSession.pending
        if (request == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ConversionSession.pending = null
        try {
            val initial = notification()
            if (Build.VERSION.SDK_INT >= 35)
                startForeground(NOTICE, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING)
            else if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTICE, initial, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(NOTICE, initial)
        } catch (_: Exception) {
            releaseTree(request)
            ConversionSession.update { it.copy(running = false, error = getString(R.string.failed)) }
            stopSelf()
            return START_NOT_STICKY
        }

        job = scope.launch(start = CoroutineStart.LAZY) {
            var lock: PowerManager.WakeLock? = null
            try {
                if (cancelRequested || ConversionSession.cancelPending) throw CancellationException()
                lock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WavefoldConverter:encoding")
                lock.setReferenceCounted(false)
                lock.acquire(6L * 60 * 60 * 1000)
                LocalAudioConverter.convert(this@ConversionService, request.tracks, request.format, request.tree,
                    onProgress = { p -> withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update { it.copy(current = p) }
                        refreshNotice()
                    } },
                    onResult = { r -> withContext(Dispatchers.Main.immediate) {
                        ConversionSession.update { it.copy(results = it.results + (r.song.localUri to r)) }
                        refreshNotice(true)
                    } })
            } catch (_: CancellationException) {
                ConversionSession.update { it.copy(cancelled = true) }
            } catch (_: Exception) {
                ConversionSession.update { it.copy(error = getString(R.string.failed), cancelled = true) }
            } finally {
                if (lock?.isHeld == true) lock.release()
                releaseTree(request)
                ConversionSession.cancel = null
                ConversionSession.cancelPending = false
                ConversionSession.update { it.copy(running = false, current = null) }
                stopForeground(STOP_FOREGROUND_REMOVE)
                showCompletion()
                stopSelf()
            }
        }
        ConversionSession.cancel = { job?.cancel() }
        job?.start()
        return START_NOT_STICKY
    }

    private fun releaseTree(request: BatchRequest) {
        if (request.releaseTree) runCatching {
            contentResolver.releasePersistableUriPermission(request.tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    private fun notification(): Notification {
        val s = ConversionSession.state.value
        val completed = s.results.size
        val p = s.current?.takeUnless { s.results.containsKey(it.song.localUri) }?.fraction ?: 0f
        val total = s.tracks.size.coerceAtLeast(1)
        val progress = (((completed + p.coerceIn(0f, 0.99f)) / total.toFloat()) * 100).toInt().coerceIn(0,100)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 1, Intent(this, ConversionService::class.java).setAction(CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.converting))
            .setContentText(s.current?.song?.title ?: getString(R.string.queue_title))
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100, progress, false)
            .addAction(Notification.Action.Builder(null, getString(R.string.cancel), cancel).build())
            .build()
    }

    @SuppressLint("MissingPermission")
    private fun refreshNotice(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (force || now - lastNotice >= 800) {
            lastNotice = now
            if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                runCatching { notifications.notify(NOTICE, notification()) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun showCompletion() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val s = ConversionSession.state.value
        val saved = s.results.values.count { it.state == LocalAudioConverter.State.SAVED }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val title = when {
            s.cancelled -> getString(R.string.queue_stopped)
            s.error != null -> getString(R.string.failed)
            else -> getString(R.string.queue_converted)
        }
        val completed = Notification.Builder(this, CHANNEL)
            .setContentTitle(title)
            .setContentText(getString(R.string.wavefold_convert_result, saved, s.results.size))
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
        const val CANCEL = "app.wavefold.converter.CANCEL"
        private const val CHANNEL = "conversion"
        private const val NOTICE = 100
    }
}
