package dev.sphere360.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import dev.sphere360.app.diag.Diagnostics
import dev.sphere360.app.processing.ProcessingBus
import dev.sphere360.app.processing.StatusChannel
import org.opencv.android.OpenCVLoader

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        val processName = Application.getProcessName() ?: packageName
        val isStitchProcess = processName.endsWith(":stitch")
        Diagnostics.installCrashHandler(this, if (isStitchProcess) "stitcher" else "app")

        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, getString(R.string.channel_done), NotificationManager.IMPORTANCE_HIGH)
        )

        if (isStitchProcess) {
            // Only the stitching process needs the (large) OpenCV native library.
            openCvReady = try {
                OpenCVLoader.initLocal()
            } catch (t: Throwable) {
                Log.e("Sphere360", "OpenCV init failed", t)
                Diagnostics.log(this, "OpenCV init failed: $t")
                false
            }
        } else {
            StatusChannel.registerReceiver(this)
            ProcessingBus.startWatchdog(this)
        }
    }

    companion object {
        const val CH_PROGRESS = "processing"
        const val CH_DONE = "done"
        @Volatile var openCvReady = false
    }
}
