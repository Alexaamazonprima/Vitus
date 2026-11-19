package dev.sphere360.app.processing

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dev.sphere360.app.App
import dev.sphere360.app.MainActivity
import dev.sphere360.app.R
import dev.sphere360.app.data.PanoInfo
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.export.Exporter
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.stitch.Stitcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Foreground service that stitches captured sessions one after another, so the user can leave the app
 * (or lock the phone) while the sphere is being built. Progress is shown in the notification shade;
 * a heads-up notification announces the finished photo and opens the in-app gallery.
 */
class ProcessingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pending = ArrayDeque<String>()
    private var running = false
    private var currentJob: Job? = null
    private var currentId: String? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_CANCEL || running) {
            startInForeground(progressNotification("Preparing…", 0, true))
        }
        when (intent?.action) {
            ACTION_CANCEL -> {
                pending.clear()
                currentJob?.cancel()
            }
            else -> {
                val id = intent?.getStringExtra(EXTRA_SESSION)
                if (id != null && id != currentId && id !in pending) {
                    pending.addLast(id)
                    ProcessingBus.update(ProcessingBus.Status(id, ProcessingBus.Phase.QUEUED, queued = pending.size))
                }
            }
        }
        if (!running) startNext()
        return START_NOT_STICKY
    }

    private fun startInForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        else 0
        ServiceCompat.startForeground(this, NOTIF_PROGRESS, n, type)
    }

    /** Main thread only. */
    private fun startNext() {
        val id = pending.removeFirstOrNull()
        if (id == null) {
            running = false
            currentId = null
            releaseWakeLock()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        running = true
        currentId = id
        acquireWakeLock()
        currentJob = scope.launch {
            try {
                process(id)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { startNext() }
            }
        }
    }

    private suspend fun process(sessionId: String) {
        val ctx = applicationContext
        val session = SessionStore.load(ctx, sessionId)
        if (session == null) {
            ProcessingBus.update(ProcessingBus.Status(sessionId, ProcessingBus.Phase.FAILED, error = "Session not found"))
            return
        }
        val settings = SettingsRepository.get(ctx).current
        SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_PROCESSING)
        val panoId = "pano_$sessionId"
        val outDir = PanoStore.dir(ctx, panoId)
        val stitcher = Stitcher(ctx) { f, stage ->
            ProcessingBus.update(
                ProcessingBus.Status(sessionId, ProcessingBus.Phase.RUNNING, f, stage, queued = pending.size)
            )
            val now = SystemClock.elapsedRealtime()
            if (now - lastNotify > 500 || f >= 1f) {
                lastNotify = now
                notify(NOTIF_PROGRESS, progressNotification(stage, (f * 100).toInt(), false))
            }
        }
        try {
            if (!App.openCvReady) throw IllegalStateException("OpenCV native library failed to load")
            val out = stitcher.stitch(session, outDir, settings.outputWidth, settings.jpegQuality)
            val info = PanoInfo(
                id = panoId, createdAt = session.createdAt, width = out.width, height = out.height,
                frames = session.frames.size, mode = session.mode, sessionId = sessionId,
                galleryUri = null, report = out.report,
            )
            PanoStore.save(ctx, info)
            SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_DONE, panoId = panoId)
            if (!settings.keepSourceFrames) SessionStore.delete(ctx, sessionId)

            if (settings.autoSaveToGallery || settings.autoGooglePhotos) {
                runCatching { Exporter.saveToGallery(ctx, info, settings.saveFolder) }
                    .onFailure { Log.e(TAG, "auto-save failed", it) }
            }
            ProcessingBus.update(ProcessingBus.Status(sessionId, ProcessingBus.Phase.DONE, 1f, "Done", panoId = panoId))
            ProcessingBus.emitFinished(panoId)
            notifyDone(panoId, settings.autoGooglePhotos)
        } catch (e: CancellationException) {
            SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_CAPTURED)
            PanoStore.delete(ctx, panoId)
            ProcessingBus.update(ProcessingBus.Status(sessionId, ProcessingBus.Phase.CANCELLED))
        } catch (t: Throwable) {
            Log.e(TAG, "stitching failed", t)
            val msg = if (t is OutOfMemoryError) "Out of memory – choose a smaller output size in Settings" else (t.message ?: t.javaClass.simpleName)
            SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_FAILED, error = msg)
            PanoStore.delete(ctx, panoId)
            ProcessingBus.update(ProcessingBus.Status(sessionId, ProcessingBus.Phase.FAILED, error = msg))
            notifyFailed(msg)
        }
    }

    // ------------------------------------------------------------------ notifications

    private fun contentIntent(panoId: String?): PendingIntent {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_GALLERY, true)
            if (panoId != null) putExtra(MainActivity.EXTRA_HIGHLIGHT, panoId)
        }
        return PendingIntent.getActivity(this, panoId?.hashCode() ?: 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun progressNotification(stage: String, pct: Int, indeterminate: Boolean): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, ProcessingService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val queued = pending.size
        return NotificationCompat.Builder(this, App.CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_sphere)
            .setContentTitle("Stitching 360° photo" + if (queued > 0) " (+$queued queued)" else "")
            .setContentText("$stage · $pct %")
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentIntent(null))
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun notifyDone(panoId: String, offerGooglePhotos: Boolean) {
        val appVisible = ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        val thumb = runCatching {
            BitmapFactory.decodeFile(PanoStore.thumbFile(this, panoId).path)
        }.getOrNull()
        val flavor = SettingsRepository.get(this).current.flavorText
        val b = NotificationCompat.Builder(this, App.CH_DONE)
            .setSmallIcon(R.drawable.ic_stat_sphere)
            .setContentTitle(if (flavor) Flavor.DONE_TITLE else "Your 360° photo is ready")
            .setContentText(if (flavor) Flavor.DONE_TEXT + " Tap to open the gallery." else "Tap to open it in the gallery")
            .setAutoCancel(true)
            .setPriority(if (appVisible) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setContentIntent(contentIntent(panoId))
        if (thumb != null) {
            b.setLargeIcon(thumb)
            b.setStyle(NotificationCompat.BigPictureStyle().bigPicture(thumb).bigLargeIcon(null as android.graphics.Bitmap?))
        }
        if (offerGooglePhotos) {
            val i = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_UPLOAD_PHOTOS, panoId)
            }
            val pi = PendingIntent.getActivity(this, panoId.hashCode() + 1, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(0, "Upload to Google Photos", pi)
        }
        notify(panoId.hashCode(), b.build())
    }

    private fun notifyFailed(msg: String) {
        val b = NotificationCompat.Builder(this, App.CH_DONE)
            .setSmallIcon(R.drawable.ic_stat_sphere)
            .setContentTitle("Stitching failed")
            .setContentText(msg)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (SettingsRepository.get(this).current.flavorText) "${Flavor.FAILED_TEXT}\n$msg" else msg
                )
            )
            .setAutoCancel(true)
            .setContentIntent(contentIntent(null))
        notify(NOTIF_FAILED, b.build())
    }

    private fun notify(id: Int, n: Notification) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        runCatching { NotificationManagerCompat.from(this).notify(id, n) }
    }

    // ------------------------------------------------------------------ misc

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)!!
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Sphere360:stitch").apply {
            setReferenceCounted(false)
            acquire(45 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 limit for media-processing services (6 h / day) – never expected to hit, but stop cleanly.
        currentJob?.cancel()
        pending.clear()
        releaseWakeLock()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ProcessingService"
        const val EXTRA_SESSION = "session"
        const val ACTION_CANCEL = "dev.sphere360.app.CANCEL"
        private const val NOTIF_PROGRESS = 1001
        private const val NOTIF_FAILED = 1002

        fun enqueue(ctx: Context, sessionId: String) {
            val i = Intent(ctx, ProcessingService::class.java).putExtra(EXTRA_SESSION, sessionId)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun cancel(ctx: Context) {
            val i = Intent(ctx, ProcessingService::class.java).setAction(ACTION_CANCEL)
            ctx.startService(i)
        }
    }
}
