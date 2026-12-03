package dev.sphere360.app.stitch

import android.app.ActivityManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import dev.sphere360.app.data.DeviceProfile
import dev.sphere360.app.data.SessionData
import dev.sphere360.app.data.SessionStore
import dev.sphere360.app.math.Geometry
import dev.sphere360.app.math.Mat3
import dev.sphere360.app.math.Quat
import dev.sphere360.app.math.Vec3
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device 360° stitcher.
 *
 *  1. SIFT features on every frame (parallel).
 *  2. Sensor-guided pair matching + 2-point rotation RANSAC.
 *  3. Bundle adjustment of all rotations + focal + k1 (+ a tiny per-photo focal scale, because refocusing
 *     every photo "breathes" the lens), tied to the gyro attitudes.
 *  4. Photometry: every photo is converted back to linear light and divided by its own exposure
 *     (shutter × ISO), so photos exposed for the sky and for the ground agree; residual gains are solved
 *     on the overlaps, ignoring clipped and black pixels.
 *  5. Seams: every output pixel comes from the frame whose optical axis is closest (Voronoi on the
 *     sphere), unless that frame is blown out / black there and another one is well exposed.
 *  6. Multi-band (Laplacian pyramid) blending in linear light with true 360° wrap-around.
 *  7. Push-pull filling of anything uncovered, one global tone mapping (local-contrast preserving), JPEG
 *     encode with Photo Sphere XMP + EXIF.
 */
class Stitcher(
    private val ctx: Context,
    /** Lower memory and fewer threads – used for a retry after a failed attempt. */
    private val safeMode: Boolean = false,
    private val onProgress: (Float, String) -> Unit,
) {
    data class Output(val panoFile: File, val thumbFile: File, val width: Int, val height: Int, val report: String)

    private class Footprint(val xa: Int, val xb: Int, val ya: Int, val yb: Int, val pole: Boolean)

    private class Photometry(
        /** Per frame, per channel (BGR) multiplier on linear values: exposure normalisation × gain. */
        val mult: Array<DoubleArray>,
        /** Per frame seam quality on the GW×GH grid (255 = well exposed, 0 = clipped). */
        val quality: Array<ByteArray>,
        /** Low-resolution HDR reference panorama, CV_32FC3 linear, GH × (GW + 2·REF_PAD) with wrapped columns. */
        val ref: Mat,
    )

    private val log = StringBuilder()
    private fun note(s: String) { log.append(s).append('\n'); Log.i(TAG, s) }

    /** sRGB -> linear light, scaled to 0..255. */
    private val linLut = FloatArray(256) { i ->
        val v = i / 255.0
        (if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)).toFloat() * 255f
    }

    suspend fun stitch(session: SessionData, outDir: File, outWidthReq: Int, jpegQuality: Int): Output =
        withContext(Dispatchers.Default) {
            val t0 = System.currentTimeMillis()
            val threads = if (safeMode) min(2, DeviceProfile.workerThreads) else DeviceProfile.workerThreads
            Core.setNumThreads(threads)
            val dir = SessionStore.dir(ctx, session.id)
            val frames = session.frames.filter { File(dir, it.file).exists() }
            require(frames.size >= 4) { "Not enough photos (${frames.size})" }
            val n = frames.size
            val paths = frames.map { File(dir, it.file).absolutePath }

            // ---------------------------------------------------------------- camera geometry
            var w = session.imageWidth
            var h = session.imageHeight
            var orient = session.sensorOrientation
            var fx = session.fx
            val bo = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(paths[0], bo)
            if (bo.outWidth > 0 && bo.outHeight > 0) {
                if ((bo.outWidth > bo.outHeight) != (w > h)) orient = 0 // the HAL already rotated the pixels upright
                fx *= max(bo.outWidth, bo.outHeight).toDouble() / max(w, h)
                w = bo.outWidth; h = bo.outHeight
            }
            val cam0 = CamModel(w, h, fx, (w - 1) / 2.0, (h - 1) / 2.0, session.k1, session.k2)
            val rdc = Geometry.deviceFromCamera(orient)
            val priors = Array(n) { k ->
                val f = frames[k]
                Quat.fromMat(Quat(f.qw, f.qx, f.qy, f.qz).normalized().toMat() * rdc)
            }
            val fovLong = Math.toDegrees(2 * atan(max(w, h) / 2.0 / fx))
            note("Frames: $n  ${w}x$h  f=${"%.1f".format(fx)}px  FOV ${"%.1f".format(fovLong)}°  orient=$orient" +
                if (safeMode) "  [safe mode]" else "")

            // focus breathing: image distance ≈ f·(1 + f·D) for focus distance D (diopters), relative to the median
            val focalM = session.focalMm / 1000.0
            val diop = DoubleArray(n) { frames[it].focusDiopters.toDouble().coerceIn(0.0, 20.0) }
            val medD = median(diop)
            val scalePriors = DoubleArray(n) { k ->
                if (focalM > 0) ln((1 + focalM * diop[k]) / (1 + focalM * medD)).coerceIn(-0.02, 0.02) else 0.0
            }

            // exposure of every photo (shutter × ISO) relative to the median one
            val expo = DoubleArray(n) { frames[it].exposureNs.toDouble() * frames[it].iso }
            val norm = if (expo.all { it > 0 }) {
                val eRef = median(expo)
                DoubleArray(n) { (eRef / expo[it]).coerceIn(1.0 / 64, 64.0) }
            } else DoubleArray(n) { 1.0 }
            val spread = ln(norm.max() / norm.min()) / ln(2.0)
            note("Exposure spread ${"%.1f".format(spread)} stops, focus ${"%.2f".format(diop.min())}..${"%.2f".format(diop.max())} D")

            // ---------------------------------------------------------------- 1. features
            onProgress(0.02f, "Finding features")
            val feats = arrayOfNulls<FrameFeatures>(n)
            val done = AtomicInteger(0)
            val sem = Semaphore(if (safeMode) 2 else 3)
            coroutineScope {
                (0 until n).map { k ->
                    async {
                        sem.withPermit {
                            coroutineContext.ensureActive()
                            val ff = FeatureExtractor.extract(paths[k], w, h)
                            ff.computeRays(cam0)
                            feats[k] = ff
                            onProgress(0.02f + 0.30f * done.incrementAndGet() / n, "Finding features")
                        }
                    }
                }.awaitAll()
            }
            note("Features per frame: " + feats.joinToString(",") { (it?.n ?: 0).toString() })

            // ---------------------------------------------------------------- 2. matching
            onProgress(0.33f, "Matching neighbours")
            val axes = priors.map { it.toMat().col(2) }
            val maxPairAngle = Math.toRadians(fovLong * 0.95)
            val pairs = ArrayList<Pair<Int, Int>>()
            for (i in 0 until n) for (j in i + 1 until n) if (axes[i].angleTo(axes[j]) < maxPairAngle) pairs += i to j
            val priorMats = priors.map { it.toMat() }
            val pairDone = AtomicInteger(0)
            val pairSem = Semaphore(threads)
            val matches: List<PairMatch> = coroutineScope {
                pairs.map { (i, j) ->
                    async {
                        pairSem.withPermit {
                            coroutineContext.ensureActive()
                            val r = runCatching {
                                PairMatcher.match(i, j, feats[i]!!, feats[j]!!, priorMats[i], priorMats[j], cam0)
                            }.getOrNull()
                            onProgress(0.33f + 0.17f * pairDone.incrementAndGet() / pairs.size, "Matching neighbours")
                            r
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            for (k in 0 until n) feats[k] = null // free descriptors before the memory-heavy part
            note("Pairs tested ${pairs.size}, verified ${matches.size}, matches ${matches.sumOf { it.count }}")

            // ---------------------------------------------------------------- 3. bundle adjustment
            onProgress(0.51f, "Optimising camera poses")
            var baMatches = ArrayList<BundleAdjuster.Match>()
            matches.forEachIndexed { pi, pm ->
                for (k in 0 until pm.count) {
                    baMatches += BundleAdjuster.Match(
                        pm.i, pm.j,
                        pm.pts[k * 4].toDouble(), pm.pts[k * 4 + 1].toDouble(),
                        pm.pts[k * 4 + 2].toDouble(), pm.pts[k * 4 + 3].toDouble(), pi
                    )
                }
            }
            val refine = baMatches.size > 400
            fun newBa(refineK: Boolean) = BundleAdjuster(
                n, priors, cam0, refineIntrinsics = refineK, scalePriors = if (refineK) scalePriors else null
            )
            var ba = newBa(refine)
            if (baMatches.isNotEmpty()) {
                ba.solve(baMatches)
                for (round in 0 until 2) {
                    val bad = ba.pairRms(baMatches).filter { it.value > 4.0 }.keys
                    if (bad.isEmpty()) break
                    note("Dropping ${bad.size} inconsistent pair(s)")
                    baMatches = ArrayList(baMatches.filter { it.pair !in bad })
                    ba = newBa(refine)
                    if (baMatches.isNotEmpty()) ba.solve(baMatches)
                }
                if (refine && abs(ln(ba.camera.f / cam0.f)) > 0.12) {
                    note("Focal estimate implausible (${"%.0f".format(ba.camera.f)}px) – keeping metadata focal")
                    ba = newBa(false)
                    ba.solve(baMatches)
                }
            }
            val cam = ba.camera
            val cams = Array(n) { ba.cameraFor(it) }
            val rots = ba.rotations
            note("BA: ${baMatches.size} matches, RMS ${"%.2f".format(ba.finalRmsPx)} px, f=${"%.1f".format(cam.f)} k1=${"%.4f".format(cam.k1)}, iters ${ba.iterationsRun}")
            if (refine) note("Focus breathing scales (‰): " + ba.scales.joinToString(",") { "%.1f".format(it * 1000) })
            val unmatched = (0 until n).filter { k -> baMatches.none { it.i == k || it.j == k } }
            if (unmatched.isNotEmpty()) note("Frames placed by sensors only (no texture to match): $unmatched")

            // pano frame: longitude 0 = first frame's optical axis
            val yaw0 = Geometry.yawOf(rots[0].toMat().col(2))
            val rz = Mat3.rotZ(yaw0)
            val rpc = Array(n) { rz * rots[it].toMat() }          // pano <- camera
            val rcp = Array(n) { rpc[it].transpose().m }          // camera <- pano, row-major

            // ---------------------------------------------------------------- output geometry
            val outWidth = memoryAwareWidth(outWidthReq)
            val levels = floor(ln(outWidth / 64.0) / ln(2.0)).toInt().coerceIn(5, 8)
            val align = 1 shl levels
            val outW = (outWidth / (2 * align)) * 2 * align
            val outH = outW / 2
            val foot = Array(n) { footprint(rpc[it], cams[it], outW, outH, align) }
            var pad = 0
            for (fp in foot) if (!fp.pole) pad = max(pad, max(-fp.xa, fp.xb - outW))
            pad = alignUp(pad, align)
            note("Output ${outW}x$outH, $levels bands, wrap pad $pad")

            // ---------------------------------------------------------------- 4. photometry
            onProgress(0.55f, "Balancing exposure")
            val photo = computePhotometry(paths, rcp, cams, pairs, norm)
            note("Multipliers (G): " + photo.mult.joinToString(",") { "%.3f".format(it[1]) })

            // ---------------------------------------------------------------- 5. seams
            onProgress(0.60f, "Computing seams")
            val labels = computeLabels(rcp, cams, foot, outW, outH, photo.quality)

            // ---------------------------------------------------------------- 6. multi-band blending
            val canvasW = outW + 2 * pad
            val acc = ArrayList<Mat>()
            val wsum = ArrayList<Mat>()
            for (k in 0..levels) {
                acc += Mat.zeros(outH shr k, canvasW shr k, CvType.CV_32FC3)
                wsum += Mat.zeros(outH shr k, canvasW shr k, CvType.CV_32FC1)
            }
            val lutMat = Mat(1, 256, CvType.CV_32FC1)
            lutMat.put(0, 0, linLut)
            val outPxPerRad = outW / (2 * PI)
            for (k in 0 until n) {
                coroutineContext.ensureActive()
                onProgress(0.62f + 0.28f * k / n, "Blending photo ${k + 1} of $n")
                val srcScale = min(1.0, outPxPerRad / cams[k].f * 1.1)
                blendFrame(k, paths[k], rcp[k], cams[k], foot[k], labels, outW, outH, pad, levels, srcScale,
                    photo.mult[k], lutMat, photo.ref, acc, wsum)
            }
            lutMat.release()
            photo.ref.release()

            // ---------------------------------------------------------------- fold wrap pads, normalise, collapse
            onProgress(0.91f, "Merging bands")
            var holeMask: Mat? = null
            val mains = ArrayList<Mat>()
            for (k in 0..levels) {
                val pk = pad shr k
                val wk = outW shr k
                if (pk > 0) {
                    foldPads(acc[k], pk, wk)
                    foldPads(wsum[k], pk, wk)
                }
                val main = acc[k].colRange(pk, pk + wk)
                val wm = wsum[k].colRange(pk, pk + wk)
                if (k == 0) {
                    val hm = Mat()
                    Core.compare(wm, Scalar(1e-4), hm, Core.CMP_LT)
                    holeMask = hm
                }
                val hk = outH shr k
                var r0 = 0
                while (r0 < hk) {
                    val r1 = min(hk, r0 + 512)
                    val a = main.rowRange(r0, r1)
                    val ww = wm.rowRange(r0, r1)
                    val wmax = Mat()
                    Core.max(ww, Scalar(1e-6), wmax)
                    val w3 = Pyramids.merge3(wmax)
                    Core.divide(a, w3, a)
                    wmax.release(); w3.release(); a.release(); ww.release()
                    r0 = r1
                }
                wm.release()
                wsum[k].release()
                mains += main
            }
            var cur = mains[levels]
            for (k in levels - 1 downTo 0) {
                val padded = Mat()
                Core.copyMakeBorder(cur, padded, 0, 0, 4, 4, Core.BORDER_WRAP)
                val up = Mat()
                Imgproc.pyrUp(padded, up, Size(padded.cols() * 2.0, padded.rows() * 2.0))
                padded.release()
                val upCrop = up.colRange(8, 8 + (outW shr k))
                Core.add(upCrop, mains[k], mains[k])
                upCrop.release(); up.release()
                mains[k + 1].release()
                acc[k + 1].release()
                cur = mains[k]
            }

            // ---------------------------------------------------------------- 7. holes, tone mapping
            holeMask?.let { hm ->
                val holes = Core.countNonZero(hm)
                if (holes > 0) {
                    note("Filling $holes uncovered pixels (${"%.2f".format(100.0 * holes / (outW.toLong() * outH))} %)")
                    fillHoles(cur, hm)
                }
                hm.release()
            }
            onProgress(0.95f, "Tone mapping")
            val result = toneMap(cur, outW, outH)
            mains[0].release()
            acc[0].release()

            // ---------------------------------------------------------------- encode
            onProgress(0.97f, "Saving")
            outDir.mkdirs()
            val params = MatOfInt(
                Imgcodecs.IMWRITE_JPEG_QUALITY, jpegQuality.coerceIn(70, 100),
                3, 1,                 // IMWRITE_JPEG_OPTIMIZE
                7, 0x111111           // IMWRITE_JPEG_SAMPLING_FACTOR = 4:4:4 (no chroma subsampling)
            )
            val buf = MatOfByte()
            check(Imgcodecs.imencode(".jpg", result, buf, params)) { "JPEG encoding failed" }
            val captureMillis = session.createdAt
            val bytes = JpegMeta.inject(
                buf.toArray(),
                JpegMeta.exifSegment(outW, outH, captureMillis, Build.MANUFACTURER, Build.MODEL),
                JpegMeta.photoSphereXmp(outW, outH, n, session.headingDeg, captureMillis)
            )
            buf.release()
            val panoFile = File(outDir, "pano.jpg")
            val tmp = File(outDir, "pano.jpg.tmp")
            tmp.writeBytes(bytes)
            tmp.renameTo(panoFile)

            val thumb = Mat()
            Imgproc.resize(result, thumb, Size(1024.0, 512.0), 0.0, 0.0, Imgproc.INTER_AREA)
            val tb = MatOfByte()
            Imgcodecs.imencode(".jpg", thumb, tb, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 88))
            val thumbFile = File(outDir, "thumb.jpg")
            thumbFile.writeBytes(tb.toArray())
            thumb.release(); tb.release(); result.release()

            note("Done in ${(System.currentTimeMillis() - t0) / 1000}s")
            onProgress(1f, "Done")
            Output(panoFile, thumbFile, outW, outH, log.toString())
        }

    // ==================================================================== helpers

    private fun alignUp(v: Int, a: Int) = ((v + a - 1) / a) * a
    private fun alignDown(v: Int, a: Int) = Math.floorDiv(v, a) * a
    private fun mod(v: Int, m: Int) = ((v % m) + m) % m

    private fun median(a: DoubleArray): Double {
        if (a.isEmpty()) return 0.0
        val s = a.sortedArray()
        return if (s.size % 2 == 1) s[s.size / 2] else 0.5 * (s[s.size / 2 - 1] + s[s.size / 2])
    }

    /**
     * Requested width, reduced if the phone does not have the free memory for it. Blending needs about
     * 45 bytes per output pixel at the peak (float pyramids + the widest frame + the 8-bit result).
     */
    private fun memoryAwareWidth(req: Int): Int {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return req
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        if (mi.availMem <= 0) return req
        val budget = mi.availMem * (if (safeMode) 0.45 else 0.6)
        var wReq = req
        while (wReq > 4096 && wReq.toDouble() * (wReq / 2) * 45.0 > budget) wReq -= 1024
        if (wReq != req) note("Free memory ${mi.availMem shr 20} MB – output width $req -> $wReq")
        return wReq
    }

    /** Longitude/latitude extent of a frame in output pixels (x may extend past 0..W for wrap-around). */
    private fun footprint(rpc: Mat3, cam: CamModel, outW: Int, outH: Int, align: Int): Footprint {
        val rcp = rpc.transpose()
        val tmp = DoubleArray(2)
        fun poleVisible(z: Double): Boolean {
            val c = rcp * Vec3(0.0, 0.0, z)
            return cam.project(c.x, c.y, c.z, tmp) && tmp[0] in 0.0..(cam.width - 1.0) && tmp[1] in 0.0..(cam.height - 1.0)
        }
        val north = poleVisible(1.0)
        val south = poleVisible(-1.0)
        val axis = rpc.col(2)
        val lc = atan2(axis.x, axis.y)
        var lMin = 0.0; var lMax = 0.0
        var pMin = 10.0; var pMax = -10.0
        val steps = 96
        fun sample(u: Double, v: Double) {
            val d = rpc * cam.pixelToRay(u, v)
            val l = Geometry.wrapPi(atan2(d.x, d.y) - lc)
            val p = asin((d.z / d.norm()).coerceIn(-1.0, 1.0))
            lMin = min(lMin, l); lMax = max(lMax, l)
            pMin = min(pMin, p); pMax = max(pMax, p)
        }
        for (s in 0..steps) {
            val t = s.toDouble() / steps
            sample(t * (cam.width - 1), 0.0)
            sample(t * (cam.width - 1), cam.height - 1.0)
            sample(0.0, t * (cam.height - 1))
            sample(cam.width - 1.0, t * (cam.height - 1))
        }
        if (north) pMax = PI / 2
        if (south) pMin = -PI / 2
        val ya = alignDown((floor((0.5 - pMax / PI) * outH).toInt() - 4).coerceAtLeast(0), align)
        val yb = alignUp((ceil((0.5 - pMin / PI) * outH).toInt() + 4).coerceAtMost(outH), align).coerceAtMost(outH)
        if (north || south) {
            val p = 2 * align
            return Footprint(-p, outW + p, ya, yb, true)
        }
        val xa = floor(((lc + lMin) / (2 * PI) + 0.5) * outW).toInt() - 4
        val xb = ceil(((lc + lMax) / (2 * PI) + 0.5) * outW).toInt() + 4
        return Footprint(alignDown(xa, align), alignUp(xb, align), ya, yb, false)
    }

    /** 0..1: how trustworthy an 8-bit value (max over channels) is – 0 when blown out, low when nearly black. */
    private fun exposureQuality(v: Int): Float = when {
        v >= CLIP_HI -> 0f
        v > 235 -> (CLIP_HI - v) / (CLIP_HI - 235f)
        v < 20 -> 0.4f + 0.6f * v / 20f
        else -> 1f
    }

    /**
     * Exposure normalisation, gain compensation (OpenCV GainCompensator model, solved on linear light and
     * ignoring clipped / black pixels), per-frame seam quality maps and a low-resolution HDR reference
     * panorama – all on a GW×GH equirectangular preview of every frame.
     */
    private suspend fun computePhotometry(
        paths: List<String>, rcp: Array<DoubleArray>, cams: Array<CamModel>, pairs: List<Pair<Int, Int>>,
        norm: DoubleArray,
    ): Photometry {
        val n = paths.size
        val gw = GW
        val gh = GH
        val imgs = arrayOfNulls<ByteArray>(n)
        val masks = arrayOfNulls<BooleanArray>(n)
        coroutineScope {
            val sem = Semaphore(if (safeMode) 2 else 4)
            (0 until n).map { k ->
                async {
                    sem.withPermit {
                        coroutineContext.ensureActive()
                        val cam = cams[k]
                        val src = Imgcodecs.imread(paths[k], Imgcodecs.IMREAD_REDUCED_COLOR_8 or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
                        require(!src.empty()) { "Cannot read ${paths[k]}" }
                        val sx = src.cols().toDouble() / cam.width
                        val sy = src.rows().toDouble() / cam.height
                        val mx = FloatArray(gw * gh)
                        val my = FloatArray(gw * gh)
                        val mask = BooleanArray(gw * gh)
                        val r = rcp[k]
                        val tmp = DoubleArray(2)
                        val wLim = cam.width - 9.0
                        val hLim = cam.height - 9.0
                        for (y in 0 until gh) {
                            val phi = (0.5 - (y + 0.5) / gh) * PI
                            val cp = cos(phi); val sp = sin(phi)
                            for (x in 0 until gw) {
                                val lam = ((x + 0.5) / gw - 0.5) * 2 * PI
                                val dx = cp * sin(lam); val dy = cp * cos(lam); val dz = sp
                                val cx = r[0] * dx + r[1] * dy + r[2] * dz
                                val cy = r[3] * dx + r[4] * dy + r[5] * dz
                                val cz = r[6] * dx + r[7] * dy + r[8] * dz
                                val i = y * gw + x
                                if (cam.project(cx, cy, cz, tmp) && tmp[0] >= 8 && tmp[1] >= 8 && tmp[0] <= wLim && tmp[1] <= hLim) {
                                    mx[i] = ((tmp[0] + 0.5) * sx - 0.5).toFloat()
                                    my[i] = ((tmp[1] + 0.5) * sy - 0.5).toFloat()
                                    mask[i] = true
                                } else {
                                    mx[i] = -1f; my[i] = -1f
                                }
                            }
                        }
                        val mxM = Mat(gh, gw, CvType.CV_32FC1); mxM.put(0, 0, mx)
                        val myM = Mat(gh, gw, CvType.CV_32FC1); myM.put(0, 0, my)
                        val warped = Mat()
                        Imgproc.remap(src, warped, mxM, myM, Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0))
                        val bytes = ByteArray(gw * gh * 3)
                        warped.get(0, 0, bytes)
                        imgs[k] = bytes
                        masks[k] = mask
                        src.release(); mxM.release(); myM.release(); warped.release()
                    }
                }
            }.awaitAll()
        }
        val lin = linLut

        // ---- overlap statistics on exposure-normalised linear values
        val stats = HashMap<Long, DoubleArray>() // key (i,j) -> [count, mean_i(b,g,r), mean_j(b,g,r)]
        for ((i, j) in pairs) {
            val mi = masks[i]!!; val mj = masks[j]!!
            val ii = imgs[i]!!; val ij = imgs[j]!!
            var cnt = 0L
            val s = DoubleArray(6)
            for (p in 0 until gw * gh) {
                if (!mi[p] || !mj[p]) continue
                val o = p * 3
                val a0 = ii[o].toInt() and 0xFF; val a1 = ii[o + 1].toInt() and 0xFF; val a2 = ii[o + 2].toInt() and 0xFF
                val b0 = ij[o].toInt() and 0xFF; val b1 = ij[o + 1].toInt() and 0xFF; val b2 = ij[o + 2].toInt() and 0xFF
                val amax = max(a0, max(a1, a2)); val bmax = max(b0, max(b1, b2))
                if (amax >= CLIP_HI || bmax >= CLIP_HI || amax <= DARK || bmax <= DARK) continue
                cnt++
                s[0] += lin[a0]; s[1] += lin[a1]; s[2] += lin[a2]
                s[3] += lin[b0]; s[4] += lin[b1]; s[5] += lin[b2]
            }
            if (cnt > 300) {
                val ni = norm[i] / cnt; val nj = norm[j] / cnt
                stats[i * 100000L + j] = doubleArrayOf(cnt.toDouble(), s[0] * ni, s[1] * ni, s[2] * ni, s[3] * nj, s[4] * nj, s[5] * nj)
            }
        }
        val alpha = 1.0 / (10.0 * 10.0)  // sigma_N = 10 (linear, 0..255 scale)
        val beta = 1.0 / (0.1 * 0.1)     // sigma_g = 0.1
        val gains = Array(n) { DoubleArray(3) { 1.0 } }
        for (c in 0..2) {
            val a = Array(n) { DoubleArray(n) }
            val b = DoubleArray(n)
            for (k in 0 until n) a[k][k] = 1e-6
            for ((key, v) in stats) {
                val i = (key / 100000L).toInt(); val j = (key % 100000L).toInt()
                val nij = v[0] / 1000.0
                val iij = v[1 + c]; val iji = v[4 + c]
                a[i][i] += nij * (iij * iij * alpha + beta); a[i][j] -= nij * iij * iji * alpha; b[i] += nij * beta
                a[j][j] += nij * (iji * iji * alpha + beta); a[j][i] -= nij * iij * iji * alpha; b[j] += nij * beta
            }
            for (k in 0 until n) if (a[k][k] < 1e-3) { a[k][k] = 1.0; b[k] = 1.0 } // frame without overlaps
            val g = dev.sphere360.app.math.LinAlg.solve(a, b) ?: continue
            for (k in 0 until n) gains[k][c] = g[k].coerceIn(0.5, 2.0)
        }
        val mult = Array(n) { k -> DoubleArray(3) { c -> norm[k] * gains[k][c] } }

        // ---- seam quality maps and HDR reference
        val quality = Array(n) { ByteArray(gw * gh) { -1 } }
        val refAcc = FloatArray(gw * gh * 3)
        val refW = FloatArray(gw * gh)
        for (k in 0 until n) {
            val m = masks[k]!!; val im = imgs[k]!!; val q = quality[k]
            val m0 = mult[k][0].toFloat(); val m1 = mult[k][1].toFloat(); val m2 = mult[k][2].toFloat()
            for (p in 0 until gw * gh) {
                if (!m[p]) continue
                val o = p * 3
                val v0 = im[o].toInt() and 0xFF; val v1 = im[o + 1].toInt() and 0xFF; val v2 = im[o + 2].toInt() and 0xFF
                val vq = exposureQuality(max(v0, max(v1, v2)))
                q[p] = (vq * 255f + 0.5f).toInt().toByte()
                val wt = max(vq * vq, 1e-4f)
                refAcc[o] += wt * lin[v0] * m0; refAcc[o + 1] += wt * lin[v1] * m1; refAcc[o + 2] += wt * lin[v2] * m2
                refW[p] += wt
            }
            // regional quality: a blown-out sky should lose the seam with a margin, not pixel by pixel
            val qm = Mat(gh, gw, CvType.CV_8UC1)
            qm.put(0, 0, q)
            Imgproc.blur(qm, qm, Size(9.0, 9.0))
            qm.get(0, 0, q)
            qm.release()
            imgs[k] = null
        }
        val validRef = FloatArray(gw * gh)
        for (p in 0 until gw * gh) {
            val wt = refW[p]
            if (wt > 0f) {
                val o = p * 3
                refAcc[o] /= wt; refAcc[o + 1] /= wt; refAcc[o + 2] /= wt
                validRef[p] = 1f
            }
        }
        val refM = Mat(gh, gw, CvType.CV_32FC3); refM.put(0, 0, refAcc)
        val validM = Mat(gh, gw, CvType.CV_32FC1); validM.put(0, 0, validRef)
        val filled = Pyramids.pushPullFill(refM, validM) // no zeros anywhere in the reference
        refM.release(); validM.release()
        val ref = Mat()
        Core.copyMakeBorder(filled, ref, 0, 0, REF_PAD, REF_PAD, Core.BORDER_WRAP)
        filled.release()
        return Photometry(mult, quality, ref)
    }

    /**
     * Output pixel -> index of the frame that should provide it (255 = none): the frame whose optical axis is
     * angularly closest, unless it is clipped/black there and another frame is well exposed.
     */
    private suspend fun computeLabels(
        rcp: Array<DoubleArray>, cams: Array<CamModel>, foot: Array<Footprint>, outW: Int, outH: Int,
        quality: Array<ByteArray>,
    ): ByteArray {
        val labels = ByteArray(outW * outH) { -1 }
        val n = rcp.size
        val sinL = DoubleArray(outW) { sin(((it + 0.5) / outW - 0.5) * 2 * PI) }
        val cosL = DoubleArray(outW) { cos(((it + 0.5) / outW - 0.5) * 2 * PI) }
        val qx = IntArray(outW) { min(GW - 1, (it.toLong() * GW / outW).toInt()) }
        val margin = 3.0
        coroutineScope {
            val chunk = 64
            (0 until outH step chunk).map { y0 ->
                async {
                    val best = FloatArray(outW)
                    val tmp = DoubleArray(2)
                    for (y in y0 until min(outH, y0 + chunk)) {
                        java.util.Arrays.fill(best, -2f)
                        val phi = (0.5 - (y + 0.5) / outH) * PI
                        val cp = cos(phi); val sp = sin(phi)
                        val qRow = min(GH - 1, (y.toLong() * GH / outH).toInt()) * GW
                        for (k in 0 until n) {
                            val fp = foot[k]
                            if (y < fp.ya || y >= fp.yb) continue
                            val r = rcp[k]
                            val cam = cams[k]
                            val q = quality[k]
                            val uMax = cam.width - 1 - margin
                            val vMax = cam.height - 1 - margin
                            val xs = if (fp.pole) 0 else fp.xa
                            val xe = if (fp.pole) outW else fp.xb
                            for (vx in xs until xe) {
                                val x = mod(vx, outW)
                                val dx = cp * sinL[x]; val dy = cp * cosL[x]; val dz = sp
                                val cx = r[0] * dx + r[1] * dy + r[2] * dz
                                val cy = r[3] * dx + r[4] * dy + r[5] * dz
                                val cz = r[6] * dx + r[7] * dy + r[8] * dz
                                if (cz <= 0) continue
                                if (!cam.project(cx, cy, cz, tmp)) continue
                                if (tmp[0] < margin || tmp[1] < margin || tmp[0] > uMax || tmp[1] > vMax) continue
                                val qv = (q[qRow + qx[x]].toInt() and 0xFF) / 255f
                                val score = (cz / sqrt(cx * cx + cy * cy + cz * cz)).toFloat() - SEAM_PENALTY * (1f - qv)
                                if (score > best[x]) { best[x] = score; labels[y * outW + x] = k.toByte() }
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        return labels
    }

    /** Warps one frame into its region, builds its Laplacian pyramid and adds it, seam-weighted, to the accumulators. */
    private suspend fun blendFrame(
        k: Int, path: String, rcpK: DoubleArray, cam: CamModel, fp: Footprint, labels: ByteArray,
        outW: Int, outH: Int, pad: Int, levels: Int, srcScale: Double, mult: DoubleArray, lutMat: Mat, ref: Mat,
        acc: List<Mat>, wsum: List<Mat>,
    ) {
        val rw = fp.xb - fp.xa
        val rh = fp.yb - fp.ya
        if (rw <= 0 || rh <= 0) return

        // source at the resolution the output actually needs (anti-aliased)
        val flags = if (srcScale <= 0.5) Imgcodecs.IMREAD_REDUCED_COLOR_2 else Imgcodecs.IMREAD_COLOR
        var src = Imgcodecs.imread(path, flags or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        require(!src.empty()) { "Cannot read $path" }
        val targetW = max(16, (cam.width * srcScale).toInt())
        val targetH = max(16, (cam.height * srcScale).toInt())
        if (src.cols() != targetW) {
            val r = Mat()
            Imgproc.resize(src, r, Size(targetW.toDouble(), targetH.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
            src.release(); src = r
        }
        val srcW = src.cols()
        val srcH = src.rows()
        val sx = srcW.toDouble() / cam.width
        val sy = srcH.toDouble() / cam.height
        val uMax = srcW - 2.0
        val vMax = srcH - 2.0

        val mapX = Mat(rh, rw, CvType.CV_32FC1)
        val mapY = Mat(rh, rw, CvType.CV_32FC1)
        val validM = Mat(rh, rw, CvType.CV_8UC1)
        val seamM = Mat(rh, rw, CvType.CV_8UC1)
        val sinL = DoubleArray(rw) { sin(((fp.xa + it + 0.5) / outW - 0.5) * 2 * PI) }
        val cosL = DoubleArray(rw) { cos(((fp.xa + it + 0.5) / outW - 0.5) * 2 * PI) }
        val kb = k.toByte()
        coroutineScope {
            val chunk = 32
            (0 until rh step chunk).map { r0 ->
                async {
                    val rows = min(chunk, rh - r0)
                    val mx = FloatArray(rows * rw)
                    val my = FloatArray(rows * rw)
                    val va = ByteArray(rows * rw)
                    val se = ByteArray(rows * rw)
                    val tmp = DoubleArray(2)
                    val r = rcpK
                    for (ry in 0 until rows) {
                        val y = fp.ya + r0 + ry
                        val phi = (0.5 - (y + 0.5) / outH) * PI
                        val cp = cos(phi); val sp = sin(phi)
                        val lRow = y * outW
                        for (rx in 0 until rw) {
                            val i = ry * rw + rx
                            val dx = cp * sinL[rx]; val dy = cp * cosL[rx]; val dz = sp
                            val cx = r[0] * dx + r[1] * dy + r[2] * dz
                            val cy = r[3] * dx + r[4] * dy + r[5] * dz
                            val cz = r[6] * dx + r[7] * dy + r[8] * dz
                            if (cam.project(cx, cy, cz, tmp)) {
                                val u = (tmp[0] + 0.5) * sx - 0.5
                                val v = (tmp[1] + 0.5) * sy - 0.5
                                mx[i] = u.toFloat(); my[i] = v.toFloat()
                                if (u >= 1.0 && v >= 1.0 && u <= uMax && v <= vMax) {
                                    va[i] = -1
                                    if (labels[lRow + mod(fp.xa + rx, outW)] == kb) se[i] = -1
                                }
                            } else {
                                mx[i] = -10f; my[i] = -10f
                            }
                        }
                    }
                    mapX.put(r0, 0, mx); mapY.put(r0, 0, my)
                    validM.put(r0, 0, va); seamM.put(r0, 0, se)
                }
            }.awaitAll()
        }
        if (Core.countNonZero(seamM) == 0) {
            src.release(); mapX.release(); mapY.release(); validM.release(); seamM.release()
            return
        }

        val warped = Mat()
        val interp = if (safeMode) Imgproc.INTER_CUBIC else Imgproc.INTER_LANCZOS4
        Imgproc.remap(src, warped, mapX, mapY, interp, Core.BORDER_REFLECT_101)
        src.release(); mapX.release(); mapY.release()

        // Blown-out / black pixels outside this frame's own seam region would leak wrong brightness into the
        // coarse bands of the neighbouring frame (grey halos in the sky): replace them by the HDR reference.
        val okHi = Mat()
        Core.inRange(warped, Scalar(0.0, 0.0, 0.0), Scalar(CLIP_HI - 1.0, CLIP_HI - 1.0, CLIP_HI - 1.0), okHi)
        val dark = Mat()
        Core.inRange(warped, Scalar(0.0, 0.0, 0.0), Scalar(DARK.toDouble(), DARK.toDouble(), DARK.toDouble()), dark)
        val bad = Mat()
        Core.bitwise_not(okHi, bad)
        Core.bitwise_or(bad, dark, bad)
        val notSeam = Mat()
        Core.bitwise_not(seamM, notSeam)
        Core.bitwise_and(bad, notSeam, bad)
        Core.bitwise_and(bad, validM, bad)
        okHi.release(); dark.release(); notSeam.release()

        val wf = Mat()
        Core.LUT(warped, lutMat, wf) // sRGB -> linear, CV_32FC3
        warped.release()
        Core.multiply(wf, Scalar(mult[0], mult[1], mult[2]), wf)
        if (Core.countNonZero(bad) > 0) {
            val refReg = sampleRef(ref, fp, rw, rh, outW, outH)
            refReg.copyTo(wf, bad)
            refReg.release()
        }
        bad.release()

        val validF = Mat()
        validM.convertTo(validF, CvType.CV_32FC1, 1.0 / 255.0)
        validM.release()
        val filled = Pyramids.pushPullFillFast(wf, validF)
        wf.release(); validF.release()
        val seamF = Mat()
        seamM.convertTo(seamF, CvType.CV_32FC1, 1.0 / 255.0)
        seamM.release()

        // Laplacian pyramid of the frame, Gaussian pyramid of its seam mask
        var g = filled
        var m = seamF
        for (lv in 0..levels) {
            val lap: Mat
            val nextG: Mat?
            val nextM: Mat?
            if (lv < levels) {
                val down = Mat()
                Imgproc.pyrDown(g, down, Size(g.cols() / 2.0, g.rows() / 2.0))
                val up = Mat()
                Imgproc.pyrUp(down, up, g.size())
                lap = Mat()
                Core.subtract(g, up, lap)
                up.release()
                nextG = down
                val md = Mat()
                Imgproc.pyrDown(m, md, Size(m.cols() / 2.0, m.rows() / 2.0))
                nextM = md
            } else {
                lap = g
                nextG = null
                nextM = null
            }
            accumulate(lap, m, lv, fp, outW, pad, acc, wsum)
            if (lap !== g) lap.release()
            g.release()
            m.release()
            if (nextG == null) break
            g = nextG
            m = nextM!!
        }
    }

    /** The HDR reference panorama resampled onto a frame's output region (CV_32FC3, rh × rw). */
    private fun sampleRef(ref: Mat, fp: Footprint, rw: Int, rh: Int, outW: Int, outH: Int): Mat {
        val rowX = FloatArray(rw) { rx -> ((mod(fp.xa + rx, outW) + 0.5) * GW / outW - 0.5 + REF_PAD).toFloat() }
        val colY = FloatArray(rh) { ry -> ((fp.ya + ry + 0.5) * GH / outH - 0.5).toFloat() }
        val mx = Mat(1, rw, CvType.CV_32FC1); mx.put(0, 0, rowX)
        val my = Mat(rh, 1, CvType.CV_32FC1); my.put(0, 0, colY)
        val mapX = Mat()
        Core.repeat(mx, rh, 1, mapX)
        val mapY = Mat()
        Core.repeat(my, 1, rw, mapY)
        val out = Mat()
        Imgproc.remap(ref, out, mapX, mapY, Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
        mx.release(); my.release(); mapX.release(); mapY.release()
        return out
    }

    private fun accumulate(lap: Mat, mask: Mat, lv: Int, fp: Footprint, outW: Int, pad: Int, acc: List<Mat>, wsum: List<Mat>) {
        val src: Mat
        val msk: Mat
        val canvasX: Int
        if (fp.pole) {
            // the pole frame's virtual region is wider than 360°: crop to exactly one turn
            val c0 = (-fp.xa) shr lv
            val wl = outW shr lv
            src = lap.colRange(c0, c0 + wl)
            msk = mask.colRange(c0, c0 + wl)
            canvasX = pad shr lv
        } else {
            src = lap
            msk = mask
            canvasX = (fp.xa + pad) shr lv
        }
        val y = fp.ya shr lv
        val roiA = acc[lv].submat(y, y + src.rows(), canvasX, canvasX + src.cols())
        val roiW = wsum[lv].submat(y, y + src.rows(), canvasX, canvasX + src.cols())
        val m3 = Pyramids.merge3(msk)
        val prod = Mat()
        Core.multiply(src, m3, prod)
        Core.add(roiA, prod, roiA)
        Core.add(roiW, msk, roiW)
        m3.release(); prod.release(); roiA.release(); roiW.release()
        if (fp.pole) { src.release(); msk.release() } // headers only; the pyramids are released by the caller
    }

    /** Adds the wrap-around padding columns onto the columns they represent (canvas = [pad | W | pad]). */
    private fun foldPads(m: Mat, pk: Int, wk: Int) {
        val leftPad = m.colRange(0, pk)                 // longitudes just below -180° == canonical [wk-pk, wk)
        val leftTarget = m.colRange(wk, wk + pk)
        Core.add(leftTarget, leftPad, leftTarget)
        val rightPad = m.colRange(pk + wk, 2 * pk + wk) // longitudes just above +180° == canonical [0, pk)
        val rightTarget = m.colRange(pk, 2 * pk)
        Core.add(rightTarget, rightPad, rightTarget)
        leftPad.release(); leftTarget.release(); rightPad.release(); rightTarget.release()
    }

    /** Push-pull fill of uncovered pixels of the linear float panorama, restricted to the rows with holes. */
    private fun fillHoles(img: Mat, hole: Mat) {
        val rows = img.rows()
        val cols = img.cols()
        val rowHas = BooleanArray(rows)
        val line = ByteArray(cols)
        for (y in 0 until rows) {
            hole.get(y, 0, line)
            rowHas[y] = line.any { it.toInt() != 0 }
        }
        val first = rowHas.indexOfFirst { it }
        val last = rowHas.indexOfLast { it }
        if (first < 0) return
        val y0 = max(0, first - 96)
        val y1 = min(rows, last + 97)
        val band = img.rowRange(y0, y1)
        val hb = hole.rowRange(y0, y1)
        val validF = Mat()
        val inv = Mat()
        Core.bitwise_not(hb, inv)
        inv.convertTo(validF, CvType.CV_32FC1, 1.0 / 255.0)
        val filled = Pyramids.pushPullFill(band, validF)
        filled.copyTo(band, hb)
        validF.release(); inv.release(); filled.release()
        band.release(); hb.release()
    }

    /**
     * Linear HDR panorama (0..255 = scene white at the median exposure, may exceed 255) -> 8-bit sRGB.
     *
     * Luminance is split into a base layer (edge-preserving blur of log luminance) and detail; only the base
     * is compressed, so a bright sky and a dark ground both end up in range without flattening textures.
     * The median brightness is kept as captured (clamped to a sensible range) and the brightest 1 % lands
     * just below white.
     */
    private fun toneMap(lin: Mat, outW: Int, outH: Int): Mat {
        val lw = 512
        val lh = 256
        val small = Mat()
        Imgproc.resize(lin, small, Size(lw.toDouble(), lh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val ch = ArrayList<Mat>()
        Core.split(small, ch)
        small.release()
        val lum = Mat()
        Core.addWeighted(ch[0], 0.0722 / 255.0, ch[1], 0.7152 / 255.0, 0.0, lum)
        Core.scaleAdd(ch[2], 0.2126 / 255.0, lum, lum)
        ch.forEach { it.release() }
        Core.max(lum, Scalar(1e-5), lum)
        Core.log(lum, lum)
        val wrapPad = 32
        val padded = Mat()
        Core.copyMakeBorder(lum, padded, 0, 0, wrapPad, wrapPad, Core.BORDER_WRAP)
        lum.release()
        val bf = Mat()
        Imgproc.bilateralFilter(padded, bf, -1, 0.9, 8.0)
        padded.release()
        val base = bf.colRange(wrapPad, wrapPad + lw).clone()
        bf.release()
        val bv = FloatArray(lw * lh)
        base.get(0, 0, bv)

        // latitude-weighted percentiles (the equirectangular grid over-represents the poles)
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (v in bv) { lo = min(lo, v); hi = max(hi, v) }
        val bins = 2048
        val hist = DoubleArray(bins)
        val span = max(1e-6f, hi - lo)
        var total = 0.0
        for (y in 0 until lh) {
            val wt = cos((0.5 - (y + 0.5) / lh) * PI)
            for (x in 0 until lw) {
                val b = (((bv[y * lw + x] - lo) / span) * (bins - 1)).toInt().coerceIn(0, bins - 1)
                hist[b] += wt
                total += wt
            }
        }
        fun pct(p: Double): Double {
            var cum = 0.0
            val target = p * total
            for (b in 0 until bins) {
                cum += hist[b]
                if (cum >= target) return lo + (b + 0.5) / (bins - 1) * span
            }
            return hi.toDouble()
        }
        val p1 = pct(0.01)
        val p50 = pct(0.50)
        val p99 = pct(0.99)
        val range = max(1e-3, p99 - p1)
        var c = min(1.0, ln(60.0) / range)
        val mT = p50.coerceIn(ln(0.10), ln(0.22))
        val top = ln(0.92)
        if (p99 > p50 && mT + c * (p99 - p50) > top) c = ((top - mT) / (p99 - p50)).coerceIn(0.2, c)
        note("Tone map: range ${"%.1f".format(range / ln(2.0))} stops, compression ${"%.2f".format(c)}, " +
            "median ${"%.3f".format(exp(p50))} -> ${"%.3f".format(exp(mT))}")

        // gain map (low resolution): exp((c-1)(base-median) + (target-median))
        Core.subtract(base, Scalar(p50), base)
        Core.multiply(base, Scalar(c - 1.0), base)
        Core.add(base, Scalar(mT - p50), base)
        Core.exp(base, base)
        val gain = Mat()
        Core.copyMakeBorder(base, gain, 0, 0, 2, 2, Core.BORDER_WRAP)
        base.release()

        val result = Mat(outH, outW, CvType.CV_8UC3)
        val rowX = FloatArray(outW) { x -> ((x + 0.5) * lw / outW - 0.5 + 2).toFloat() }
        val mxRow = Mat(1, outW, CvType.CV_32FC1)
        mxRow.put(0, 0, rowX)
        val strip = 256
        var r0 = 0
        while (r0 < outH) {
            val r1 = min(outH, r0 + strip)
            val rows = r1 - r0
            val colY = FloatArray(rows) { ry -> ((r0 + ry + 0.5) * lh / outH - 0.5).toFloat() }
            val my = Mat(rows, 1, CvType.CV_32FC1); my.put(0, 0, colY)
            val mapX = Mat(); Core.repeat(mxRow, rows, 1, mapX)
            val mapY = Mat(); Core.repeat(my, 1, outW, mapY)
            val g = Mat()
            Imgproc.remap(gain, g, mapX, mapY, Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE)
            my.release(); mapX.release(); mapY.release()
            val g3 = Pyramids.merge3(g)
            g.release()
            val v = Mat()
            val src = lin.rowRange(r0, r1)
            Core.multiply(src, g3, v, 1.0 / 255.0)
            g3.release(); src.release()
            Core.min(v, Scalar(1.0, 1.0, 1.0), v)
            Core.max(v, Scalar(0.0, 0.0, 0.0), v)
            // linear -> sRGB
            val enc = Mat()
            Core.pow(v, 1.0 / 2.4, enc)
            Core.multiply(enc, Scalar(1.055, 1.055, 1.055), enc)
            Core.subtract(enc, Scalar(0.055, 0.055, 0.055), enc)
            val toe = Mat()
            Core.multiply(v, Scalar(12.92, 12.92, 12.92), toe)
            val toeMask = Mat()
            Core.compare(v, Scalar(0.0031308, 0.0031308, 0.0031308), toeMask, Core.CMP_LT)
            toe.copyTo(enc, toeMask)
            val dst = result.rowRange(r0, r1)
            enc.convertTo(dst, CvType.CV_8UC3, 255.0)
            v.release(); enc.release(); toe.release(); toeMask.release(); dst.release()
            r0 = r1
        }
        mxRow.release(); gain.release()
        return result
    }

    companion object {
        private const val TAG = "Stitcher"
        private const val GW = 1024
        private const val GH = 512
        private const val REF_PAD = 2
        /** 8-bit values at/above this are treated as blown out. */
        private const val CLIP_HI = 250
        /** 8-bit values at/below this (in every channel) are treated as black. */
        private const val DARK = 3
        /** How much a clipped region loses against the "closest optical axis" score (cos of angle, ~0.7..1). */
        private const val SEAM_PENALTY = 0.6f
    }
}
