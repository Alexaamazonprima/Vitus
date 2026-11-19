package dev.sphere360.app.stitch

import dev.sphere360.app.math.Mat3
import dev.sphere360.app.math.Quat
import dev.sphere360.app.math.Vec3
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.util.Random
import kotlin.math.max
import kotlin.math.sqrt

/** SIFT features of one frame, positions in full-resolution pixels, plus their unit rays. */
class FrameFeatures(
    val n: Int,
    val xs: FloatArray,
    val ys: FloatArray,
    val desc: FloatArray,
) {
    var rx = DoubleArray(0); var ry = DoubleArray(0); var rz = DoubleArray(0)

    fun computeRays(cam: CamModel) {
        rx = DoubleArray(n); ry = DoubleArray(n); rz = DoubleArray(n)
        for (k in 0 until n) {
            val r = cam.pixelToRay(xs[k].toDouble(), ys[k].toDouble())
            rx[k] = r.x; ry[k] = r.y; rz[k] = r.z
        }
    }

    fun ray(k: Int) = Vec3(rx[k], ry[k], rz[k])
}

object FeatureExtractor {
    fun extract(path: String, fullW: Int, fullH: Int, maxSide: Int = 1600, nFeatures: Int = 3000): FrameFeatures {
        var img = Imgcodecs.imread(path, Imgcodecs.IMREAD_REDUCED_GRAYSCALE_2 or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        if (img.empty()) {
            img.release()
            img = Imgcodecs.imread(path, Imgcodecs.IMREAD_GRAYSCALE or Imgcodecs.IMREAD_IGNORE_ORIENTATION)
        }
        require(!img.empty()) { "Cannot read $path" }
        val scale = maxSide.toDouble() / max(img.cols(), img.rows())
        if (scale < 1.0) {
            val r = Mat()
            Imgproc.resize(img, r, Size(), scale, scale, Imgproc.INTER_AREA)
            img.release()
            img = r
        }
        val sx = fullW.toDouble() / img.cols()
        val sy = fullH.toDouble() / img.rows()
        val sift = SIFT.create(nFeatures, 3, 0.02, 10.0, 1.6)
        val kp = MatOfKeyPoint()
        val desc = Mat()
        val noMask = Mat()
        sift.detectAndCompute(img, noMask, kp, desc)
        val arr = kp.toArray()
        val n = arr.size
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        for (k in 0 until n) {
            xs[k] = ((arr[k].pt.x + 0.5) * sx - 0.5).toFloat()
            ys[k] = ((arr[k].pt.y + 0.5) * sy - 0.5).toFloat()
        }
        val d = FloatArray(n * 128)
        if (n > 0) {
            val cont = if (desc.isContinuous) desc else desc.clone()
            cont.get(0, 0, d)
            if (cont !== desc) cont.release()
        }
        img.release(); kp.release(); desc.release(); noMask.release()
        return FrameFeatures(n, xs, ys, d)
    }
}

/** Verified correspondences between two frames: [ui, vi, uj, vj] * count in full-res pixels. */
class PairMatch(val i: Int, val j: Int, val pts: FloatArray, val count: Int, val relRotation: Quat)

object PairMatcher {
    private const val GUIDE_DEG = 6.0
    private const val PRIOR_DEG = 8.0
    private const val MIN_INLIERS = 15
    private const val MAX_KEEP = 250

    /**
     * Sensor-guided matching: only keypoints predicted (from the gyro attitude) to lie in the other frame are
     * matched, every match must land within GUIDE_DEG of its prediction, then a 2-point rotation RANSAC
     * (exact model for a camera rotating about its centre) keeps the geometrically consistent ones.
     */
    fun match(i: Int, j: Int, fi: FrameFeatures, fj: FrameFeatures, ri: Mat3, rj: Mat3, cam: CamModel): PairMatch? {
        if (fi.n < MIN_INLIERS || fj.n < MIN_INLIERS) return null
        val rji = rj.transpose() * ri // ray in camera i -> camera j
        val rij = rji.transpose()
        val tmp = DoubleArray(2)
        val padX = cam.width * 0.08
        val padY = cam.height * 0.08

        val idxA = ArrayList<Int>()
        val predA = ArrayList<Vec3>()
        for (k in 0 until fi.n) {
            val r = rji * fi.ray(k)
            if (r.z < 0.2) continue
            if (!cam.project(r.x, r.y, r.z, tmp)) continue
            if (tmp[0] < -padX || tmp[0] > cam.width + padX || tmp[1] < -padY || tmp[1] > cam.height + padY) continue
            idxA += k; predA += r
        }
        val idxB = ArrayList<Int>()
        for (k in 0 until fj.n) {
            val r = rij * fj.ray(k)
            if (r.z < 0.2) continue
            if (!cam.project(r.x, r.y, r.z, tmp)) continue
            if (tmp[0] < -padX || tmp[0] > cam.width + padX || tmp[1] < -padY || tmp[1] > cam.height + padY) continue
            idxB += k
        }
        if (idxA.size < MIN_INLIERS || idxB.size < MIN_INLIERS) return null

        val dA = subDescriptors(fi, idxA)
        val dB = subDescriptors(fj, idxB)
        val matcher = BFMatcher.create(Core.NORM_L2, false)
        val knn = ArrayList<MatOfDMatch>()
        matcher.knnMatch(dA, dB, knn, 2)
        dA.release(); dB.release()

        val guideCos = kotlin.math.cos(Math.toRadians(GUIDE_DEG))
        // best candidate per train keypoint (enforces one-to-one)
        val bestForB = HashMap<Int, Triple<Int, Int, Float>>() // b -> (a, b, dist)
        for (q in knn.indices) {
            val m = knn[q].toArray()
            knn[q].release()
            if (m.size < 2) continue
            if (m[0].distance > 0.8f * m[1].distance) continue
            val a = idxA[m[0].queryIdx]
            val b = idxB[m[0].trainIdx]
            val pred = predA[m[0].queryIdx]
            if (pred.dot(fj.ray(b)) < guideCos * pred.norm()) continue
            val prev = bestForB[b]
            if (prev == null || prev.third > m[0].distance) bestForB[b] = Triple(a, b, m[0].distance)
        }
        val cand = bestForB.values.toList()
        if (cand.size < MIN_INLIERS) return null

        val bRays = cand.map { fi.ray(it.first) }   // camera i
        val aRays = cand.map { fj.ray(it.second) }  // camera j
        val thr = 4.0 / cam.f
        val thr2 = thr * thr
        val rnd = Random((i * 7919L + j * 104729L))
        var bestInl = IntArray(0)
        val nC = cand.size
        var iterations = 600
        var it = 0
        while (it < iterations) {
            it++
            val s1 = rnd.nextInt(nC)
            var s2 = rnd.nextInt(nC)
            if (s2 == s1) s2 = (s1 + 1) % nC
            if (bRays[s1].dot(bRays[s2]) > 0.99985) continue // < ~1° apart: degenerate
            val r = Quat.fromRayPairs(listOf(aRays[s1], aRays[s2]), listOf(bRays[s1], bRays[s2])).toMat()
            val inl = inliers(r, aRays, bRays, thr2)
            if (inl.size > bestInl.size) {
                bestInl = inl
                val w = inl.size.toDouble() / nC
                val p2 = w * w
                if (p2 >= 0.999) {
                    iterations = minOf(iterations, 50)
                } else if (p2 > 1e-6) {
                    val need = (kotlin.math.ln(0.001) / kotlin.math.ln(1 - p2)).toInt() + 1
                    iterations = minOf(iterations, max(need, 50))
                }
            }
        }
        if (bestInl.size < MIN_INLIERS) return null
        // refine on all inliers, then re-select
        var rEst = Quat.fromRayPairs(bestInl.map { aRays[it] }, bestInl.map { bRays[it] })
        var inl = inliers(rEst.toMat(), aRays, bRays, thr2)
        if (inl.size >= MIN_INLIERS) {
            rEst = Quat.fromRayPairs(inl.map { aRays[it] }, inl.map { bRays[it] })
            inl = inliers(rEst.toMat(), aRays, bRays, thr2)
        }
        if (inl.size < MIN_INLIERS) return null
        // must agree with the gyro (rejects repetitive-texture false matches)
        val prior = Quat.fromMat(rji)
        if ((rEst * prior.conj()).angle() > Math.toRadians(PRIOR_DEG)) return null

        val keep = if (inl.size <= MAX_KEEP) inl.toList()
        else (0 until MAX_KEEP).map { inl[(it.toLong() * inl.size / MAX_KEEP).toInt()] }
        val pts = FloatArray(keep.size * 4)
        keep.forEachIndexed { k, c ->
            val (a, b, _) = cand[c]
            pts[k * 4] = fi.xs[a]; pts[k * 4 + 1] = fi.ys[a]
            pts[k * 4 + 2] = fj.xs[b]; pts[k * 4 + 3] = fj.ys[b]
        }
        return PairMatch(i, j, pts, keep.size, rEst)
    }

    private fun inliers(r: Mat3, a: List<Vec3>, b: List<Vec3>, thr2: Double): IntArray {
        val out = IntArray(a.size)
        var n = 0
        val m = r.m
        for (k in a.indices) {
            val bb = b[k]
            val px = m[0] * bb.x + m[1] * bb.y + m[2] * bb.z - a[k].x
            val py = m[3] * bb.x + m[4] * bb.y + m[5] * bb.z - a[k].y
            val pz = m[6] * bb.x + m[7] * bb.y + m[8] * bb.z - a[k].z
            if (px * px + py * py + pz * pz < thr2) out[n++] = k
        }
        return out.copyOf(n)
    }

    private fun subDescriptors(f: FrameFeatures, idx: List<Int>): Mat {
        val data = FloatArray(idx.size * 128)
        for ((row, k) in idx.withIndex()) System.arraycopy(f.desc, k * 128, data, row * 128, 128)
        val m = Mat(idx.size, 128, CvType.CV_32FC1)
        m.put(0, 0, data)
        return m
    }
}
