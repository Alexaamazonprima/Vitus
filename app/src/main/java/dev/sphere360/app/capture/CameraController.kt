package dev.sphere360.app.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import dev.sphere360.app.data.AppSettings
import dev.sphere360.app.data.DeviceProfile
import dev.sphere360.app.data.ExposureMode
import dev.sphere360.app.data.FocusMode
import dev.sphere360.app.data.ResolutionMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Everything we learned about the main back camera, computed once. */
data class CameraSetup(
    val id: String,
    val sensorOrientation: Int,
    val jpegSize: Size,
    val previewSize: Size,
    /** Focal length in pixels for jpegSize. */
    val fxPx: Double,
    val fovLongDeg: Double,
    val fovShortDeg: Double,
    val manualSensor: Boolean,
    val manualFocus: Boolean,
    val distortionCorrectionHq: Boolean,
    val k1: Double,
    val k2: Double,
    val isoRange: Range<Int>,
    val maxAnalogIso: Int,
    val exposureRange: Range<Long>,
    val timestampRealtime: Boolean,
    val oisAvailable: Boolean,
    val zoomRatioSupported: Boolean,
    val nrHq: Boolean,
    val edgeHq: Boolean,
    val aberrationHq: Boolean,
    val boostRangeHas100: Boolean,
    val hyperfocalDiopters: Float,
    val aeCompRange: Range<Int>,
    val aeCompStep: Float,
    val description: String,
)

data class LockedExposure(
    val manual: Boolean,
    val exposureNs: Long,
    val iso: Int,
    val focusDiopters: Float?,
    val aeCompSteps: Int,
)

class CapturedFrame(
    val jpeg: ByteArray,
    val sensorTimestampNs: Long,
    val exposureNs: Long,
    val iso: Int,
    val rollingSkewNs: Long,
    val startedRealtimeNs: Long,
)

class CameraController(private val context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)!!
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null

    lateinit var setup: CameraSetup
        private set

    @Volatile var lastResult: TotalCaptureResult? = null
        private set
    @Volatile var locked: LockedExposure? = null
        private set

    private val jpegs = ConcurrentHashMap<Long, ByteArray>()
    private val results = ConcurrentHashMap<Long, TotalCaptureResult>()
    private val started = ConcurrentHashMap<Long, Long>()
    @Volatile private var onFrame: ((CapturedFrame) -> Unit)? = null

    // ---------------------------------------------------------------- selection

    /** Picks the main back camera (the one closest to ~24 mm equivalent) and derives the full geometry. */
    fun selectCamera(settings: AppSettings): CameraSetup? {
        var best: Pair<String, Double>? = null
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) continue
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: continue
            val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: continue
            val diag = sqrt((phys.width * phys.width + phys.height * phys.height).toDouble())
            val equiv = f * 43.27 / diag
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val logical = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)
            // Prefer ~24mm; a logical multi-camera at zoom 1.0 is also the main sensor.
            var score = abs(equiv - 24.0)
            if (logical && equiv < 20) score = abs(24.0 - 24.0) + 1.0
            if (id == "0") score -= 0.5
            if (best == null || score < best.second) best = id to score
        }
        val id = best?.first ?: return null
        setup = buildSetup(id, settings)
        return setup
    }

    private fun buildSetup(id: String, settings: AppSettings): CameraSetup {
        val c = manager.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG).filter { abs(it.width.toDouble() / it.height - 4.0 / 3.0) < 0.02 }
            .ifEmpty { map.getOutputSizes(ImageFormat.JPEG).toList() }
        val jpeg = when (settings.resolutionMode) {
            ResolutionMode.FULL -> jpegSizes.maxBy { it.width.toLong() * it.height }
            ResolutionMode.BINNED -> jpegSizes.filter { it.width.toLong() * it.height <= 13_500_000L }
                .maxByOrNull { it.width.toLong() * it.height } ?: jpegSizes.minBy { it.width.toLong() * it.height }
        }
        val previewSizes = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { abs(it.width.toDouble() / it.height - 4.0 / 3.0) < 0.02 && it.width <= 1920 && it.height <= 1440 }
        val preview = previewSizes.maxByOrNull { it.width * it.height } ?: Size(1440, 1080)

        val sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()?.toDouble() ?: 0.0
        val phys = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active: Rect? = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        val intrinsics = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)
        val preCorr: Rect? = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)

        // Focal length in JPEG pixels from the physical description of the sensor.
        var fx = if (focal > 0 && phys != null && pixelArray != null && active != null) {
            val pitchMm = phys.width / pixelArray.width
            (focal / pitchMm) * (jpeg.width.toDouble() / active.width())
        } else 0.0
        // Calibrated intrinsics are more precise when the HAL provides them.
        if (intrinsics != null && intrinsics.size >= 5 && intrinsics[0] > 100f && preCorr != null) {
            fx = intrinsics[0].toDouble() * (jpeg.width.toDouble() / preCorr.width())
        }
        var fovLong = Math.toDegrees(2 * atan(jpeg.width / 2.0 / fx))
        if (fx <= 0 || fovLong.isNaN() || fovLong < 40 || fovLong > 110) {
            // Implausible metadata: fall back to the Xiaomi 15 / 23mm-equivalent geometry.
            fovLong = if (DeviceProfile.isXiaomi15) DeviceProfile.X15_FOV_LONG_DEG
            else DeviceProfile.fovLongFromEquivalent(DeviceProfile.X15_EQUIV_FOCAL_MM)
            fx = jpeg.width / 2.0 / kotlin.math.tan(Math.toRadians(fovLong / 2))
        }
        val fovShort = Math.toDegrees(2 * atan(jpeg.height / 2.0 / fx))

        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val manual = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val minFocus = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val distModes = c.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES) ?: IntArray(0)
        val distHq = distModes.contains(CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        val lensDist = c.get(CameraCharacteristics.LENS_DISTORTION)
        val k1 = if (!distHq && lensDist != null && lensDist.isNotEmpty()) lensDist[0].toDouble() else 0.0
        val k2 = if (!distHq && lensDist != null && lensDist.size > 1) lensDist[1].toDouble() else 0.0

        val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        val maxAnalog = c.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY) ?: isoRange.upper
        val expRange = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(100_000L, 200_000_000L)
        val tsSource = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
        val zoom = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.contains(1.0f) == true
        val nr = c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
            ?.contains(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY) == true
        val edge = c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
            ?.contains(CameraMetadata.EDGE_MODE_HIGH_QUALITY) == true
        val aberr = c.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES)
            ?.contains(CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY) == true
        val boost = c.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.contains(100) == true
        var hyper = c.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE) ?: 0f
        if (hyper <= 0f && focal > 0 && phys != null) {
            val aperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toDouble() ?: 1.8
            val coc = sqrt((phys.width * phys.width + phys.height * phys.height).toDouble()) / 1500.0
            val hMm = focal * focal / (aperture * coc)
            hyper = (1000.0 / hMm).toFloat()
        }
        val aeComp = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val aeStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.33f

        val desc = "cam $id · ${jpeg.width}x${jpeg.height} · f=${"%.0f".format(fx)}px · " +
            "FOV ${"%.1f".format(fovLong)}°x${"%.1f".format(fovShort)}° · " +
            (if (manual) "manual exposure" else "AE-lock only") +
            (if (distHq) " · HAL undistort" else if (k1 != 0.0) " · lens model k1=${"%.3f".format(k1)}" else "")
        Log.i(TAG, desc)

        return CameraSetup(
            id = id, sensorOrientation = sensorOrientation, jpegSize = jpeg, previewSize = preview,
            fxPx = fx, fovLongDeg = fovLong, fovShortDeg = fovShort,
            manualSensor = manual, manualFocus = manual && minFocus > 0f,
            distortionCorrectionHq = distHq, k1 = k1, k2 = k2,
            isoRange = isoRange, maxAnalogIso = maxAnalog, exposureRange = expRange,
            timestampRealtime = tsSource == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            oisAvailable = ois, zoomRatioSupported = zoom, nrHq = nr, edgeHq = edge, aberrationHq = aberr,
            boostRangeHas100 = boost, hyperfocalDiopters = hyper, aeCompRange = aeComp, aeCompStep = aeStep,
            description = desc,
        )
    }

    // ---------------------------------------------------------------- lifecycle

    @SuppressLint("MissingPermission")
    suspend fun open(surfaceTexture: SurfaceTexture) {
        surfaceTexture.setDefaultBufferSize(setup.previewSize.width, setup.previewSize.height)
        val preview = Surface(surfaceTexture)
        previewSurface = preview

        val dev = suspendCancellableCoroutine { cont ->
            manager.openCamera(setup.id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera disconnected"))
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera error $error"))
                }
            })
        }
        device = dev

        val r = ImageReader.newInstance(setup.jpegSize.width, setup.jpegSize.height, ImageFormat.JPEG, 4)
        r.setOnImageAvailableListener({ ir ->
            val img = ir.acquireNextImage() ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                jpegs[img.timestamp] = bytes
                tryDeliver(img.timestamp)
            } finally {
                img.close()
            }
        }, handler)
        reader = r

        session = suspendCancellableCoroutine { cont ->
            val outputs = listOf(OutputConfiguration(preview), OutputConfiguration(r.surface))
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, outputs, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { if (cont.isActive) cont.resume(s) }
                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resumeWithException(IllegalStateException("Session configuration failed"))
                    }
                })
            dev.createCaptureSession(cfg)
        }
        startRepeating()
    }

    fun close() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { previewSurface?.release() }
        session = null; device = null; reader = null; previewSurface = null
    }

    fun release() {
        close()
        thread.quitSafely()
    }

    // ---------------------------------------------------------------- requests

    private val repeatingCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastResult = result
        }
    }

    private fun startRepeating() {
        val dev = device ?: return
        val s = session ?: return
        val p = previewSurface ?: return
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(p)
        applyCommon(b, still = false)
        runCatching { s.setRepeatingRequest(b.build(), repeatingCallback, handler) }
            .onFailure { Log.e(TAG, "repeating failed", it) }
    }

    private fun applyCommon(b: CaptureRequest.Builder, still: Boolean) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        if (setup.zoomRatioSupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1.0f) // main sensor, full field of view
        }
        if (setup.distortionCorrectionHq) {
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        }
        if (setup.oisAvailable) {
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
        }
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF)

        val l = locked
        if (l == null) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            if (l.manual) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, l.exposureNs)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, l.iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(l.exposureNs, 33_333_333L))
                if (setup.boostRangeHas100) b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
            } else {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, l.aeCompSteps)
                b.set(CaptureRequest.CONTROL_AE_LOCK, true)
            }
            // Identical colour for every frame -> seamless blending.
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, true)
            // Identical focus for every frame -> identical focal length (no focus breathing between frames).
            if (l.focusDiopters != null && setup.manualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, l.focusDiopters)
            } else {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
        }
        if (still) {
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, 0) // keep raw sensor orientation; geometry handles rotation
            if (setup.nrHq) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (setup.edgeHq) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            if (setup.aberrationHq) {
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            }
        }
    }

    /**
     * Lets AE/AF converge on the current view, then freezes exposure, white balance and focus for the whole sphere.
     * Exposure rule (AUTO_LOW_ISO): keep the metered brightness (ISO x time), use the longest allowed shutter
     * (default 1/100 s) and therefore the lowest possible ISO; if even base ISO is too bright, shorten the shutter.
     */
    suspend fun meterAndLock(settings: AppSettings): LockedExposure {
        locked = null
        startRepeating()
        val t0 = SystemClock.elapsedRealtime()
        delay(400)
        while (SystemClock.elapsedRealtime() - t0 < 3000) {
            val r = lastResult
            val ae = r?.get(CaptureResult.CONTROL_AE_STATE)
            val af = r?.get(CaptureResult.CONTROL_AF_STATE)
            val aeOk = ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                ae == CaptureResult.CONTROL_AE_STATE_LOCKED
            val afOk = af == null || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED ||
                af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_INACTIVE ||
                af == CaptureResult.CONTROL_AF_STATE_PASSIVE_UNFOCUSED
            if (aeOk && afOk) break
            delay(50)
        }
        val r = lastResult
        val aeExp = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 10_000_000L
        val aeIso = r?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 100
        val boost = r?.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        val focus: Float? = when (settings.focusMode) {
            FocusMode.AUTO_LOCK -> r?.get(CaptureResult.LENS_FOCUS_DISTANCE)
            FocusMode.INFINITY -> 0f
            FocusMode.HYPERFOCAL -> setup.hyperfocalDiopters
        }

        val lock = if (setup.manualSensor) {
            val isoMin = setup.isoRange.lower
            val isoMax = min(setup.maxAnalogIso, setup.isoRange.upper).coerceAtLeast(isoMin)
            val expMin = setup.exposureRange.lower
            val expMax = setup.exposureRange.upper
            if (settings.exposureMode == ExposureMode.MANUAL) {
                LockedExposure(
                    true, settings.manualExposureNs.coerceIn(expMin, expMax),
                    settings.manualIso.coerceIn(setup.isoRange.lower, setup.isoRange.upper), focus, 0
                )
            } else {
                val brightness = aeExp.toDouble() * aeIso * (boost / 100.0) * 2.0.pow(settings.evCompensation.toDouble())
                val tMax = min(settings.maxExposureNs, expMax).toDouble()
                var t = tMax
                var iso = brightness / t
                if (iso < isoMin) {
                    iso = isoMin.toDouble()
                    t = max(brightness / isoMin, expMin.toDouble())
                }
                if (iso > isoMax) iso = isoMax.toDouble() // too dark: accept underexposure rather than a slow shutter
                LockedExposure(true, t.toLong(), iso.toInt(), focus, 0)
            }
        } else {
            val steps = (settings.evCompensation / setup.aeCompStep).toInt()
                .coerceIn(setup.aeCompRange.lower, setup.aeCompRange.upper)
            LockedExposure(false, aeExp, aeIso, focus, steps)
        }
        locked = lock
        startRepeating()
        delay(350)
        return lock
    }

    fun relock(lock: LockedExposure) {
        locked = lock
        startRepeating()
    }

    /** Takes one full-sensor JPEG with the locked settings. The callback runs on the camera thread. */
    fun capture(callback: (CapturedFrame) -> Unit, onError: (String) -> Unit) {
        val dev = device ?: return onError("Camera not open")
        val s = session ?: return onError("No session")
        val r = reader ?: return onError("No reader")
        onFrame = callback
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(r.surface)
        previewSurface?.let { b.addTarget(it) }
        applyCommon(b, still = true)
        try {
            s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(session: CameraCaptureSession, request: CaptureRequest, timestamp: Long, frameNumber: Long) {
                    started[timestamp] = SystemClock.elapsedRealtimeNanos()
                }
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    results[ts] = result
                    tryDeliver(ts)
                }
                override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                    onError("Capture failed (${failure.reason})")
                }
            }, handler)
        } catch (e: Exception) {
            onError(e.message ?: "capture error")
        }
    }

    private fun tryDeliver(ts: Long) {
        val bytes = jpegs[ts] ?: return
        val res = results[ts] ?: return
        jpegs.remove(ts); results.remove(ts)
        val startedAt = started.remove(ts) ?: SystemClock.elapsedRealtimeNanos()
        val frame = CapturedFrame(
            jpeg = bytes,
            sensorTimestampNs = ts,
            exposureNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: (locked?.exposureNs ?: 0L),
            iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: (locked?.iso ?: 0),
            rollingSkewNs = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L,
            startedRealtimeNs = startedAt,
        )
        onFrame?.invoke(frame)
    }

    companion object {
        private const val TAG = "CameraController"
    }
}
