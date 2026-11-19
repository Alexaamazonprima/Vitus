package dev.sphere360.app.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    operator fun unaryMinus() = Vec3(-x, -y, -z)
    fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    fun norm() = sqrt(x * x + y * y + z * z)
    fun normalized(): Vec3 {
        val n = norm()
        return if (n < 1e-15) this else Vec3(x / n, y / n, z / n)
    }

    /** Angle between two vectors in radians. */
    fun angleTo(o: Vec3): Double {
        val c = (dot(o) / (norm() * o.norm())).coerceIn(-1.0, 1.0)
        return acos(c)
    }

    companion object {
        val ZERO = Vec3(0.0, 0.0, 0.0)
    }
}

/** 3x3 matrix, row-major. */
class Mat3(val m: DoubleArray = DoubleArray(9)) {
    operator fun get(r: Int, c: Int) = m[r * 3 + c]

    operator fun times(o: Mat3): Mat3 {
        val r = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) {
            r[i * 3 + j] = m[i * 3] * o.m[j] + m[i * 3 + 1] * o.m[3 + j] + m[i * 3 + 2] * o.m[6 + j]
        }
        return Mat3(r)
    }

    operator fun times(v: Vec3) = Vec3(
        m[0] * v.x + m[1] * v.y + m[2] * v.z,
        m[3] * v.x + m[4] * v.y + m[5] * v.z,
        m[6] * v.x + m[7] * v.y + m[8] * v.z
    )

    fun transpose() = Mat3(doubleArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]))
    fun col(c: Int) = Vec3(m[c], m[3 + c], m[6 + c])

    companion object {
        fun identity() = Mat3(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

        /** Rotation about +Z (right-handed, counter-clockwise seen from +Z). */
        fun rotZ(a: Double): Mat3 {
            val c = cos(a)
            val s = sin(a)
            return Mat3(doubleArrayOf(c, -s, 0.0, s, c, 0.0, 0.0, 0.0, 1.0))
        }

        fun skew(v: Vec3) = Mat3(doubleArrayOf(0.0, -v.z, v.y, v.z, 0.0, -v.x, -v.y, v.x, 0.0))
    }
}

/**
 * Unit quaternion (w, x, y, z), Hamilton convention, active rotation.
 * toMat() gives R with v_parent = R * v_local – exactly the convention of
 * SensorManager.getRotationMatrixFromVector (device -> world).
 */
data class Quat(val w: Double, val x: Double, val y: Double, val z: Double) {
    operator fun times(o: Quat) = Quat(
        w * o.w - x * o.x - y * o.y - z * o.z,
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w
    )

    fun conj() = Quat(w, -x, -y, -z)
    fun norm() = sqrt(w * w + x * x + y * y + z * z)
    fun normalized(): Quat {
        val n = norm()
        return Quat(w / n, x / n, y / n, z / n)
    }

    fun dot(o: Quat) = w * o.w + x * o.x + y * o.y + z * o.z

    fun toMat(): Mat3 {
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        return Mat3(
            doubleArrayOf(
                1 - 2 * (yy + zz), 2 * (xy - wz), 2 * (xz + wy),
                2 * (xy + wz), 1 - 2 * (xx + zz), 2 * (yz - wx),
                2 * (xz - wy), 2 * (yz + wx), 1 - 2 * (xx + yy)
            )
        )
    }

    fun rotate(v: Vec3) = toMat() * v

    /** Rotation vector (axis * angle), angle in [0, pi]. */
    fun log(): Vec3 {
        var q = normalized()
        if (q.w < 0) q = Quat(-q.w, -q.x, -q.y, -q.z)
        val s = sqrt(q.x * q.x + q.y * q.y + q.z * q.z)
        if (s < 1e-12) return Vec3(2 * q.x, 2 * q.y, 2 * q.z)
        val angle = 2 * atan2(s, q.w)
        return Vec3(q.x / s * angle, q.y / s * angle, q.z / s * angle)
    }

    /** Angle of this rotation in radians. */
    fun angle(): Double = log().norm()

    companion object {
        val IDENTITY = Quat(1.0, 0.0, 0.0, 0.0)

        fun exp(v: Vec3): Quat {
            val a = v.norm()
            if (a < 1e-12) return Quat(1.0, v.x / 2, v.y / 2, v.z / 2).normalized()
            val s = sin(a / 2) / a
            return Quat(cos(a / 2), v.x * s, v.y * s, v.z * s)
        }

        fun fromMat(r: Mat3): Quat {
            val m00 = r[0, 0]; val m01 = r[0, 1]; val m02 = r[0, 2]
            val m10 = r[1, 0]; val m11 = r[1, 1]; val m12 = r[1, 2]
            val m20 = r[2, 0]; val m21 = r[2, 1]; val m22 = r[2, 2]
            val tr = m00 + m11 + m22
            val q = if (tr > 0) {
                val s = sqrt(tr + 1.0) * 2
                Quat(0.25 * s, (m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s)
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1.0 + m00 - m11 - m22) * 2
                Quat((m21 - m12) / s, 0.25 * s, (m01 + m10) / s, (m02 + m20) / s)
            } else if (m11 > m22) {
                val s = sqrt(1.0 + m11 - m00 - m22) * 2
                Quat((m02 - m20) / s, (m01 + m10) / s, 0.25 * s, (m12 + m21) / s)
            } else {
                val s = sqrt(1.0 + m22 - m00 - m11) * 2
                Quat((m10 - m01) / s, (m02 + m20) / s, (m12 + m21) / s, 0.25 * s)
            }
            return q.normalized()
        }

        fun slerp(a: Quat, b0: Quat, t: Double): Quat {
            var b = b0
            var d = a.dot(b)
            if (d < 0) { b = Quat(-b.w, -b.x, -b.y, -b.z); d = -d }
            if (d > 0.9995) {
                return Quat(
                    a.w + t * (b.w - a.w), a.x + t * (b.x - a.x),
                    a.y + t * (b.y - a.y), a.z + t * (b.z - a.z)
                ).normalized()
            }
            val theta0 = acos(d.coerceIn(-1.0, 1.0))
            val theta = theta0 * t
            val s0 = cos(theta) - d * sin(theta) / sin(theta0)
            val s1 = sin(theta) / sin(theta0)
            return Quat(
                s0 * a.w + s1 * b.w, s0 * a.x + s1 * b.x,
                s0 * a.y + s1 * b.y, s0 * a.z + s1 * b.z
            ).normalized()
        }

        /**
         * Horn's closed-form absolute orientation: finds R minimising sum w|a_k - R b_k|^2,
         * i.e. the rotation that maps rays b (frame B) onto rays a (frame A).
         */
        fun fromRayPairs(a: List<Vec3>, b: List<Vec3>, weights: DoubleArray? = null): Quat {
            var sxx = 0.0; var sxy = 0.0; var sxz = 0.0
            var syx = 0.0; var syy = 0.0; var syz = 0.0
            var szx = 0.0; var szy = 0.0; var szz = 0.0
            for (k in a.indices) {
                val w = weights?.get(k) ?: 1.0
                val l = b[k]; val r = a[k]
                sxx += w * l.x * r.x; sxy += w * l.x * r.y; sxz += w * l.x * r.z
                syx += w * l.y * r.x; syy += w * l.y * r.y; syz += w * l.y * r.z
                szx += w * l.z * r.x; szy += w * l.z * r.y; szz += w * l.z * r.z
            }
            val n = arrayOf(
                doubleArrayOf(sxx + syy + szz, syz - szy, szx - sxz, sxy - syx),
                doubleArrayOf(syz - szy, sxx - syy - szz, sxy + syx, szx + sxz),
                doubleArrayOf(szx - sxz, sxy + syx, -sxx + syy - szz, syz + szy),
                doubleArrayOf(sxy - syx, szx + sxz, syz + szy, -sxx - syy + szz)
            )
            val v = LinAlg.largestEigenvectorSym4(n)
            return Quat(v[0], v[1], v[2], v[3]).normalized()
        }
    }
}

object LinAlg {
    /** Cyclic Jacobi eigen-decomposition of a symmetric 4x4 matrix; returns eigenvector of the largest eigenvalue. */
    fun largestEigenvectorSym4(input: Array<DoubleArray>): DoubleArray {
        val n = 4
        val a = Array(n) { input[it].copyOf() }
        val v = Array(n) { i -> DoubleArray(n) { j -> if (i == j) 1.0 else 0.0 } }
        for (sweep in 0 until 60) {
            var off = 0.0
            for (p in 0 until n) for (q in p + 1 until n) off += a[p][q] * a[p][q]
            if (off < 1e-22) break
            for (p in 0 until n) for (q in p + 1 until n) {
                if (abs(a[p][q]) < 1e-300) continue
                val theta = (a[q][q] - a[p][p]) / (2 * a[p][q])
                val t = (if (theta >= 0) 1.0 else -1.0) / (abs(theta) + sqrt(theta * theta + 1))
                val c = 1 / sqrt(t * t + 1)
                val s = t * c
                for (k in 0 until n) {
                    val akp = a[k][p]; val akq = a[k][q]
                    a[k][p] = c * akp - s * akq
                    a[k][q] = s * akp + c * akq
                }
                for (k in 0 until n) {
                    val apk = a[p][k]; val aqk = a[q][k]
                    a[p][k] = c * apk - s * aqk
                    a[q][k] = s * apk + c * aqk
                }
                for (k in 0 until n) {
                    val vkp = v[k][p]; val vkq = v[k][q]
                    v[k][p] = c * vkp - s * vkq
                    v[k][q] = s * vkp + c * vkq
                }
            }
        }
        var best = 0
        for (i in 1 until n) if (a[i][i] > a[best][best]) best = i
        return DoubleArray(n) { v[it][best] }
    }

    /** Solves A x = b for symmetric positive definite A (n x n, row-major). Returns null if not SPD. */
    fun choleskySolve(a: DoubleArray, b: DoubleArray, n: Int): DoubleArray? {
        val l = DoubleArray(n * n)
        for (i in 0 until n) {
            for (j in 0..i) {
                var sum = a[i * n + j]
                for (k in 0 until j) sum -= l[i * n + k] * l[j * n + k]
                if (i == j) {
                    if (sum <= 0.0 || sum.isNaN()) return null
                    l[i * n + i] = sqrt(sum)
                } else {
                    l[i * n + j] = sum / l[j * n + j]
                }
            }
        }
        val y = DoubleArray(n)
        for (i in 0 until n) {
            var sum = b[i]
            for (k in 0 until i) sum -= l[i * n + k] * y[k]
            y[i] = sum / l[i * n + i]
        }
        val x = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var sum = y[i]
            for (k in i + 1 until n) sum -= l[k * n + i] * x[k]
            x[i] = sum / l[i * n + i]
        }
        return x
    }

    /** Gaussian elimination with partial pivoting for a general n x n system. */
    fun solve(aIn: Array<DoubleArray>, bIn: DoubleArray): DoubleArray? {
        val n = bIn.size
        val a = Array(n) { aIn[it].copyOf() }
        val b = bIn.copyOf()
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (abs(a[piv][col]) < 1e-12) return null
            if (piv != col) {
                val t = a[piv]; a[piv] = a[col]; a[col] = t
                val tb = b[piv]; b[piv] = b[col]; b[col] = tb
            }
            for (r in col + 1 until n) {
                val f = a[r][col] / a[col][col]
                if (f == 0.0) continue
                for (c in col until n) a[r][c] -= f * a[col][c]
                b[r] -= f * b[col]
            }
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = b[r]
            for (c in r + 1 until n) s -= a[r][c] * x[c]
            x[r] = s / a[r][r]
        }
        return x
    }
}
