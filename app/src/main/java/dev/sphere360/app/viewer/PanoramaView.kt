package dev.sphere360.app.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.tan

/**
 * Interactive 360° viewer: every screen pixel is turned into a viewing ray in the fragment shader and the
 * equirectangular texture is sampled directly – no sphere mesh, so no seams or pinching at the poles.
 * Drag to look around (with inertia), pinch to zoom, double-tap to toggle zoom.
 */
@SuppressLint("ClickableViewAccessibility")
class PanoramaView(context: Context) : GLSurfaceView(context) {
    private val renderer = PanoRenderer()

    @Volatile var yawDeg = 0f
    @Volatile var pitchDeg = 0f
    @Volatile var fovYDeg = 80f

    private var velYaw = 0f
    private var velPitch = 0f
    private var lastFrameNs = 0L

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setImage(bmp: Bitmap) {
        queueEvent { renderer.pending = bmp }
        requestRender()
    }

    private fun degPerPixelY() = fovYDeg / height.coerceAtLeast(1)

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            fovYDeg = (fovYDeg / d.scaleFactor).coerceIn(MIN_FOV, MAX_FOV)
            requestRender()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            velYaw = 0f; velPitch = 0f
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleDetector.isInProgress) return true
            val k = degPerPixelY()
            // content follows the finger
            yawDeg = wrap(yawDeg + dx * k)
            pitchDeg = (pitchDeg - dy * k).coerceIn(-90f, 90f)
            requestRender()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val k = degPerPixelY()
            velYaw = -vx * k
            velPitch = vy * k
            lastFrameNs = System.nanoTime()
            postOnAnimation(inertia)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val target = if (fovYDeg > 50f) 35f else 80f
            animateFov(target)
            return true
        }
    })

    private val inertia = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val dt = ((now - lastFrameNs) / 1e9f).coerceIn(0f, 0.05f)
            lastFrameNs = now
            yawDeg = wrap(yawDeg + velYaw * dt)
            pitchDeg = (pitchDeg + velPitch * dt).coerceIn(-90f, 90f)
            val decay = exp(-4f * dt)
            velYaw *= decay; velPitch *= decay
            requestRender()
            if (abs(velYaw) > 0.5f || abs(velPitch) > 0.5f) postOnAnimation(this)
        }
    }

    private fun animateFov(target: Float) {
        val start = fovYDeg
        val t0 = System.nanoTime()
        val r = object : Runnable {
            override fun run() {
                val t = ((System.nanoTime() - t0) / 250e6f).coerceIn(0f, 1f)
                val e = 1 - (1 - t) * (1 - t)
                fovYDeg = start + (target - start) * e
                requestRender()
                if (t < 1f) postOnAnimation(this)
            }
        }
        postOnAnimation(r)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    private fun wrap(a: Float): Float {
        var x = a % 360f
        if (x > 180f) x -= 360f
        if (x < -180f) x += 360f
        return x
    }

    override fun onDetachedFromWindow() {
        queueEvent { renderer.dispose() }
        super.onDetachedFromWindow()
    }

    private inner class PanoRenderer : GLSurfaceView.Renderer {
        @Volatile var pending: Bitmap? = null
        private var current: Bitmap? = null
        private var program = 0
        private var tex = 0
        private var vao = 0
        private var uRot = 0
        private var uTan = 0
        private var uTex = 0
        private var uHasTex = 0
        private var hasTex = false
        private var vw = 1
        private var vh = 1
        private val rot = FloatArray(9)

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            program = buildProgram(VS, FS)
            uRot = GLES30.glGetUniformLocation(program, "uRot")
            uTan = GLES30.glGetUniformLocation(program, "uTanHalf")
            uTex = GLES30.glGetUniformLocation(program, "uTex")
            uHasTex = GLES30.glGetUniformLocation(program, "uHasTex")
            val a = IntArray(1)
            GLES30.glGenVertexArrays(1, a, 0); vao = a[0]
            GLES30.glGenTextures(1, a, 0); tex = a[0]
            hasTex = false
            // context was (re)created: re-upload the image we already have
            if (pending == null && current != null) pending = current
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            vw = width; vh = height
            GLES30.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            pending?.let { upload(it); pending = null }
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glUseProgram(program)
            // camera -> world: R_y(-yaw) * R_x(pitch); GL column-major upload
            val y = Math.toRadians(-yawDeg.toDouble())
            val p = Math.toRadians(pitchDeg.toDouble())
            val cy = cos(y).toFloat(); val sy = sin(y).toFloat()
            val cp = cos(p).toFloat(); val sp = sin(p).toFloat()
            // row-major M = Ry * Rx
            val m00 = cy; val m01 = sy * sp; val m02 = sy * cp
            val m10 = 0f; val m11 = cp; val m12 = -sp
            val m20 = -sy; val m21 = cy * sp; val m22 = cy * cp
            rot[0] = m00; rot[1] = m10; rot[2] = m20
            rot[3] = m01; rot[4] = m11; rot[5] = m21
            rot[6] = m02; rot[7] = m12; rot[8] = m22
            GLES30.glUniformMatrix3fv(uRot, 1, false, rot, 0)
            val tanY = tan(Math.toRadians(fovYDeg / 2.0)).toFloat()
            val tanX = tanY * vw / vh.coerceAtLeast(1)
            GLES30.glUniform2f(uTan, tanX, tanY)
            GLES30.glUniform1i(uHasTex, if (hasTex) 1 else 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glUniform1i(uTex, 0)
            GLES30.glBindVertexArray(vao)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            GLES30.glBindVertexArray(0)
        }

        private fun upload(src: Bitmap) {
            val max = IntArray(1)
            GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, max, 0)
            val bmp = if (src.width > max[0] && max[0] > 0) {
                Bitmap.createScaledBitmap(src, max[0], max[0] / 2, true)
            } else src
            current = src
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            val ext = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
            if (ext.contains("GL_EXT_texture_filter_anisotropic")) {
                val maxAniso = FloatArray(1)
                GLES20.glGetFloatv(0x84FF, maxAniso, 0)
                GLES20.glTexParameterf(GLES20.GL_TEXTURE_2D, 0x84FE, maxAniso[0].coerceAtMost(8f))
            }
            if (bmp !== src) bmp.recycle()
            hasTex = true
        }

        fun dispose() {
            if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            if (vao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
            if (program != 0) GLES30.glDeleteProgram(program)
            tex = 0; vao = 0; program = 0
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) Log.e("PanoramaView", "shader: " + GLES30.glGetShaderInfoLog(s))
            return s
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(p)
            val ok = IntArray(1)
            GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) Log.e("PanoramaView", "link: " + GLES30.glGetProgramInfoLog(p))
            return p
        }
    }

    companion object {
        const val MIN_FOV = 20f
        const val MAX_FOV = 110f

        private const val VS = """#version 300 es
out vec2 vNdc;
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    vNdc = p;
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

        private const val FS = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform mat3 uRot;
uniform vec2 uTanHalf;
uniform int uHasTex;
in vec2 vNdc;
out vec4 fragColor;
const float PI = 3.14159265358979;
void main() {
    vec3 w = uRot * normalize(vec3(vNdc * uTanHalf, -1.0));
    float lon = atan(w.x, -w.z);
    float lat = asin(clamp(w.y, -1.0, 1.0));
    vec2 uv = vec2(lon / (2.0 * PI) + 0.5, 0.5 - lat / PI);
    if (uHasTex == 0) {
        float g = 0.5 + 0.5 * step(0.5, fract(uv.x * 24.0)) * step(0.5, fract(uv.y * 12.0));
        fragColor = vec4(vec3(0.08 * g), 1.0);
        return;
    }
    // seam-free mip selection across the +-180 deg longitude wrap (Tarini's trick)
    float u2 = fract(uv.x + 0.5);
    float dx1 = dFdx(uv.x), dy1 = dFdy(uv.x);
    float dx2 = dFdx(u2), dy2 = dFdy(u2);
    float dudx = abs(dx1) <= abs(dx2) ? dx1 : dx2;
    float dudy = abs(dy1) <= abs(dy2) ? dy1 : dy2;
    fragColor = textureGrad(uTex, uv, vec2(dudx, dFdx(uv.y)), vec2(dudy, dFdy(uv.y)));
}
"""
    }
}
