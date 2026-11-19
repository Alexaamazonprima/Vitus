package dev.sphere360.app.stitch

import dev.sphere360.app.math.Vec3
import kotlin.math.sqrt

/**
 * Pinhole camera with a 2-term radial lens model (Android LENS_DISTORTION convention):
 * distorted = undistorted * (1 + k1 r² + k2 r⁴), in normalised coordinates.
 */
data class CamModel(
    val width: Int,
    val height: Int,
    val f: Double,
    val cx: Double,
    val cy: Double,
    val k1: Double,
    val k2: Double,
) {
    /** Squared normalised radius beyond which we refuse to project (keeps the polynomial monotonic). */
    val rMax2: Double = ((width / 2.0 / f) * (width / 2.0 / f) + (height / 2.0 / f) * (height / 2.0 / f)) * 1.35

    fun pixelToRay(u: Double, v: Double, fo: Double = f, k1o: Double = k1): Vec3 {
        val xd = (u - cx) / fo
        val yd = (v - cy) / fo
        var x = xd
        var y = yd
        if (k1o != 0.0 || k2 != 0.0) {
            for (it in 0 until 10) {
                val r2 = x * x + y * y
                val d = 1 + k1o * r2 + k2 * r2 * r2
                x = xd / d
                y = yd / d
            }
        }
        val n = sqrt(x * x + y * y + 1.0)
        return Vec3(x / n, y / n, 1.0 / n)
    }

    /** Projects a camera-frame direction; writes pixel coordinates into out, returns false if not visible. */
    fun project(x: Double, y: Double, z: Double, out: DoubleArray): Boolean {
        if (z <= 1e-9) return false
        val xn = x / z
        val yn = y / z
        val r2 = xn * xn + yn * yn
        if (r2 > rMax2) return false
        val d = 1 + k1 * r2 + k2 * r2 * r2
        out[0] = f * xn * d + cx
        out[1] = f * yn * d + cy
        return true
    }
}
