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
import dev.sphere360.app.App
import dev.sphere360.app.MainActivity
import dev.sphere360.app.R
import dev.sphere360.app.data.PanoInfo
import dev.sphere360.app.data.PanoStore
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.data.SettingsRepository
import dev.sphere360.app.diag.Diagnostics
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the stitcher needs, passed in the Intent (the ":stitch" process must not rely on cached settings). */
data class StitchJob(
    val sessionId: String,
    val outputWidth: Int,
    val jpegQuality: Int,
    val keepSourceFrames: Boolean,
    val autoSaveToGallery: Boolean,
    val autoGooglePhotos: Boolean,
    val saveFolder: String,
    val flavor: Boolean,
    /** Safe mode: smaller output and fewer threads, offered after a crash. */
    val safe: Boolean,
) {
    fun toIntent(i: Intent): Intent = i.putExtra("session", sessionId).putExtra("width", outputWidth)
        .putExtra("quality", jpegQuality).putExtra("keep", keepSourceFrames).putExtra("autoSave", autoSaveToGallery)
        .putExtra("autoPhotos", autoGooglePhotos).putExtra("folder", saveFolder).putExtra("flavor", flavor)
        .putExtra("safe", safe)

    companion object {
        fun fromIntent(i: Intent): StitchJob? {
            val id = i.getStringExtra("session") ?: return null
            return StitchJob(
                id, i.getIntExtra("width", 8192), i.getIntExtra("quality", 95), i.getBooleanExtra("keep", false),
                i.getBooleanExtra("autoSave", false), i.getBooleanExtra("autoPhotos", false),
                i.getStringExtra("folder") ?: "DCIM/Sphere360", i.getBooleanExtra("flavor", true), i.getBooleanExtra("safe", false)
            )
        }
    }
}

/**
 * Foreground service in its own process (":stitch") that stitches captured sessions one after another,
 * so the user can leave the app or lock the phone. If the stitcher ever crashes or runs out of memory,
 * only this process dies; the app keeps running and shows what happened.
 */
class ProcessingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val pending = ArrayDeque<StitchJob>()
    private var running = false
    private var currentJob: Job? = null
    private var current: StitchJob? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var heartbeat: Job? = null
    @Volatile private var lastStatus: ProcessingBus.Status? = null
    @Volatile private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cancel = intent?.action == ACTION_CANCEL
        if (!cancel || running) startInForeground(progressNotification("Preparing…", 0, true))
        if (cancel) {
            pending.clear()
            currentJob?.cancel()
        } else {
            val job = intent?.let { StitchJob.fromIntent(it) }
            if (job != null && job.sessionId != current?.sessionId && pending.none { it.sessionId == job.sessionId }) {
                pending.addLast(job)
                publish(ProcessingBus.Status(job.sessionId, ProcessingBus.Phase.QUEUED, stage = "Waiting…", queued = pending.size))
            }
        }
        if (heartbeat == null) {
            heartbeat = scope.launch {
                while (isActive) {
                    lastStatus?.let { StatusChannel.publish(applicationContext, it) }
                    delay(2000)
                }
            }
        }
        if (!running) startNext()
        return START_NOT_STICKY
    }

    private fun publish(s: ProcessingBus.Status) {
        lastStatus = s
        StatusChannel.publish(applicationContext, s)
    }

    private fun startInForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        runCatching { ServiceCompat.startForeground(this, NOTIF_PROGRESS, n, type) }
            .onFailure { Diagnostics.log(applicationContext, "startForeground failed: $it") }
    }

    /** Main thread only. */
    private fun startNext() {
        val job = pending.removeFirstOrNull()
        if (job == null) {
            running = false
            current = null
            releaseWakeLock()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            // let the last status reach the UI, then end the process cleanly
            scope.launch {
                lastStatus?.let { StatusChannel.publish(applicationContext, it) }
                delay(500)
                withContext(Dispatchers.Main) { if (!running) stopSelf() }
            }
            return
        }
        running = true
        current = job
        acquireWakeLock()
        currentJob = scope.launch {
            try {
                process(job)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) { startNext() }
            }
        }
    }

    private suspend fun process(job: StitchJob) {
        val ctx = applicationContext
        val sessionId = job.sessionId
        val session = SessionStore.load(ctx, sessionId)
        if (session == null) {
            publish(ProcessingBus.Status(sessionId, ProcessingBus.Phase.FAILED, error = "Session not found"))
            return
        }
        SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_PROCESSING)
        val panoId = "pano_$sessionId"
        val outDir = PanoStore.dir(ctx, panoId)
        Diagnostics.log(ctx, "start $sessionId frames=${session.frames.size} width=${job.outputWidth} safe=${job.safe}")
        val stitcher = Stitcher(ctx, safeMode = job.safe) { f, stage ->
            val now = SystemClock.elapsedRealtime()
            if (now - lastNotify > 400 || f >= 1f) {
                lastNotify = now
                publish(ProcessingBus.Status(sessionId, ProcessingBus.Phase.RUNNING, f, stage, queued = pending.size))
                notify(NOTIF_PROGRESS, progressNotification(stage, (f * 100).toInt(), false))
            }
        }
        try {
            if (!App.openCvReady) throw IllegalStateException("OpenCV native library failed to load")
            val width = if (job.safe) minOf(job.outputWidth, 6144) else job.outputWidth
            val out = stitcher.stitch(session, outDir, width, job.jpegQuality)
            val info = PanoInfo(
                id = panoId, createdAt = session.createdAt, width = out.width, height = out.height,
                frames = session.frames.size, mode = session.mode, sessionId = sessionId,
                galleryUri = null, report = out.report,
            )
            PanoStore.save(ctx, info)
            SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_DONE, panoId = panoId)
            if (!job.keepSourceFrames) SessionStore.delete(ctx, sessionId)

            if (job.autoSaveToGallery || job.autoGooglePhotos) {
                runCatching { Exporter.saveToGallery(ctx, info, job.saveFolder) }
                    .onFailure { Log.e(TAG, "auto-save failed", it) }
            }
            Diagnostics.log(ctx, "done $sessionId ${out.width}x${out.height}")
            publish(ProcessingBus.Status(sessionId, ProcessingBus.Phase.DONE, 1f, "Done", panoId = panoId))
            StatusChannel.publishFinished(ctx, panoId)
            notifyDone(panoId, job.autoGooglePhotos, job.flavor)
        } catch (e: CancellationException) {
            SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_CAPTURED)
            PanoStore.delete(ctx, panoId)
            publish(ProcessingBus.Status(sessionId, ProcessingBus.Phase.CANCELLED))
        } catch (t: Throwable) {
            Log.e(TAG, "stitching failed", t)
            Diagnostics.log(ctx, "failed $sessionId: ${Log.getStackTraceString(t).take(1500)}")
            val msg = if (t is OutOfMemoryError) "Out of memory – try a smaller 360° photo size in Settings"
            else (t.message ?: t.javaClass.simpleName)
            SessionStore.setStatus(ctx, sessionId, SessionStore.STATUS_FAILED, error = msg)
            PanoStore.delete(ctx, panoId)
            publish(ProcessingBus.Status(sessionId, ProcessingBus.Phase.FAILED, error = msg))
            notifyFailed(msg, job.flavor)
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

    private fun notifyDone(panoId: String, offerGooglePhotos: Boolean, flavor: Boolean) {
        val thumb = runCatching { BitmapFactory.decodeFile(PanoStore.thumbFile(this, panoId).path) }.getOrNull()
        val b = NotificationCompat.Builder(this, App.CH_DONE)
            .setSmallIcon(R.drawable.ic_stat_sphere)
            .setContentTitle(if (flavor) Flavor.DONE_TITLE else "Your 360° photo is ready")
            .setContentText(if (flavor) Flavor.DONE_TEXT + " Tap to open the gallery." else "Tap to open it in the gallery")
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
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

    private fun notifyFailed(msg: String, flavor: Boolean) {
        val b = NotificationCompat.Builder(this, App.CH_DONE)
            .setSmallIcon(R.drawable.ic_stat_sphere)
            .setContentTitle("Stitching failed")
            .setContentText(msg)
            .setStyle(NotificationCompat.BigTextStyle().bigText(if (flavor) "${Flavor.FAILED_TEXT}\n$msg" else msg))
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
        const val ACTION_CANCEL = "dev.sphere360.app.CANCEL"
        private const val NOTIF_PROGRESS = 1001
        private const val NOTIF_FAILED = 1002

        /** Starts stitching [sessionId] (from the UI process) with the current settings. */
        fun enqueue(ctx: Context, sessionId: String, safe: Boolean = false): Boolean {
            val s = SettingsRepository.get(ctx).current
            val job = StitchJob(
                sessionId, s.outputWidth, s.jpegQuality, s.keepSourceFrames, s.autoSaveToGallery,
                s.autoGooglePhotos, s.saveFolder, s.flavorText, safe
            )
            ProcessingBus.markQueued(sessionId)
            return runCatching {
                ContextCompat.startForegroundService(ctx, job.toIntent(Intent(ctx, ProcessingService::class.java)))
            }.onFailure { t ->
                Diagnostics.log(ctx, "could not start the stitching service: $t")
                ProcessingBus.update(
                    ProcessingBus.Status(sessionId, ProcessingBus.Phase.FAILED, error = "Could not start stitching: ${t.message ?: t.javaClass.simpleName}")
                )
            }.isSuccess
        }

        fun cancel(ctx: Context) {
            ctx.startService(Intent(ctx, ProcessingService::class.java).setAction(ACTION_CANCEL))
        }
    }
}
