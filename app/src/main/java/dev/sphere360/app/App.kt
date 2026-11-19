package dev.sphere360.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import org.opencv.android.OpenCVLoader

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        openCvReady = try {
            OpenCVLoader.initLocal()
        } catch (t: Throwable) {
            Log.e("Sphere360", "OpenCV init failed", t)
            false
        }
        val nm = getSystemService(NotificationManager::class.java)!!
        nm.createNotificationChannel(
            NotificationChannel(CH_PROGRESS, getString(R.string.channel_progress), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, getString(R.string.channel_done), NotificationManager.IMPORTANCE_HIGH)
        )
    }

    companion object {
        const val CH_PROGRESS = "processing"
        const val CH_DONE = "done"
        @Volatile var openCvReady = false
    }
}
