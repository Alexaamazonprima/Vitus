package dev.sphere360.app.stitch

import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.max
import kotlin.math.min

object Pyramids {
    fun merge3(m: Mat): Mat {
        val out = Mat()
        Core.merge(listOf(m, m, m), out)
        return out
    }

    /** dst = src / max(w, eps), w single channel, src 3 channel float. */
    fun divideByWeight(src: Mat, w: Mat): Mat {
        val wm = Mat()
        Core.max(w, Scalar(1e-8), wm)
        val w3 = merge3(wm)
        val out = Mat()
        Core.divide(src, w3, out)
        wm.release(); w3.release()
        return out
    }

    /**
     * Push-pull hole filling: replaces invalid pixels (valid = 0) with a smooth extrapolation of the valid
     * ones, built from a masked Gaussian pyramid. Used so that the Laplacian pyramid of each warped frame
     * does not "see" black borders (which would otherwise create dark halos in the low-frequency bands),
     * and to close any uncovered spot in the final panorama.
     *
     * img: CV_32FC3, valid: CV_32FC1 in [0,1]. Returns a new CV_32FC3 Mat.
     */
    fun pushPullFill(img: Mat, valid: Mat): Mat {
        val imgs = ArrayList<Mat>()
        val ws = ArrayList<Mat>()
        val v3 = merge3(valid)
        val pre0 = Mat()
        Core.multiply(img, v3, pre0)
        v3.release()
        imgs += pre0
        ws += valid.clone()
        while (min(imgs.last().cols(), imgs.last().rows()) > 8 && imgs.size < 16) {
            val a = Mat()
            Imgproc.pyrDown(imgs.last(), a)
            val b = Mat()
            Imgproc.pyrDown(ws.last(), b)
            imgs += a
            ws += b
        }
        var est = divideByWeight(imgs.last(), ws.last())
        for (k in imgs.size - 2 downTo 0) {
            val up = Mat()
            Imgproc.pyrUp(est, up, imgs[k].size())
            est.release()
            val avg = divideByWeight(imgs[k], ws[k])
            val alpha = Mat()
            Core.min(ws[k], Scalar(1.0), alpha)
            val a3 = merge3(alpha)
            // est = up + alpha * (avg - up)
            Core.subtract(avg, up, avg)
            Core.multiply(avg, a3, avg)
            Core.add(up, avg, up)
            avg.release(); alpha.release(); a3.release()
            est = up
        }
        imgs.forEach { it.release() }
        ws.forEach { it.release() }
        return est
    }

    /**
     * Same result as [pushPullFill] for the purpose of blending (valid pixels unchanged, invalid ones a smooth
     * extrapolation) but the extrapolation is computed at 1/[factor] resolution: a fraction of the memory and
     * time for the very wide pole frames.
     */
    fun pushPullFillFast(img: Mat, valid: Mat, factor: Int = 4): Mat {
        if (min(img.cols(), img.rows()) < 16 * factor) return pushPullFill(img, valid)
        val sw = max(1, img.cols() / factor).toDouble()
        val sh = max(1, img.rows() / factor).toDouble()
        val v3 = merge3(valid)
        val pre = Mat()
        Core.multiply(img, v3, pre)
        v3.release()
        val preS = Mat()
        Imgproc.resize(pre, preS, Size(sw, sh), 0.0, 0.0, Imgproc.INTER_AREA)
        val vS = Mat()
        Imgproc.resize(valid, vS, Size(sw, sh), 0.0, 0.0, Imgproc.INTER_AREA)
        val avgS = divideByWeight(preS, vS)
        preS.release()
        val estS = pushPullFill(avgS, vS)
        avgS.release(); vS.release()
        val est = Mat()
        Imgproc.resize(estS, est, img.size(), 0.0, 0.0, Imgproc.INTER_LINEAR)
        estS.release()
        val inv = Mat()
        valid.convertTo(inv, -1, -1.0, 1.0) // 1 - valid
        val inv3 = merge3(inv)
        Core.multiply(est, inv3, est)
        Core.add(pre, est, pre)
        inv.release(); inv3.release(); est.release()
        return pre
    }
}
