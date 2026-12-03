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
import dev.sphere360.app.data.ExposureStops
import dev.sphere360.app.data.FocusMode
import dev.sphere360.app.data.ResolutionMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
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
    /** Autofocus usable (lens can focus and an AF mode exists). */
    val afAvailable: Boolean,
    val afContinuous: Boolean,
    /** Physical focal length in mm (used to model focus breathing). */
    val focalMm: Double,
    /** The HAL can encode photos with the exact sRGB curve (lets the stitcher undo it and merge exposures). */
    val srgbTonemap: Boolean,
    val description: String,
)

/** Exposure the app will use for the next photo, derived from the live AE meter reading. */
data class ExposurePlan(
    val manual: Boolean,
    val exposureNs: Long,
    val iso: Int,
    val aeCompSteps: Int,
) {
    val label: String
        get() = if (manual) "ISO $iso · ${ExposureStops.shutterLabel(exposureNs)}" else "Auto exposure"
}

class CapturedFrame(
    val jpeg: ByteArray,
    val sensorTimestampNs: Long,
    val exposureNs: Long,
    val iso: Int,
    val rollingSkewNs: Long,
    val startedRealtimeNs: Long,
    /** Lens focus distance in diopters at capture (0 = infinity), if reported. */
    val focusDiopters: Float,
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
    @Volatile private var settings: AppSettings = AppSettings()
    /** White balance is locked once at the start so every photo has identical colour. */
    @Volatile private var awbLocked = false
    /** Non-null = fixed focus distance (hyperfocal / infinity) instead of autofocus per photo. */
    @Volatile private var fixedFocus: Float? = null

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
        val afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        val afCont = afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        val afAuto = afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)
        val aeComp = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val aeStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0.33f
        val tmModes = c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: IntArray(0)
        val srgb = tmModes.contains(CameraMetadata.TONEMAP_MODE_PRESET_CURVE)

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
            afAvailable = minFocus > 0f && (afCont || afAuto), afContinuous = afCont, focalMm = focal,
            srgbTonemap = srgb, description = desc,
        )
    }

    // ---------------------------------------------------------------- lifecycle

    @SuppressLint("MissingPermission")
    suspend fun open(surfaceTexture: SurfaceTexture) {
        surfaceTexture.setDefaultBufferSize(setup.previewSize.width, setup.previewSize.height)
        val preview = Surface(surfaceTexture)
        previewSurface = preview
        awbLocked = false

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
            // the reader can be closed (screen left) while a photo is still arriving: never crash the app for it
            val img = runCatching { ir.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                jpegs[img.timestamp] = bytes
                tryDeliver(img.timestamp)
            } catch (t: Throwable) {
                Log.w(TAG, "dropped a JPEG: $t")
            } finally {
                runCatching { img.close() }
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
        onFrame = null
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

    fun configure(s: AppSettings) {
        settings = s
        fixedFocus = when (s.focusMode) {
            FocusMode.AUTO_EACH -> null
            FocusMode.INFINITY -> 0f
            FocusMode.HYPERFOCAL -> setup.hyperfocalDiopters
        }
    }

    private fun startRepeating() {
        val dev = device ?: return
        val s = session ?: return
        val p = previewSurface ?: return
        runCatching {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(p)
            applyCommon(b, still = false, plan = null)
            s.setRepeatingRequest(b.build(), repeatingCallback, handler)
        }.onFailure { Log.e(TAG, "repeating failed", it) }
    }

    /** One-off request with the preview settings plus an AF trigger. */
    private fun sendAfTrigger(trigger: Int) {
        val dev = device ?: return
        val s = session ?: return
        val p = previewSurface ?: return
        runCatching {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(p)
            applyCommon(b, still = false, plan = null)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
            s.capture(b.build(), repeatingCallback, handler)
        }.onFailure { Log.e(TAG, "AF trigger failed", it) }
    }

    private fun applyCommon(b: CaptureRequest.Builder, still: Boolean, plan: ExposurePlan?) {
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

        // Exposure: the preview keeps auto exposure running so the meter follows wherever you point;
        // a photo uses the plan computed from that reading (or the fixed manual values).
        val manualPreview = settings.exposureMode == ExposureMode.MANUAL && setup.manualSensor
        val p = plan ?: if (manualPreview) manualPlan() else null
        if (p != null && p.manual) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, p.exposureNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, p.iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(p.exposureNs, 33_333_333L))
            if (setup.boostRangeHas100) b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, p?.aeCompSteps ?: 0)
        }
        // Identical colour for every frame -> seamless blending.
        b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
        // Focus: autofocus for every photo, or one fixed distance.
        val ff = fixedFocus
        when {
            ff != null && setup.manualFocus -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, ff)
            }
            setup.afContinuous -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            setup.afAvailable -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            else -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
        }
        if (still) {
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            b.set(CaptureRequest.JPEG_ORIENTATION, 0) // keep raw sensor orientation; geometry handles rotation
            if (setup.nrHq) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            if (setup.edgeHq) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            if (setup.aberrationHq) {
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            }
            if (setup.srgbTonemap) {
                // A known, invertible curve: the stitcher converts every photo back to linear light, evens out
                // the different exposures and tone-maps the finished sphere once.
                b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_PRESET_CURVE)
                b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CameraMetadata.TONEMAP_PRESET_CURVE_SRGB)
            }
        }
    }

    private fun manualPlan() = ExposurePlan(
        true,
        settings.manualExposureNs.coerceIn(setup.exposureRange.lower, setup.exposureRange.upper),
        settings.manualIso.coerceIn(setup.isoRange.lower, setup.isoRange.upper), 0
    )

    /**
     * Exposure for the next photo from the live meter (AE) reading of the current view:
     * keep the metered brightness (ISO x time), use the slowest allowed shutter so ISO is as low as possible;
     * when even the lowest ISO is too bright, the shutter gets faster instead; when the highest allowed ISO
     * is reached the photo is allowed to be darker (the stitcher's HDR merge lifts it) rather than blurrier.
     */
    fun planExposure(r: CaptureResult? = lastResult): ExposurePlan? {
        if (!this::setup.isInitialized) return null
        val st = settings
        if (setup.manualSensor && st.exposureMode == ExposureMode.MANUAL) return manualPlan()
        r ?: return null
        val aeExp = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return null
        val aeIso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: return null
        if (!setup.manualSensor) {
            val steps = (st.evCompensation / setup.aeCompStep).toInt().coerceIn(setup.aeCompRange.lower, setup.aeCompRange.upper)
            return ExposurePlan(false, aeExp, aeIso, steps)
        }
        val boost = r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        val isoMin = setup.isoRange.lower
        val isoTop = min(setup.maxAnalogIso, setup.isoRange.upper).coerceAtLeast(isoMin)
        val isoCap = if (st.exposureMode == ExposureMode.LIMITS) st.maxIso.coerceIn(isoMin, setup.isoRange.upper) else isoTop
        val slowest = if (st.exposureMode == ExposureMode.LIMITS) st.maxExposureNs else 10_000_000L
        val expMin = setup.exposureRange.lower
        val expMax = setup.exposureRange.upper
        val brightness = aeExp.toDouble() * aeIso * (boost / 100.0) * 2.0.pow(st.evCompensation.toDouble())
        var t = min(slowest, expMax).toDouble()
        var iso = brightness / t
        if (iso < isoMin) {
            iso = isoMin.toDouble()
            t = (brightness / isoMin).coerceIn(expMin.toDouble(), max(expMin.toDouble(), t)) // base ISO reached -> faster shutter
        }
        if (iso > isoCap) iso = isoCap.toDouble()
        return ExposurePlan(true, t.toLong(), iso.toInt(), 0)
    }

    private fun aeConverged(r: CaptureResult?): Boolean {
        val ae = r?.get(CaptureResult.CONTROL_AE_STATE) ?: return true
        return ae == CaptureResult.CONTROL_AE_STATE_CONVERGED || ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
            ae == CaptureResult.CONTROL_AE_STATE_LOCKED
    }

    /** True while the live meter reading is settled, i.e. a photo taken now gets a correct exposure. */
    val meterReady: Boolean get() = aeConverged(lastResult)

    /** Waits for the first auto white balance, then locks it for the whole sphere. */
    suspend fun prepare() {
        awbLocked = false
        startRepeating()
        val t0 = SystemClock.elapsedRealtime()
        delay(400)
        while (SystemClock.elapsedRealtime() - t0 < 3000) {
            val r = lastResult
            val awb = r?.get(CaptureResult.CONTROL_AWB_STATE)
            if (aeConverged(r) && (awb == null || awb == CaptureResult.CONTROL_AWB_STATE_CONVERGED)) break
            delay(50)
        }
        awbLocked = true
        startRepeating()
        delay(200)
    }

    /**
     * Takes one photo: autofocus on the current view (unless a fixed focus is set), meter the view,
     * capture a full-sensor JPEG with the planned exposure, then release focus again.
     */
    suspend fun takePhoto(): CapturedFrame {
        if (device == null || session == null || reader == null) throw IllegalStateException("Camera not open")
        val autoFocus = fixedFocus == null && setup.afAvailable
        if (autoFocus) {
            sendAfTrigger(CameraMetadata.CONTROL_AF_TRIGGER_START)
            val t0 = SystemClock.elapsedRealtime()
            delay(60)
            while (SystemClock.elapsedRealtime() - t0 < 1500) {
                val af = lastResult?.get(CaptureResult.CONTROL_AF_STATE)
                if (af == null || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                ) break
                delay(30)
            }
        }
        try {
            // let the meter settle on this view (it keeps running while focusing)
            val t1 = SystemClock.elapsedRealtime()
            while (!aeConverged(lastResult) && SystemClock.elapsedRealtime() - t1 < 800) delay(30)
            val plan = planExposure()
            return withTimeout(6000) { captureStill(plan) }
        } finally {
            if (autoFocus) sendAfTrigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            startRepeating()
        }
    }

    private suspend fun captureStill(plan: ExposurePlan?): CapturedFrame = suspendCancellableCoroutine { cont ->
        val dev = device
        val s = session
        val r = reader
        if (dev == null || s == null || r == null) {
            cont.resumeWithException(IllegalStateException("Camera not open"))
            return@suspendCancellableCoroutine
        }
        onFrame = { f -> if (cont.isActive) cont.resume(f) }
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(r.surface)
            previewSurface?.let { b.addTarget(it) }
            applyCommon(b, still = true, plan = plan)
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
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Capture failed (${failure.reason})"))
                }
            }, handler)
        } catch (e: Exception) {
            if (cont.isActive) cont.resumeWithException(e)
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
            exposureNs = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
            iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            rollingSkewNs = res.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L,
            startedRealtimeNs = startedAt,
            focusDiopters = res.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
        )
        onFrame?.invoke(frame)
    }

    companion object {
        private const val TAG = "CameraController"
    }
}
