package dev.sphere360.app.capture

import dev.sphere360.app.math.Geometry
import dev.sphere360.app.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

enum class CaptureMode { PORTRAIT, LANDSCAPE }

/** A shot to take: camera optical axis at (yaw, pitch) relative to the starting heading. */
data class Target(
    val index: Int,
    val yawDeg: Double,
    val pitchDeg: Double,
    val ring: Int,
    val isCap: Boolean,
)

data class CapturePlan(
    val targets: List<Target>,
    /** Horizontal / vertical field of view of one frame as the user holds the phone (degrees). */
    val hSpanDeg: Double,
    val vSpanDeg: Double,
    val ringPitches: List<Double>,
    val columnsPerRing: List<Int>,
)

/**
 * Plans the shot grid from the real lens FOV.
 *
 * Portrait: the long sensor side is vertical -> tall frames -> fewer rings, more columns.
 * Landscape: the long side is horizontal -> wide frames -> fewer columns, more rings.
 * The plan is verified by sampling the whole sphere; columns/rings are added until every direction is
 * covered with the requested overlap margin.
 */
object CapturePlanner {
    fun plan(
        fovLongDeg: Double,
        fovShortDeg: Double,
        mode: CaptureMode,
        overlap: Double,
        includeNadir: Boolean,
    ): CapturePlan {
        val hSpan = if (mode == CaptureMode.PORTRAIT) fovShortDeg else fovLongDeg
        val vSpan = if (mode == CaptureMode.PORTRAIT) fovLongDeg else fovShortDeg
        val tanH = tan(Math.toRadians(hSpan / 2))

        val capLowLat = 90.0 - fovShortDeg / 2.0          // a zenith/nadir frame covers this, whatever its roll
        val capMargin = fovShortDeg * overlap * 0.35
        val vEffHalf = vSpan * 0.9 / 2.0                   // corners reach less high than the edge centre
        val vStep = vSpan * (1.0 - overlap)
        val need = capLowLat + capMargin - vEffHalf

        var ringsUp = max(1, ceil(need / vStep).toInt())
        val extraCols = IntArray(16)
        var best: CapturePlan? = null

        for (attempt in 0 until 12) {
            val spacing = need / ringsUp
            val pitches = (-ringsUp..ringsUp).map { it * spacing }
            val cols = pitches.mapIndexed { ri, p ->
                val pr = Math.toRadians(abs(p))
                val halfSpan = Math.toDegrees(
                    atan2(tanH, tan(Math.toRadians(spacing / 2)) * sin(pr) + cos(pr))
                )
                val c = ceil(360.0 / (2 * halfSpan * (1.0 - overlap))).toInt()
                max(3, c + extraCols[ri])
            }
            val targets = buildTargets(pitches, cols, ringsUp, includeNadir)
            val plan = CapturePlan(targets, hSpan, vSpan, pitches, cols)
            best = plan
            val gap = findGap(plan, fovShortDeg, overlap, includeNadir, capLowLat) ?: return plan
            // add a column to the ring closest to the uncovered latitude, or a ring if the gap is near a cap
            val gapLat = gap
            val topRing = pitches.last()
            if (abs(gapLat) > topRing + vEffHalf * 0.5 && abs(gapLat) < capLowLat + capMargin) {
                ringsUp++
                for (i in extraCols.indices) extraCols[i] = 0
            } else {
                val ri = pitches.indices.minByOrNull { abs(pitches[it] - gapLat) } ?: 0
                extraCols[ri]++
            }
        }
        return best!!
    }

    private fun buildTargets(pitches: List<Double>, cols: List<Int>, ringsUp: Int, includeNadir: Boolean): List<Target> {
        // Order: equator, then upward rings, zenith, then downward rings, nadir. Serpentine yaw direction.
        val eq = ringsUp // index of pitch 0 in pitches
        val order = mutableListOf<Int>()
        order += eq
        for (k in 1..ringsUp) order += eq + k
        val list = mutableListOf<Target>()
        var idx = 0
        var lastYaw = 0.0
        var forward = true
        fun addRing(ri: Int) {
            val n = cols[ri]
            val step = 360.0 / n
            val yaws = (0 until n).map { it * step }
            // start at the column nearest to where the user currently points
            val start = yaws.indices.minByOrNull { angDist(yaws[it], lastYaw) } ?: 0
            val seq = (0 until n).map { k -> if (forward) (start + k) % n else (start - k + n) % n }
            for (c in seq) {
                list += Target(idx++, yaws[c], pitches[ri], ri, false)
                lastYaw = yaws[c]
            }
            forward = !forward
        }
        for (ri in order) addRing(ri)
        list += Target(idx++, lastYaw, 90.0, pitches.size, true)
        for (k in 1..ringsUp) addRing(eq - k)
        if (includeNadir) list += Target(idx, lastYaw, -90.0, pitches.size + 1, true)
        return list
    }

    private fun angDist(a: Double, b: Double): Double {
        var d = abs(a - b) % 360.0
        if (d > 180) d = 360 - d
        return d
    }

    /** Returns the latitude of an uncovered direction, or null if the sphere is fully covered. */
    private fun findGap(plan: CapturePlan, fovShortDeg: Double, overlap: Double, includeNadir: Boolean, capLowLat: Double): Double? {
        val m = overlap * 0.25
        val tanH = tan(Math.toRadians(plan.hSpanDeg / 2 * (1 - m)))
        val tanV = tan(Math.toRadians(plan.vSpanDeg / 2 * (1 - m)))
        val capRadius = Math.toRadians(fovShortDeg / 2 * (1 - m))
        data class View(val f: Vec3, val r: Vec3, val u: Vec3, val cap: Boolean)
        val views = plan.targets.map { t ->
            val y = Math.toRadians(t.yawDeg)
            val p = Math.toRadians(t.pitchDeg)
            val f = Geometry.dirFromYawPitch(y, p)
            val r = Vec3(cos(y), -sin(y), 0.0)
            View(f, r, r.cross(f), t.isCap)
        }
        var lat = -88.0
        while (lat <= 88.0) {
            if (!includeNadir && lat < -capLowLat) { lat += 2.0; continue }
            val latR = Math.toRadians(lat)
            val lonStep = 2.0 / max(cos(latR), 0.05)
            var lon = 0.0
            while (lon < 360.0) {
                val d = Geometry.dirFromYawPitch(Math.toRadians(lon), latR)
                val covered = views.any { v ->
                    if (v.cap) {
                        v.f.angleTo(d) <= capRadius
                    } else {
                        val z = d.dot(v.f)
                        z > 0 && abs(d.dot(v.r) / z) <= tanH && abs(d.dot(v.u) / z) <= tanV
                    }
                }
                if (!covered) return lat
                lon += lonStep
            }
            lat += 2.0
        }
        return null
    }
}
