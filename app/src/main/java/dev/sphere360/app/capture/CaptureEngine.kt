package dev.sphere360.app.capture

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaActionSound
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.sphere360.app.data.AppSettings
import dev.sphere360.app.data.FrameMeta
import dev.sphere360.app.data.SessionData
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.flavor.Flavor
import dev.sphere360.app.math.Geometry
import dev.sphere360.app.math.Vec3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.tan

enum class EngineState { STARTING, READY, DONE, ERROR }

data class OverlayDot(val x: Float, val y: Float, val kind: Int) {
    companion object { const val REMAINING = 0; const val NEXT = 1; const val CAPTURED = 2 }
}

data class OverlayState(
    val dots: List<OverlayDot> = emptyList(),
    /** Direction (screen radians, 0 = right, +pi/2 = down) towards the next target when it is off-screen. */
    val arrowAngle: Float? = null,
    val holdProgress: Float = 0f,
    val aligned: Boolean = false,
    val tooFast: Boolean = false,
    val rollBad: Boolean = false,
    val hint: String = "",
    val hudRotation: Float = 0f,
    val rollErrorDeg: Float = 0f,
)

/**
 * Drives one capture: sensors -> guidance overlay -> automatic still capture when the phone is aimed
 * at a target and held still -> frames + exact attitude saved to the session folder.
 */
class CaptureEngine(
    private val appContext: Context,
    val mode: CaptureMode,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
) {
    private val tracker = OrientationTracker(appContext)
    private val camera = CameraController(appContext)
    var setup: CameraSetup? = null
        private set
    var plan: CapturePlan? = null
        private set

    val sessionId: String = SessionStore.newId()
    private val createdAt = System.currentTimeMillis()
    private val sessionDir: File = SessionStore.dir(appContext, sessionId)
    private val frames = mutableListOf<FrameMeta>()

    val captured = mutableStateListOf<Int>()
    var state by mutableStateOf(EngineState.STARTING)
        private set
    var message by mutableStateOf("Starting camera…")
        private set
    var exposureLabel by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    /** Incremented on every shot so the UI can give haptic feedback. */
    var shotCounter by mutableStateOf(0)
        private set

    private var startYaw: Double? = null
    private var targetDirs: List<Vec3> = emptyList()
    private var headingDeg: Double? = null
    private var surface: SurfaceTexture? = null
    private var opened = false
    private var resumed = false
    private var prepared = false
    private var lastLabelAt = 0L
    private var alignedSince = 0L
    private var frameCounter = 0
    private var openJob: Job? = null
    private var flashText: String? = null
    private var flashUntil = 0L
    private val sound = MediaActionSound()

    init {
        if (!tracker.available) {
            state = EngineState.ERROR
            message = "This phone has no rotation-vector sensor; guided capture is impossible."
        } else {
            val s = runCatching { camera.selectCamera(settings) }.getOrNull()
            if (s == null) {
                state = EngineState.ERROR
                message = "No usable back camera found."
            } else {
                setup = s
                plan = CapturePlanner.plan(s.fovLongDeg, s.fovShortDeg, mode, settings.overlap.toDouble(), settings.captureNadir)
            }
        }
        runCatching { sound.load(MediaActionSound.SHUTTER_CLICK) }
    }

    val totalTargets: Int get() = plan?.targets?.size ?: 0
    val frameCount: Int get() = frames.size

    // ------------------------------------------------------------------ lifecycle

    fun onSurfaceAvailable(st: SurfaceTexture) {
        surface = st
        maybeOpen()
    }

    fun onSurfaceDestroyed() {
        surface = null
        camera.close()
        opened = false
    }

    fun resume() {
        resumed = true
        tracker.start()
        maybeOpen()
    }

    fun pause() {
        resumed = false
        openJob?.cancel()
        openJob = null
        camera.close()
        opened = false
        tracker.stop()
        alignedSince = 0L
    }

    fun release() {
        pause()
        camera.release()
        runCatching { sound.release() }
    }

    private fun maybeOpen() {
        val st = surface ?: return
        if (!resumed || opened || setup == null || state == EngineState.ERROR || state == EngineState.DONE) return
        opened = true
        openJob = scope.launch {
            try {
                camera.configure(settings)
                camera.open(st)
                if (!prepared) message = "Measuring light…"
                camera.prepare()          // white balance locked for the whole sphere
                prepared = true
                state = EngineState.READY
                message = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CaptureEngine", "camera open failed", e)
                opened = false
                state = EngineState.ERROR
                message = "Camera error: ${e.message}"
            }
        }
    }

    /** Live preview of the exposure the next photo will get (updates as you point at sky or ground). */
    private fun refreshExposureLabel() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastLabelAt < 200) return
        lastLabelAt = now
        val p = camera.planExposure() ?: return
        val base = p.label + if (setup?.afAvailable == true && settings.focusMode == dev.sphere360.app.data.FocusMode.AUTO_EACH) " · AF each photo" else ""
        exposureLabel = if (settings.flavorText) base + Flavor.EXPOSURE_SUFFIX else base
    }

    // ------------------------------------------------------------------ per-frame logic

    fun tick(frameNanos: Long): OverlayState {
        val q = tracker.latest ?: return OverlayState(hint = "Waiting for sensors…")
        val p = plan ?: return OverlayState()
        val s = setup ?: return OverlayState()
        val rwd = q.toMat()
        val camAxis = -rwd.col(2)                         // the back camera looks along device -Z

        if (state != EngineState.READY && state != EngineState.DONE) return OverlayState(hint = message)
        if (state == EngineState.READY && !busy) refreshExposureLabel()
        if (startYaw == null) {
            val y0 = Geometry.yawOf(camAxis)
            startYaw = y0
            targetDirs = p.targets.map { Geometry.dirFromYawPitch(y0 + Math.toRadians(it.yawDeg), Math.toRadians(it.pitchDeg)) }
        }

        // screen projection (portrait UI; the preview shows the full sensor FOV)
        val rotated = s.sensorOrientation % 180 == 90
        val fovX = if (rotated) s.fovShortDeg else s.fovLongDeg
        val fovY = if (rotated) s.fovLongDeg else s.fovShortDeg
        val tanX = tan(Math.toRadians(fovX / 2))
        val tanY = tan(Math.toRadians(fovY / 2))

        val capturedSet = captured.toHashSet()
        val nextIdx = p.targets.firstOrNull { it.index !in capturedSet }?.index
        val dots = ArrayList<OverlayDot>(p.targets.size)
        var arrow: Float? = null
        val rT = rwd.transpose()
        for (t in p.targets) {
            val dd = rT * targetDirs[t.index]
            val fwd = -dd.z
            val kind = when {
                t.index in capturedSet -> OverlayDot.CAPTURED
                t.index == nextIdx -> OverlayDot.NEXT
                else -> OverlayDot.REMAINING
            }
            var onScreen = false
            if (fwd > 0.05) {
                val sx = (dd.x / fwd / tanX).toFloat()
                val sy = (-dd.y / fwd / tanY).toFloat()
                if (abs(sx) <= 1.15f && abs(sy) <= 1.15f) {
                    dots += OverlayDot(sx, sy, kind)
                    onScreen = abs(sx) <= 0.9f && abs(sy) <= 0.9f
                }
            }
            if (kind == OverlayDot.NEXT && !onScreen) {
                val ax = dd.x
                val ay = -dd.y
                arrow = if (abs(ax) < 1e-6 && abs(ay) < 1e-6) 0f else atan2(ay, ax).toFloat()
            }
        }

        // roll / upright check
        val up = Vec3(0.0, 0.0, 1.0)
        val proj = up - camAxis * up.dot(camAxis)
        val xw = rwd.col(0)
        val yw = rwd.col(1)
        var rollErr = 0.0
        var hudRot = 0f
        if (proj.norm() > 0.25) {
            val u = proj.normalized()
            rollErr = if (mode == CaptureMode.PORTRAIT) Math.toDegrees(yw.angleTo(u))
            else Math.toDegrees(minOf(xw.angleTo(u), (-xw).angleTo(u)))
            if (mode == CaptureMode.LANDSCAPE) hudRot = if (xw.dot(u) > 0) 90f else -90f
        }

        // closest remaining target
        var bestIdx = -1
        var bestAng = Double.MAX_VALUE
        for (t in p.targets) {
            if (t.index in capturedSet) continue
            val a = camAxis.angleTo(targetDirs[t.index])
            if (a < bestAng) { bestAng = a; bestIdx = t.index }
        }
        val tol = Math.toRadians(settings.aimTolerance.toDouble())
        val bestIsCap = bestIdx >= 0 && p.targets[bestIdx].isCap
        val rollOk = bestIsCap || rollErr < 10.0
        val aligned = bestIdx >= 0 && bestAng < tol && rollOk
        val still = tracker.angularSpeed < 0.06 && tracker.linearAccel < 0.8
        var hold = 0f
        if (aligned && still && !busy && state == EngineState.READY) {
            if (alignedSince == 0L) alignedSince = frameNanos
            hold = ((frameNanos - alignedSince) / 250_000_000.0).toFloat().coerceIn(0f, 1f)
            if (hold >= 1f) {
                alignedSince = 0L
                shoot(p.targets[bestIdx])
            }
        } else {
            alignedSince = 0L
        }

        val fun_ = settings.flavorText
        val flash = flashText?.takeIf { SystemClock.elapsedRealtime() < flashUntil }
        val hint = when {
            state == EngineState.DONE -> if (fun_) Flavor.ALL_DONE else "All done!"
            busy -> if (fun_) Flavor.SHOOTING else "Hold still…"
            flash != null -> flash
            nextIdx == null -> ""
            fun_ && tracker.angularSpeed > 1.2 -> Flavor.TOO_FAST
            aligned && !still -> if (fun_) Flavor.HOLD_STILL else "Hold still…"
            !rollOk && bestAng < tol * 3 -> when {
                fun_ -> Flavor.rollHint(mode)
                mode == CaptureMode.PORTRAIT -> "Hold the phone upright"
                else -> "Hold the phone level (landscape)"
            }
            else -> {
                val nd = targetDirs[nextIdx]
                val dy = Math.toDegrees(Geometry.wrapPi(Geometry.yawOf(nd) - Geometry.yawOf(camAxis)))
                val dp = Math.toDegrees(Geometry.pitchOf(nd) - Geometry.pitchOf(camAxis))
                val t = p.targets[nextIdx]
                val lost = if (fun_ && !t.isCap && abs(dy) > 100) Flavor.LOST else ""
                lost + when {
                    t.isCap && t.pitchDeg > 0 -> "Point straight up"
                    t.isCap -> "Point straight down"
                    abs(dy) > abs(dp) && abs(dy) > 4 -> if (dy > 0) "Turn right ${abs(dy).toInt()}°" else "Turn left ${abs(dy).toInt()}°"
                    abs(dp) > 4 -> if (dp > 0) "Tilt up ${abs(dp).toInt()}°" else "Tilt down ${abs(dp).toInt()}°"
                    else -> "Aim the circle at the dot"
                }
            }
        }

        return OverlayState(
            dots = dots,
            arrowAngle = arrow,
            holdProgress = hold,
            aligned = aligned,
            tooFast = aligned && !still,
            rollBad = !rollOk,
            hint = hint,
            hudRotation = hudRot,
            rollErrorDeg = rollErr.toFloat(),
        )
    }

    private fun shoot(target: Target) {
        val s = setup ?: return
        busy = true
        val name = "frame_%03d.jpg".format(frameCounter++)
        scope.launch {
            try {
                // autofocus on this view, meter it, capture with the planned ISO/shutter
                val frame = camera.takePhoto()
                if (settings.shutterSound) runCatching { sound.play(MediaActionSound.SHUTTER_CLICK) }
                // look up the attitude at the middle of the exposure
                val tMid = if (s.timestampRealtime) {
                    frame.sensorTimestampNs + frame.exposureNs / 2 + frame.rollingSkewNs / 2
                } else {
                    frame.startedRealtimeNs + frame.exposureNs / 2
                }
                val q = tracker.orientationAt(tMid) ?: tracker.latest
                val mag = tracker.latestMag
                val ok = withContext(Dispatchers.IO) { runCatching { File(sessionDir, name).writeBytes(frame.jpeg) }.isSuccess }
                if (ok && q != null) {
                    if (frames.isEmpty() && mag != null) {
                        val axis = -mag.toMat().col(2)
                        var h = Math.toDegrees(atan2(axis.x, axis.y))
                        if (h < 0) h += 360.0
                        headingDeg = h
                    }
                    frames += FrameMeta(
                        name, target.index, q.w, q.x, q.y, q.z, frame.exposureNs, frame.iso, frame.sensorTimestampNs,
                        frame.focusDiopters
                    )
                    captured += target.index
                    shotCounter++
                    persist(SessionStore.STATUS_CAPTURED)
                    if (captured.size >= totalTargets) state = EngineState.DONE
                } else {
                    flash("Could not save the photo – try again")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("CaptureEngine", "photo failed", e)
                flash("Photo failed – aim again (${e.message})")
            } finally {
                busy = false
            }
        }
    }

    private fun flash(text: String) {
        flashText = text
        flashUntil = SystemClock.elapsedRealtime() + 2500
    }

    fun undoLast() {
        if (busy || frames.isEmpty()) return
        val last = frames.removeAt(frames.size - 1)
        File(sessionDir, last.file).delete()
        captured.remove(last.target)
        if (state == EngineState.DONE) state = EngineState.READY
        flashText = if (settings.flavorText) Flavor.UNDO else "Last photo removed"
        flashUntil = SystemClock.elapsedRealtime() + 1800
        persist(SessionStore.STATUS_CAPTURED)
    }

    /** Writes session.json (also called after every shot, so a crash never loses a capture). */
    fun persist(status: String): SessionData? {
        val s = setup ?: return null
        val data = SessionData(
            id = sessionId,
            createdAt = createdAt,
            mode = mode.name,
            sensorOrientation = s.sensorOrientation,
            imageWidth = s.jpegSize.width,
            imageHeight = s.jpegSize.height,
            fx = s.fxPx,
            cx = (s.jpegSize.width - 1) / 2.0,
            cy = (s.jpegSize.height - 1) / 2.0,
            k1 = s.k1,
            k2 = s.k2,
            focalMm = s.focalMm,
            headingDeg = headingDeg,
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            frames = frames.toList(),
            status = status,
            panoId = null,
        )
        runCatching { SessionStore.save(appContext, data) }
        return data
    }

    fun discard() {
        SessionStore.delete(appContext, sessionId)
    }
}
