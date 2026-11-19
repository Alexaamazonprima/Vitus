package dev.sphere360.app.math

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Frame conventions used everywhere in the app:
 *
 *  World  (Android sensor world): X east-ish, Y north-ish, Z up (game rotation vector has arbitrary yaw).
 *  Device (Android sensor device frame): X right of the screen, Y top of the screen, Z out of the screen.
 *  Camera (OpenCV pinhole on the stored JPEG pixels): x = +u (right), y = +v (down), z = optical axis.
 *
 *  Heading/longitude: lambda = atan2(d.x, d.y) (clockwise from +Y, like a compass), latitude = asin(d.z).
 */
object Geometry {
    /**
     * Rotation camera -> device for the back camera, given the clockwise angle (degrees) the stored
     * pixels must be rotated to look upright on the portrait screen (= SENSOR_ORIENTATION for JPEG_ORIENTATION 0).
     * Columns are the camera axes expressed in device coordinates.
     */
    fun deviceFromCamera(orientationDeg: Int): Mat3 {
        val t = Math.toRadians(orientationDeg.toDouble())
        val c = cos(t)
        val s = sin(t)
        return Mat3(
            doubleArrayOf(
                c, -s, 0.0,
                -s, -c, 0.0,
                0.0, 0.0, -1.0
            )
        )
    }

    fun yawOf(d: Vec3): Double = atan2(d.x, d.y)
    fun pitchOf(d: Vec3): Double = asin((d.z / d.norm()).coerceIn(-1.0, 1.0))

    fun dirFromYawPitch(yaw: Double, pitch: Double) =
        Vec3(cos(pitch) * sin(yaw), cos(pitch) * cos(yaw), sin(pitch))

    fun wrapPi(a: Double): Double {
        var x = a
        while (x > Math.PI) x -= 2 * Math.PI
        while (x <= -Math.PI) x += 2 * Math.PI
        return x
    }
}
