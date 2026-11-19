package dev.sphere360.app.stitch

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
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * On-device 360° stitcher.
 *
 *  1. SIFT features on every frame (parallel).
 *  2. Sensor-guided pair matching + 2-point rotation RANSAC.
 *  3. Bundle adjustment of all rotations + focal + k1, tied to the gyro attitudes.
 *  4. Exposure (gain) compensation solved on a low-resolution equirectangular preview.
 *  5. Seam assignment: every output pixel comes from the frame whose optical axis is closest
 *     (Voronoi on the sphere – the least distorted, sharpest part of each photo).
 *  6. Multi-band (Laplacian pyramid) blending with true 360° wrap-around, frame by frame.
 *  7. Push-pull filling of anything uncovered, JPEG encode with Photo Sphere XMP + EXIF.
 */
class Stitcher(
    private val ctx: Context,
    private val onProgress: (Float, String) -> Unit,
) {
    data class Output(val panoFile: File, val thumbFile: File, val width: Int, val height: Int, val report: String)

    private class Footprint(val xa: Int, val xb: Int, val ya: Int, val yb: Int, val pole: Boolean)

    private val log = StringBuilder()
    private fun note(s: String) { log.append(s).append('\n'); Log.i(TAG, s) }

    suspend fun stitch(session: SessionData, outDir: File, outWidthReq: Int, jpegQuality: Int): Output =
        withContext(Dispatchers.Default) {
            val t0 = System.currentTimeMillis()
            Core.setNumThreads(DeviceProfile.workerThreads)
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
            note("Frames: $n  ${w}x$h  f=${"%.1f".format(fx)}px  FOV ${"%.1f".format(fovLong)}°  orient=$orient")

            // ---------------------------------------------------------------- 1. features
            onProgress(0.02f, "Finding features")
            val feats = arrayOfNulls<FrameFeatures>(n)
            val done = AtomicInteger(0)
            val sem = Semaphore(3)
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
            val pairSem = Semaphore(DeviceProfile.workerThreads)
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
            var ba = BundleAdjuster(n, priors, cam0, refineIntrinsics = refine)
            if (baMatches.isNotEmpty()) {
                ba.solve(baMatches)
                for (round in 0 until 2) {
                    val bad = ba.pairRms(baMatches).filter { it.value > 4.0 }.keys
                    if (bad.isEmpty()) break
                    note("Dropping ${bad.size} inconsistent pair(s)")
                    baMatches = ArrayList(baMatches.filter { it.pair !in bad })
                    ba = BundleAdjuster(n, priors, cam0, refineIntrinsics = refine)
                    if (baMatches.isNotEmpty()) ba.solve(baMatches)
                }
                if (refine && kotlin.math.abs(ln(ba.camera.f / cam0.f)) > 0.12) {
                    note("Focal estimate implausible (${"%.0f".format(ba.camera.f)}px) – keeping metadata focal")
                    ba = BundleAdjuster(n, priors, cam0, refineIntrinsics = false)
                    ba.solve(baMatches)
                }
            }
            val cam = ba.camera
            val rots = ba.rotations
            note("BA: ${baMatches.size} matches, RMS ${"%.2f".format(ba.finalRmsPx)} px, f=${"%.1f".format(cam.f)} k1=${"%.4f".format(cam.k1)}, iters ${ba.iterationsRun}")
            val unmatched = (0 until n).filter { k -> baMatches.none { it.i == k || it.j == k } }
            if (unmatched.isNotEmpty()) note("Frames placed by sensors only (no texture to match): $unmatched")

            // pano frame: longitude 0 = first frame's optical axis
            val yaw0 = Geometry.yawOf(rots[0].toMat().col(2))
            val rz = Mat3.rotZ(yaw0)
            val rpc = Array(n) { rz * rots[it].toMat() }          // pano <- camera
            val rcp = Array(n) { rpc[it].transpose().m }          // camera <- pano, row-major

            // ---------------------------------------------------------------- output geometry
            val levels = floor(ln(outWidthReq / 64.0) / ln(2.0)).toInt().coerceIn(5, 8)
            val align = 1 shl levels
            val outW = (outWidthReq / (2 * align)) * 2 * align
            val outH = outW / 2
            val foot = Array(n) { footprint(it, rpc[it], cam, outW, outH, align) }
            var pad = 0
            for (fp in foot) if (!fp.pole) pad = max(pad, max(-fp.xa, fp.xb - outW))
            pad = alignUp(pad, align)
            note("Output ${outW}x$outH, $levels bands, wrap pad $pad")

            // ---------------------------------------------------------------- 4. gains
            onProgress(0.55f, "Balancing exposure")
            val gains = computeGains(paths, rcp, cam, pairs)
            note("Gains (G): " + gains.joinToString(",") { "%.3f".format(it[1]) })

            // ---------------------------------------------------------------- 5. seams
            onProgress(0.60f, "Computing seams")
            val labels = computeLabels(rcp, cam, foot, outW, outH)

            // ---------------------------------------------------------------- 6. multi-band blending
            val canvasW = outW + 2 * pad
            val acc = ArrayList<Mat>()
            val wsum = ArrayList<Mat>()
            for (k in 0..levels) {
                acc += Mat.zeros(outH shr k, canvasW shr k, CvType.CV_32FC3)
                wsum += Mat.zeros(outH shr k, canvasW shr k, CvType.CV_32FC1)
            }
            val outPxPerRad = outW / (2 * PI)
            val srcScale = min(1.0, outPxPerRad / cam.f * 1.1)
            for (k in 0 until n) {
                coroutineContext.ensureActive()
                onProgress(0.62f + 0.30f * k / n, "Blending photo ${k + 1} of $n")
                blendFrame(k, paths[k], rcp[k], cam, foot[k], labels, outW, outH, pad, levels, srcScale, gains[k], acc, wsum)
            }

            // ---------------------------------------------------------------- fold wrap pads, normalise, collapse
            onProgress(0.93f, "Merging bands")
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
            val result = Mat()
            cur.convertTo(result, CvType.CV_8UC3)
            mains[0].release()
            acc[0].release()

            // ---------------------------------------------------------------- 7. holes
            holeMask?.let { hm ->
                val holes = Core.countNonZero(hm)
                if (holes > 0) {
                    note("Filling ${holes} uncovered pixels (${"%.2f".format(100.0 * holes / (outW.toLong() * outH))} %)")
                    fillHoles(result, hm)
                }
                hm.release()
            }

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

    /** Longitude/latitude extent of a frame in output pixels (x may extend past 0..W for wrap-around). */
    private fun footprint(k: Int, rpc: Mat3, cam: CamModel, outW: Int, outH: Int, align: Int): Footprint {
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

    /** Per-frame, per-channel gains so overlapping regions have equal mean brightness (OpenCV GainCompensator model). */
    private suspend fun computeGains(paths: List<String>, rcp: Array<DoubleArray>, cam: CamModel, pairs: List<Pair<Int, Int>>): Array<DoubleArray> {
        val n = paths.size
        val gw = 1024
        val gh = 512
        val imgs = arrayOfNulls<ByteArray>(n)
        val masks = arrayOfNulls<BooleanArray>(n)
        coroutineScope {
            val sem = Semaphore(4)
            (0 until n).map { k ->
                async {
                    sem.withPermit {
                        val src = Imgcodecs.imread(paths[k], Imgcodecs.IMREAD_REDUCED_COLOR_8 or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
                        require(!src.empty()) { "Cannot read ${paths[k]}" }
                        val sx = src.cols().toDouble() / cam.width
                        val sy = src.rows().toDouble() / cam.height
                        val mx = FloatArray(gw * gh)
                        val my = FloatArray(gw * gh)
                        val mask = BooleanArray(gw * gh)
                        val r = rcp[k]
                        val tmp = DoubleArray(2)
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
                                if (cam.project(cx, cy, cz, tmp) && tmp[0] >= 8 && tmp[1] >= 8 &&
                                    tmp[0] <= cam.width - 9 && tmp[1] <= cam.height - 9
                                ) {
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
        // overlap statistics
        val sumI = HashMap<Long, DoubleArray>() // key (i,j) -> [count, mean_i(b,g,r), mean_j(b,g,r)]
        for ((i, j) in pairs) {
            val mi = masks[i]!!; val mj = masks[j]!!
            val ii = imgs[i]!!; val ij = imgs[j]!!
            var cnt = 0L
            val s = DoubleArray(6)
            for (p in 0 until gw * gh) {
                if (mi[p] && mj[p]) {
                    cnt++
                    val o = p * 3
                    s[0] += (ii[o].toInt() and 0xFF); s[1] += (ii[o + 1].toInt() and 0xFF); s[2] += (ii[o + 2].toInt() and 0xFF)
                    s[3] += (ij[o].toInt() and 0xFF); s[4] += (ij[o + 1].toInt() and 0xFF); s[5] += (ij[o + 2].toInt() and 0xFF)
                }
            }
            if (cnt > 300) {
                sumI[i * 100000L + j] = doubleArrayOf(cnt.toDouble(), s[0] / cnt, s[1] / cnt, s[2] / cnt, s[3] / cnt, s[4] / cnt, s[5] / cnt)
            }
        }
        val alpha = 1.0 / (10.0 * 10.0)  // sigma_N = 10 grey levels
        val beta = 1.0 / (0.1 * 0.1)     // sigma_g = 0.1
        val gains = Array(n) { DoubleArray(3) { 1.0 } }
        for (c in 0..2) {
            val a = Array(n) { DoubleArray(n) }
            val b = DoubleArray(n)
            for (k in 0 until n) { a[k][k] = 1e-6; }
            for ((key, v) in sumI) {
                val i = (key / 100000L).toInt(); val j = (key % 100000L).toInt()
                val nij = v[0] / 1000.0
                val iij = v[1 + c]; val iji = v[4 + c]
                // equation for g_i
                a[i][i] += nij * (iij * iij * alpha + beta); a[i][j] -= nij * iij * iji * alpha; b[i] += nij * beta
                // equation for g_j
                a[j][j] += nij * (iji * iji * alpha + beta); a[j][i] -= nij * iij * iji * alpha; b[j] += nij * beta
            }
            for (k in 0 until n) if (a[k][k] < 1e-3) { a[k][k] = 1.0; b[k] = 1.0 } // frame without overlaps
            val g = dev.sphere360.app.math.LinAlg.solve(a, b) ?: continue
            for (k in 0 until n) gains[k][c] = g[k].coerceIn(0.6, 1.6)
        }
        return gains
    }

    /** Output pixel -> index of the frame whose optical axis is angularly closest (255 = none). */
    private suspend fun computeLabels(rcp: Array<DoubleArray>, cam: CamModel, foot: Array<Footprint>, outW: Int, outH: Int): ByteArray {
        val labels = ByteArray(outW * outH) { -1 }
        val n = rcp.size
        val sinL = DoubleArray(outW) { sin(((it + 0.5) / outW - 0.5) * 2 * PI) }
        val cosL = DoubleArray(outW) { cos(((it + 0.5) / outW - 0.5) * 2 * PI) }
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
                        for (k in 0 until n) {
                            val fp = foot[k]
                            if (y < fp.ya || y >= fp.yb) continue
                            val r = rcp[k]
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
                                if (tmp[0] < margin || tmp[1] < margin || tmp[0] > cam.width - 1 - margin || tmp[1] > cam.height - 1 - margin) continue
                                val score = (cz / sqrt(cx * cx + cy * cy + cz * cz)).toFloat()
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
        outW: Int, outH: Int, pad: Int, levels: Int, srcScale: Double, gain: DoubleArray,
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
        val sx = src.cols().toDouble() / cam.width
        val sy = src.rows().toDouble() / cam.height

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
                                if (u >= 1.0 && v >= 1.0 && u <= src.cols() - 2.0 && v <= src.rows() - 2.0) {
                                    va[i] = -1
                                    val x = mod(fp.xa + rx, outW)
                                    if (labels[y * outW + x] == kb) se[i] = -1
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
        Imgproc.remap(src, warped, mapX, mapY, Imgproc.INTER_LANCZOS4, Core.BORDER_REFLECT_101)
        src.release(); mapX.release(); mapY.release()
        val wf = Mat()
        warped.convertTo(wf, CvType.CV_32FC3)
        warped.release()
        Core.multiply(wf, Scalar(gain[0], gain[1], gain[2]), wf)
        val validF = Mat()
        validM.convertTo(validF, CvType.CV_32FC1, 1.0 / 255.0)
        validM.release()
        val filled = Pyramids.pushPullFill(wf, validF)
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

    /** Push-pull fill of uncovered pixels, restricted to the rows that contain holes. */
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
        val bandF = Mat()
        band.convertTo(bandF, CvType.CV_32FC3)
        val validF = Mat()
        val inv = Mat()
        Core.bitwise_not(hb, inv)
        inv.convertTo(validF, CvType.CV_32FC1, 1.0 / 255.0)
        val filled = Pyramids.pushPullFill(bandF, validF)
        val filled8 = Mat()
        filled.convertTo(filled8, CvType.CV_8UC3)
        filled8.copyTo(band, hb)
        bandF.release(); validF.release(); inv.release(); filled.release(); filled8.release()
        band.release(); hb.release()
    }

    companion object {
        private const val TAG = "Stitcher"
    }
}
