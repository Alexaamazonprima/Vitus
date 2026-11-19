package dev.sphere360.app.capture

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import dev.sphere360.app.math.Quat
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Sensor fusion front-end.
 *
 *  - GAME_ROTATION_VECTOR (gyro + accelerometer, fused in the sensor hub) is the primary attitude source:
 *    it is smooth, gravity-levelled and is not disturbed by magnetic fields indoors. Its slow yaw drift is
 *    irrelevant over a 1–2 minute capture and is removed later by the image-based bundle adjustment.
 *  - ROTATION_VECTOR (adds the magnetometer) is only used to tag the panorama with a compass heading.
 *  - GYROSCOPE gives the angular speed used to fire the shutter only when the phone is still.
 *  - LINEAR_ACCELERATION detects the phone being moved sideways (parallax) instead of rotated.
 *
 * All sensors are read at the fastest rate the hub allows (HIGH_SAMPLING_RATE_SENSORS permission).
 */
class OrientationTracker(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)!!
    private val attitudeSensor: Sensor? =
        sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val magSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val linAccSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)

    val available: Boolean get() = attitudeSensor != null
    val usesGameRotationVector: Boolean get() = attitudeSensor?.type == Sensor.TYPE_GAME_ROTATION_VECTOR

    private var thread: HandlerThread? = null

    private val cap = 2048
    private val ts = LongArray(cap)
    private val qw = DoubleArray(cap); private val qx = DoubleArray(cap)
    private val qy = DoubleArray(cap); private val qz = DoubleArray(cap)
    private var head = 0
    private var count = 0
    private val lock = Any()

    @Volatile var latest: Quat? = null
        private set
    @Volatile var latestMag: Quat? = null
        private set
    @Volatile var magAccuracy: Int = SensorManager.SENSOR_STATUS_UNRELIABLE
        private set
    /** Low-passed angular speed (rad/s). */
    @Volatile var angularSpeed: Double = 0.0
        private set
    /** Low-passed linear acceleration magnitude (m/s²). */
    @Volatile var linearAccel: Double = 0.0
        private set

    private var lastGyroTs = 0L
    private var lastAccTs = 0L
    private val tmpQ = FloatArray(4)

    fun start() {
        if (thread != null) return
        val t = HandlerThread("sensors", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        thread = t
        val h = Handler(t.looper)
        attitudeSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
        if (magSensor != null && magSensor != attitudeSensor) {
            sm.registerListener(this, magSensor, SensorManager.SENSOR_DELAY_GAME, h)
        }
        gyroSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, h) }
        linAccSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME, h) }
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor) {
            attitudeSensor -> {
                SensorManager.getQuaternionFromVector(tmpQ, e.values)
                val q = Quat(tmpQ[0].toDouble(), tmpQ[1].toDouble(), tmpQ[2].toDouble(), tmpQ[3].toDouble()).normalized()
                synchronized(lock) {
                    ts[head] = e.timestamp
                    qw[head] = q.w; qx[head] = q.x; qy[head] = q.y; qz[head] = q.z
                    head = (head + 1) % cap
                    if (count < cap) count++
                }
                latest = q
                if (attitudeSensor == magSensor) latestMag = q
            }
            magSensor -> {
                SensorManager.getQuaternionFromVector(tmpQ, e.values)
                latestMag = Quat(tmpQ[0].toDouble(), tmpQ[1].toDouble(), tmpQ[2].toDouble(), tmpQ[3].toDouble()).normalized()
            }
            gyroSensor -> {
                val w = sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
                val dt = if (lastGyroTs == 0L) 0.005 else ((e.timestamp - lastGyroTs) / 1e9).coerceIn(0.0, 0.1)
                lastGyroTs = e.timestamp
                val a = 1 - exp(-dt / 0.06)
                angularSpeed += a * (w - angularSpeed)
            }
            linAccSensor -> {
                val acc = sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())
                val dt = if (lastAccTs == 0L) 0.02 else ((e.timestamp - lastAccTs) / 1e9).coerceIn(0.0, 0.2)
                lastAccTs = e.timestamp
                val a = 1 - exp(-dt / 0.12)
                linearAccel += a * (acc - linearAccel)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        if (sensor == magSensor) magAccuracy = accuracy
    }

    /** Attitude (world <- device) interpolated at a SystemClock.elapsedRealtimeNanos() timestamp. */
    fun orientationAt(tNs: Long): Quat? {
        synchronized(lock) {
            if (count == 0) return null
            val newest = (head - 1 + cap) % cap
            val oldest = (head - count + cap) % cap
            if (tNs >= ts[newest]) return Quat(qw[newest], qx[newest], qy[newest], qz[newest])
            if (tNs <= ts[oldest]) return Quat(qw[oldest], qx[oldest], qy[oldest], qz[oldest])
            // walk back from newest (samples are time ordered)
            var i = newest
            for (k in 0 until count - 1) {
                val prev = (i - 1 + cap) % cap
                if (ts[prev] <= tNs) {
                    val t0 = ts[prev]
                    val t1 = ts[i]
                    val f = if (t1 == t0) 0.0 else (tNs - t0).toDouble() / (t1 - t0)
                    return Quat.slerp(
                        Quat(qw[prev], qx[prev], qy[prev], qz[prev]),
                        Quat(qw[i], qx[i], qy[i], qz[i]), f
                    )
                }
                i = prev
            }
            return Quat(qw[oldest], qx[oldest], qy[oldest], qz[oldest])
        }
    }
}
