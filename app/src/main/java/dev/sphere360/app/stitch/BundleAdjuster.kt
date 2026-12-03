package dev.sphere360.app.stitch

import dev.sphere360.app.math.LinAlg
import dev.sphere360.app.math.Mat3
import dev.sphere360.app.math.Quat
import dev.sphere360.app.math.Vec3
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Ray-based bundle adjustment for a purely rotating camera (same model as OpenCV's BundleAdjusterRay):
 * minimises |R_i·ray(p_i) − R_j·ray(p_j)| over all verified matches, jointly refining every camera
 * rotation, the shared focal length and the radial distortion k1. Each rotation is softly tied to its
 * gyro/accelerometer attitude, which keeps the horizon level and keeps frames with no texture (sky,
 * white walls) exactly where the sensors measured them. Levenberg–Marquardt with a Huber loss.
 */
class BundleAdjuster(
    private val n: Int,
    private val priors: Array<Quat>,
    private var cam: CamModel,
    private val sigmaPx: Double = 1.0,
    private val sigmaPriorRad: Double = Math.toRadians(1.5),
    private val huberSigma: Double = 3.0,
    private val refineIntrinsics: Boolean = true,
    /**
     * Per-frame log focal-length scale priors (focus breathing: refocusing every photo changes the focal
     * length by up to ~1 %). null = all frames share one focal length.
     */
    private val scalePriors: DoubleArray? = null,
    private val scaleSigma: Double = 0.003,
) {
    class Match(val i: Int, val j: Int, val ui: Double, val vi: Double, val uj: Double, val vj: Double, val pair: Int)

    val rotations: Array<Quat> = priors.copyOf()
    /** Log focal scale per frame (0 = the shared focal length). */
    val scales: DoubleArray = scalePriors?.copyOf() ?: DoubleArray(n)
    val camera: CamModel get() = cam
    var finalRmsPx = 0.0
        private set
    var iterationsRun = 0
        private set

    private val perFrame = scalePriors != null
    private val idxF = 3 * n
    private val idxK = 3 * n + 1
    private val idxS0 = 3 * n + if (refineIntrinsics) 2 else 0
    private val nParams = idxS0 + if (perFrame) n else 0
    private val priorK1 = cam.k1
    private val priorF = cam.f

    /** Camera model of frame [k] including its own focal scale. */
    fun cameraFor(k: Int): CamModel = cam.copy(f = cam.f * exp(scales[k]))

    fun solve(matches: List<Match>, maxIter: Int = 60): Boolean {
        if (matches.isEmpty()) return false
        var lambda = 1e-3
        var cost = evaluate(matches, rotations, cam, scales)
        for (iter in 0 until maxIter) {
            iterationsRun = iter + 1
            val h = DoubleArray(nParams * nParams)
            val g = DoubleArray(nParams)
            buildNormalEquations(matches, h, g)
            var improved = false
            for (attempt in 0 until 8) {
                val hd = h.copyOf()
                for (p in 0 until nParams) hd[p * nParams + p] += lambda * (h[p * nParams + p] + 1e-9)
                val neg = DoubleArray(nParams) { -g[it] }
                val delta = LinAlg.choleskySolve(hd, neg, nParams)
                if (delta == null) { lambda *= 10; continue }
                val trialRot = Array(n) { k ->
                    (Quat.exp(Vec3(delta[3 * k], delta[3 * k + 1], delta[3 * k + 2])) * rotations[k]).normalized()
                }
                val trialCam = if (refineIntrinsics) {
                    cam.copy(f = cam.f * exp(delta[idxF].coerceIn(-0.2, 0.2)), k1 = (cam.k1 + delta[idxK]).coerceIn(-0.6, 0.6))
                } else cam
                val trialS = if (perFrame) DoubleArray(n) { k -> (scales[k] + delta[idxS0 + k]).coerceIn(-0.04, 0.04) } else scales
                val newCost = evaluate(matches, trialRot, trialCam, trialS)
                if (newCost < cost) {
                    val rel = (cost - newCost) / cost
                    for (k in 0 until n) rotations[k] = trialRot[k]
                    if (perFrame) for (k in 0 until n) scales[k] = trialS[k]
                    cam = trialCam
                    cost = newCost
                    lambda = maxOf(lambda / 3, 1e-9)
                    improved = true
                    if (rel < 1e-7) return finish(matches)
                    break
                } else {
                    lambda *= 8
                }
            }
            if (!improved) break
        }
        return finish(matches)
    }

    private fun finish(matches: List<Match>): Boolean {
        var s = 0.0
        for (m in matches) {
            val e = residualPx(m)
            s += e * e
        }
        finalRmsPx = sqrt(s / matches.size)
        return true
    }

    /** Angular residual of one match converted to pixels. */
    fun residualPx(m: Match): Double {
        val a = rotations[m.i].toMat() * cam.pixelToRay(m.ui, m.vi, cam.f * exp(scales[m.i]), cam.k1)
        val b = rotations[m.j].toMat() * cam.pixelToRay(m.uj, m.vj, cam.f * exp(scales[m.j]), cam.k1)
        return (a - b).norm() * cam.f
    }

    private fun huberWeight(r: Double): Double = if (r <= huberSigma) 1.0 else huberSigma / r

    private fun huberCost(r: Double): Double =
        if (r <= huberSigma) 0.5 * r * r else huberSigma * (r - 0.5 * huberSigma)

    private fun evaluate(matches: List<Match>, rots: Array<Quat>, c: CamModel, s: DoubleArray): Double {
        val mats = Array(n) { rots[it].toMat() }
        val fk = DoubleArray(n) { c.f * exp(s[it]) }
        val scale = c.f / sigmaPx
        var cost = 0.0
        for (m in matches) {
            val a = mats[m.i] * c.pixelToRay(m.ui, m.vi, fk[m.i], c.k1)
            val b = mats[m.j] * c.pixelToRay(m.uj, m.vj, fk[m.j], c.k1)
            cost += huberCost((a - b).norm() * scale)
        }
        for (k in 0 until n) {
            val e = (rots[k] * priors[k].conj()).log() * (1.0 / sigmaPriorRad)
            cost += 0.5 * e.dot(e)
        }
        if (refineIntrinsics) {
            val ek = (c.k1 - priorK1) / 0.1
            val ef = kotlin.math.ln(c.f / priorF) / 0.15
            cost += 0.5 * ek * ek + 0.5 * ef * ef
        }
        if (perFrame) {
            val sp = scalePriors!!
            for (k in 0 until n) {
                val e = (s[k] - sp[k]) / scaleSigma
                cost += 0.5 * e * e
            }
        }
        return cost
    }

    private fun buildNormalEquations(matches: List<Match>, h: DoubleArray, g: DoubleArray) {
        val mats = Array(n) { rotations[it].toMat() }
        val fk = DoubleArray(n) { cam.f * exp(scales[it]) }
        val scale = cam.f / sigmaPx
        val hF = 1e-4      // relative step for log-focal
        val hK = 1e-4
        val eP = exp(hF)
        val eM = exp(-hF)
        val needF = refineIntrinsics || perFrame
        // per residual: 3 rows; columns: [i(3), j(3), f, k, s_i, s_j]
        val cols = IntArray(10)
        val jac = Array(3) { DoubleArray(10) }
        for (m in matches) {
            val fi = fk[m.i]
            val fj = fk[m.j]
            val rayA = cam.pixelToRay(m.ui, m.vi, fi, cam.k1)
            val rayB = cam.pixelToRay(m.uj, m.vj, fj, cam.k1)
            val a = mats[m.i] * rayA
            val b = mats[m.j] * rayB
            val r = (a - b) * scale
            val w = huberWeight(r.norm())
            val sa = Mat3.skew(a)
            val sb = Mat3.skew(b)
            for (row in 0..2) {
                for (c in 0..2) {
                    jac[row][c] = -sa[row, c] * scale
                    jac[row][3 + c] = sb[row, c] * scale
                }
            }
            var nc = 6
            for (c in 0..2) { cols[c] = 3 * m.i + c; cols[3 + c] = 3 * m.j + c }
            if (needF) {
                val dAf = (cam.pixelToRay(m.ui, m.vi, fi * eP, cam.k1) - cam.pixelToRay(m.ui, m.vi, fi * eM, cam.k1)) * (1.0 / (2 * hF))
                val dBf = (cam.pixelToRay(m.uj, m.vj, fj * eP, cam.k1) - cam.pixelToRay(m.uj, m.vj, fj * eM, cam.k1)) * (1.0 / (2 * hF))
                val ja = mats[m.i] * dAf * scale
                val jb = mats[m.j] * dBf * scale
                if (refineIntrinsics) {
                    val dAk = (cam.pixelToRay(m.ui, m.vi, fi, cam.k1 + hK) - cam.pixelToRay(m.ui, m.vi, fi, cam.k1 - hK)) * (1.0 / (2 * hK))
                    val dBk = (cam.pixelToRay(m.uj, m.vj, fj, cam.k1 + hK) - cam.pixelToRay(m.uj, m.vj, fj, cam.k1 - hK)) * (1.0 / (2 * hK))
                    val jk = (mats[m.i] * dAk - mats[m.j] * dBk) * scale
                    val jf = ja - jb
                    jac[0][nc] = jf.x; jac[1][nc] = jf.y; jac[2][nc] = jf.z; cols[nc] = idxF; nc++
                    jac[0][nc] = jk.x; jac[1][nc] = jk.y; jac[2][nc] = jk.z; cols[nc] = idxK; nc++
                }
                if (perFrame) {
                    jac[0][nc] = ja.x; jac[1][nc] = ja.y; jac[2][nc] = ja.z; cols[nc] = idxS0 + m.i; nc++
                    jac[0][nc] = -jb.x; jac[1][nc] = -jb.y; jac[2][nc] = -jb.z; cols[nc] = idxS0 + m.j; nc++
                }
            }
            val rv = doubleArrayOf(r.x, r.y, r.z)
            for (p in 0 until nc) {
                val cp = cols[p]
                var gp = 0.0
                for (row in 0..2) gp += jac[row][p] * rv[row]
                g[cp] += w * gp
                for (q in 0 until nc) {
                    val cq = cols[q]
                    var hpq = 0.0
                    for (row in 0..2) hpq += jac[row][p] * jac[row][q]
                    h[cp * nParams + cq] += w * hpq
                }
            }
        }
        // attitude priors: residual e = log(R_k R_prior^T)/sigma, d e / d delta ≈ I/sigma
        val ip = 1.0 / (sigmaPriorRad * sigmaPriorRad)
        for (k in 0 until n) {
            val e = (rotations[k] * priors[k].conj()).log()
            for (c in 0..2) {
                h[(3 * k + c) * nParams + (3 * k + c)] += ip
            }
            g[3 * k] += e.x * ip; g[3 * k + 1] += e.y * ip; g[3 * k + 2] += e.z * ip
        }
        if (refineIntrinsics) {
            val ik = 1.0 / (0.1 * 0.1)
            h[idxK * nParams + idxK] += ik
            g[idxK] += (cam.k1 - priorK1) * ik
            // weak focal prior (±15 %)
            val iF = 1.0 / (0.15 * 0.15)
            h[idxF * nParams + idxF] += iF
            g[idxF] += kotlin.math.ln(cam.f / priorF) * iF
        }
        if (perFrame) {
            val sp = scalePriors!!
            val iS = 1.0 / (scaleSigma * scaleSigma)
            for (k in 0 until n) {
                val p = idxS0 + k
                h[p * nParams + p] += iS
                g[p] += (scales[k] - sp[k]) * iS
            }
        }
    }

    /** Per-pair RMS error in pixels, used to drop a pair whose matches were wrong. */
    fun pairRms(matches: List<Match>): Map<Int, Double> {
        val acc = HashMap<Int, DoubleArray>()
        for (m in matches) {
            val e = residualPx(m)
            val a = acc.getOrPut(m.pair) { DoubleArray(2) }
            a[0] += e * e; a[1] += 1.0
        }
        return acc.mapValues { sqrt(it.value[0] / it.value[1]) }
    }

    @Suppress("unused")
    private fun isFinite(x: Double) = !x.isNaN() && abs(x) < 1e300
}
