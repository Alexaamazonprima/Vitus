package dev.sphere360.app.data

import android.app.ActivityManager
import android.content.Context
import android.os.Build

/**
 * Device knowledge. Camera geometry is always read from Camera2 metadata first; the Xiaomi 15 numbers
 * below are only used as a sanity check / fallback if the HAL reports something implausible.
 *
 * Xiaomi 15 main camera: Light Fusion 900 (OmniVision OVX9000), 1/1.31", 50 MP 8160x6144 @ 1.2 µm,
 * 4-in-1 binned 12.5 MP 4080x3072 @ 2.4 µm, 23 mm-equivalent, f/1.62, OIS.
 * Active area ≈ 9.79 x 7.37 mm  ->  real focal length ≈ 6.5 mm  ->  FOV ≈ 73.9° x 59.1° (4:3).
 */
object DeviceProfile {
    val isXiaomiFamily: Boolean
        get() = Build.MANUFACTURER.equals("Xiaomi", true) ||
            Build.BRAND.lowercase() in setOf("xiaomi", "redmi", "poco")

    val isXiaomi15: Boolean
        get() = Build.DEVICE.equals("dada", true) ||
            Build.MODEL.startsWith("24129PN74", true) ||
            Build.MODEL.equals("Xiaomi 15", true)

    const val X15_SENSOR_W_MM = 9.792
    const val X15_SENSOR_H_MM = 7.373
    const val X15_EQUIV_FOCAL_MM = 23.0
    const val X15_FOV_LONG_DEG = 73.9
    const val X15_FOV_SHORT_DEG = 59.1

    /** 35 mm-equivalent focal length -> horizontal FOV across the long side of a 4:3 frame. */
    fun fovLongFromEquivalent(equivMm: Double): Double {
        val halfDiag = 43.27 / 2.0
        val halfLong = halfDiag * 4.0 / 5.0
        return Math.toDegrees(2 * kotlin.math.atan(halfLong / equivMm))
    }

    fun totalRamGb(ctx: Context): Double {
        val am = ctx.getSystemService(ActivityManager::class.java)!!
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.totalMem / 1e9
    }

    /** Largest stitched width we let the user pick, based on RAM (blending keeps float pyramids in memory). */
    fun maxOutputWidth(ctx: Context): Int {
        val gb = totalRamGb(ctx)
        return when {
            gb >= 11.0 -> 12288
            gb >= 7.0 -> 8192
            else -> 6144
        }
    }

    val workerThreads: Int get() = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
}
