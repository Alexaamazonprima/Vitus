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
) {
    class Match(val i: Int, val j: Int, val ui: Double, val vi: Double, val uj: Double, val vj: Double, val pair: Int)

    val rotations: Array<Quat> = priors.copyOf()
    val camera: CamModel get() = cam
    var finalRmsPx = 0.0
        private set
    var iterationsRun = 0
        private set

    private val nParams = 3 * n + if (refineIntrinsics) 2 else 0
    private val idxF = 3 * n
    private val idxK = 3 * n + 1

    fun solve(matches: List<Match>, maxIter: Int = 60): Boolean {
        if (matches.isEmpty()) return false
        var lambda = 1e-3
        var cost = evaluate(matches, null, null)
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
                val newCost = evaluate(matches, trialRot, trialCam)
                if (newCost < cost) {
                    val rel = (cost - newCost) / cost
                    for (k in 0 until n) rotations[k] = trialRot[k]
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
            val e = residualPx(m, rotations, cam)
            s += e * e
        }
        finalRmsPx = sqrt(s / matches.size)
        return true
    }

    /** Angular residual of one match converted to pixels. */
    fun residualPx(m: Match, rots: Array<Quat> = rotations, c: CamModel = cam): Double {
        val a = rots[m.i].toMat() * c.pixelToRay(m.ui, m.vi)
        val b = rots[m.j].toMat() * c.pixelToRay(m.uj, m.vj)
        return (a - b).norm() * c.f
    }

    private fun huberWeight(r: Double): Double = if (r <= huberSigma) 1.0 else huberSigma / r

    private fun huberCost(r: Double): Double =
        if (r <= huberSigma) 0.5 * r * r else huberSigma * (r - 0.5 * huberSigma)

    private fun evaluate(matches: List<Match>, rotsIn: Array<Quat>?, camIn: CamModel?): Double {
        val rots = rotsIn ?: rotations
        val c = camIn ?: cam
        val mats = Array(n) { rots[it].toMat() }
        val scale = c.f / sigmaPx
        var cost = 0.0
        for (m in matches) {
            val a = mats[m.i] * c.pixelToRay(m.ui, m.vi)
            val b = mats[m.j] * c.pixelToRay(m.uj, m.vj)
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
        return cost
    }

    private val priorK1 = cam.k1

    private fun buildNormalEquations(matches: List<Match>, h: DoubleArray, g: DoubleArray) {
        val mats = Array(n) { rotations[it].toMat() }
        val scale = cam.f / sigmaPx
        val hF = 1e-4      // relative step for log-focal
        val hK = 1e-4
        val fP = cam.f * exp(hF)
        val fM = cam.f * exp(-hF)
        // per residual: 3 rows, columns: [i(3), j(3), f, k]
        val cols = IntArray(8)
        val jac = Array(3) { DoubleArray(8) }
        for (m in matches) {
            val rayA = cam.pixelToRay(m.ui, m.vi)
            val rayB = cam.pixelToRay(m.uj, m.vj)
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
            if (refineIntrinsics) {
                val dAf = (cam.pixelToRay(m.ui, m.vi, fP, cam.k1) - cam.pixelToRay(m.ui, m.vi, fM, cam.k1)) * (1.0 / (2 * hF))
                val dBf = (cam.pixelToRay(m.uj, m.vj, fP, cam.k1) - cam.pixelToRay(m.uj, m.vj, fM, cam.k1)) * (1.0 / (2 * hF))
                val dAk = (cam.pixelToRay(m.ui, m.vi, cam.f, cam.k1 + hK) - cam.pixelToRay(m.ui, m.vi, cam.f, cam.k1 - hK)) * (1.0 / (2 * hK))
                val dBk = (cam.pixelToRay(m.uj, m.vj, cam.f, cam.k1 + hK) - cam.pixelToRay(m.uj, m.vj, cam.f, cam.k1 - hK)) * (1.0 / (2 * hK))
                val jf = (mats[m.i] * dAf - mats[m.j] * dBf) * scale
                val jk = (mats[m.i] * dAk - mats[m.j] * dBk) * scale
                jac[0][6] = jf.x; jac[1][6] = jf.y; jac[2][6] = jf.z
                jac[0][7] = jk.x; jac[1][7] = jk.y; jac[2][7] = jk.z
                cols[6] = idxF; cols[7] = idxK
                nc = 8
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
    }

    private val priorF = cam.f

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
