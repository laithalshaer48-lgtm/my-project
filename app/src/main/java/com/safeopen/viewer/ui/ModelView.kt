package com.safeopen.viewer.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import com.safeopen.viewer.model.Mesh
import com.safeopen.viewer.model.Model
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * Draws a [Model] with OpenGL ES using two fixed shaders that are part of this app.
 * Nothing from the file is ever compiled or run: it only supplies numbers and pictures.
 * One finger turns the model, two fingers move it, pinch zooms, double tap resets.
 */
@SuppressLint("ViewConstructor")
class ModelView(ctx: Context, private val model: Model) : GLSurfaceView(ctx) {

    @Volatile private var yaw = 30f
    @Volatile private var pitch = 15f
    @Volatile private var zoom = 1f
    @Volatile private var panX = 0f
    @Volatile private var panY = 0f

    private val renderer = R()

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(true)   // RGB888 + depth buffer; works on every GPU
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun reset() { yaw = 30f; pitch = 15f; zoom = 1f; panX = 0f; panY = 0f; requestRender() }

    // ---------------------------------------------------------------------------- gestures ----

    private val scale = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoom = (zoom * d.scaleFactor).coerceIn(0.05f, 40f)
            requestRender(); return true
        }
    })

    private val gestures = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            val s = 180f / minOf(width, height).coerceAtLeast(1)
            if (e2.pointerCount >= 2) {
                val k = 2f / (minOf(width, height).coerceAtLeast(1) * zoom)
                panX -= dx * k; panY += dy * k
            } else {
                yaw -= dx * s
                pitch = (pitch - dy * s).coerceIn(-89f, 89f)
            }
            requestRender(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { reset(); return true }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        scale.onTouchEvent(e)
        gestures.onTouchEvent(e)
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    // ---------------------------------------------------------------------------- renderer ----

    private class Gpu(val mesh: Mesh, val pos: Int, val nrm: Int, val col: Int, val uv: Int, val ibo: Int, val tex: Int, val uint: Boolean, val count: Int)

    private inner class R : Renderer {
        private var prog = 0
        private var aPos = 0; private var aNrm = 0; private var aCol = 0; private var aUv = 0
        private var uMvp = 0; private var uNrm = 0; private var uBase = 0; private var uEmi = 0; private var uTex = 0; private var uS = 0
        private val gpu = ArrayList<Gpu>()
        private val proj = FloatArray(16)
        private var aspect = 1f
        private val center = FloatArray(3)
        private var radius = 1f

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            gpu.clear()
            prog = program(VS, FS)
            aPos = GLES20.glGetAttribLocation(prog, "aPos"); aNrm = GLES20.glGetAttribLocation(prog, "aNrm")
            aCol = GLES20.glGetAttribLocation(prog, "aCol"); aUv = GLES20.glGetAttribLocation(prog, "aUv")
            uMvp = GLES20.glGetUniformLocation(prog, "uMvp"); uNrm = GLES20.glGetUniformLocation(prog, "uNrm")
            uBase = GLES20.glGetUniformLocation(prog, "uBase"); uEmi = GLES20.glGetUniformLocation(prog, "uEmi")
            uTex = GLES20.glGetUniformLocation(prog, "uTex"); uS = GLES20.glGetUniformLocation(prog, "uS")

            val b = model.bounds()
            for (i in 0..2) center[i] = (b[i] + b[i + 3]) / 2
            val dx = b[3] - b[0]; val dy = b[4] - b[1]; val dz = b[5] - b[2]
            radius = (Math.sqrt((dx * dx + dy * dy + dz * dz).toDouble()) / 2).toFloat().takeIf { it > 1e-6f && it.isFinite() } ?: 1f

            val uintOk = (GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: "").contains("GL_OES_element_index_uint") ||
                (GLES20.glGetString(GLES20.GL_VERSION) ?: "").contains("OpenGL ES 3")
            for (m in model.meshes) upload(m, uintOk)?.let { gpu += it }

            GLES20.glClearColor(0.13f, 0.14f, 0.16f, 1f)
            GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        }

        override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
            GLES20.glViewport(0, 0, w, h)
            aspect = w.toFloat() / h.coerceAtLeast(1)
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
            val fov = 40f
            val dist = radius / Math.tan(Math.toRadians(fov / 2.0)).toFloat() * 1.15f / zoom
            Matrix.perspectiveM(proj, 0, fov, aspect, maxOf(dist - radius * 2f, dist * 0.01f), dist + radius * 3f)

            val view = FloatArray(16)
            Matrix.setIdentityM(view, 0)
            Matrix.translateM(view, 0, panX * radius, panY * radius, -dist)
            Matrix.rotateM(view, 0, pitch, 1f, 0f, 0f)
            Matrix.rotateM(view, 0, yaw, 0f, 1f, 0f)
            Matrix.translateM(view, 0, -center[0], -center[1], -center[2])
            val mvp = FloatArray(16)
            Matrix.multiplyMM(mvp, 0, proj, 0, view, 0)
            val nrm = floatArrayOf(view[0], view[1], view[2], view[4], view[5], view[6], view[8], view[9], view[10])

            GLES20.glUseProgram(prog)
            GLES20.glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            GLES20.glUniformMatrix3fv(uNrm, 1, false, nrm, 0)

            for (pass in 0..1) {
                val blendPass = pass == 1
                if (blendPass) {
                    GLES20.glEnable(GLES20.GL_BLEND); GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA); GLES20.glDepthMask(false)
                }
                for (g in gpu) if (g.mesh.blend == blendPass) draw(g)
                if (blendPass) { GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDepthMask(true) }
            }
        }

        private fun draw(g: Gpu) {
            if (g.mesh.doubleSided) GLES20.glDisable(GLES20.GL_CULL_FACE) else GLES20.glEnable(GLES20.GL_CULL_FACE)
            GLES20.glUniform4fv(uBase, 1, g.mesh.baseColor, 0)
            GLES20.glUniform3fv(uEmi, 1, g.mesh.emissive, 0)
            attr(aPos, g.pos, 3)
            attr(aNrm, g.nrm, 3)
            if (g.col != 0) attr(aCol, g.col, 4) else { GLES20.glDisableVertexAttribArray(aCol); GLES20.glVertexAttrib4f(aCol, 1f, 1f, 1f, 1f) }
            if (g.uv != 0 && g.tex != 0) {
                attr(aUv, g.uv, 2)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, g.tex)
                GLES20.glUniform1i(uS, 0); GLES20.glUniform1f(uTex, 1f)
            } else {
                GLES20.glDisableVertexAttribArray(aUv); GLES20.glVertexAttrib2f(aUv, 0f, 0f); GLES20.glUniform1f(uTex, 0f)
            }
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, g.ibo)
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, g.count, if (g.uint) GLES20.GL_UNSIGNED_INT else GLES20.GL_UNSIGNED_SHORT, 0)
        }

        private fun attr(loc: Int, vbo: Int, size: Int) {
            if (loc < 0) return
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
            GLES20.glEnableVertexAttribArray(loc)
            GLES20.glVertexAttribPointer(loc, size, GLES20.GL_FLOAT, false, 0, 0)
        }

        private fun upload(m: Mesh, uintOk: Boolean): Gpu? {
            if (m.indices.isEmpty()) return null
            val needsUint = m.vertexCount > 65535
            // Very old GPUs only take 16-bit indices: those big meshes are skipped rather than drawn wrong.
            if (needsUint && !uintOk) return null
            val ibo = genBuffer()
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, ibo)
            if (needsUint) {
                val bb = ByteBuffer.allocateDirect(m.indices.size * 4).order(ByteOrder.nativeOrder())
                bb.asIntBuffer().put(m.indices)
                GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, m.indices.size * 4, bb, GLES20.GL_STATIC_DRAW)
            } else {
                val bb = ByteBuffer.allocateDirect(m.indices.size * 2).order(ByteOrder.nativeOrder())
                val sb = bb.asShortBuffer()
                for (i in m.indices) sb.put(i.toShort())
                GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, m.indices.size * 2, bb, GLES20.GL_STATIC_DRAW)
            }
            return Gpu(
                m, vbo(m.positions), vbo(m.normals), m.colors?.let { vbo(it) } ?: 0, m.uvs?.let { vbo(it) } ?: 0,
                ibo, m.texture?.let { texture(it) } ?: 0, needsUint, m.indices.size
            )
        }

        private fun genBuffer(): Int { val a = IntArray(1); GLES20.glGenBuffers(1, a, 0); return a[0] }

        private fun vbo(data: FloatArray): Int {
            val id = genBuffer()
            val bb = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
            bb.asFloatBuffer().put(data)
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, id)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, data.size * 4, bb, GLES20.GL_STATIC_DRAW)
            return id
        }

        private fun texture(bytes: ByteArray): Int {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return 0
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 2048) sample *= 2
            var bmp = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            } catch (e: OutOfMemoryError) { null } ?: return 0
            // Power-of-two sizes allow repeat + mipmaps on every GPU.
            val w = pot(bmp.width); val h = pot(bmp.height)
            if (w != bmp.width || h != bmp.height) {
                val s = Bitmap.createScaledBitmap(bmp, w, h, true); if (s != bmp) bmp.recycle(); bmp = s
            }
            val a = IntArray(1); GLES20.glGenTextures(1, a, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, a[0])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT)
            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
            GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
            bmp.recycle()
            return a[0]
        }

        private fun pot(x: Int): Int { var p = 1; while (p < x && p < 2048) p *= 2; return p }

        private fun program(vs: String, fs: String): Int {
            fun shader(type: Int, src: String): Int {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
                return s
            }
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
            GLES20.glLinkProgram(p)
            return p
        }
    }

    private companion object {
        const val VS = """
            uniform mat4 uMvp; uniform mat3 uNrm;
            attribute vec3 aPos; attribute vec3 aNrm; attribute vec4 aCol; attribute vec2 aUv;
            varying vec3 vN; varying vec4 vC; varying vec2 vUv;
            void main() { vN = uNrm * aNrm; vC = aCol; vUv = aUv; gl_Position = uMvp * vec4(aPos, 1.0); }
        """
        const val FS = """
            precision mediump float;
            uniform vec4 uBase; uniform vec3 uEmi; uniform float uTex; uniform sampler2D uS;
            varying vec3 vN; varying vec4 vC; varying vec2 vUv;
            void main() {
                vec3 n = normalize(vN);
                if (!gl_FrontFacing) n = -n;
                vec4 c = uBase * vC;
                if (uTex > 0.5) { vec4 t = texture2D(uS, vUv); c *= vec4(pow(t.rgb, vec3(2.2)), t.a); }
                float d1 = max(dot(n, normalize(vec3(0.35, 0.6, 1.0))), 0.0);
                float d2 = max(dot(n, normalize(vec3(-0.7, 0.3, -0.4))), 0.0);
                vec3 lin = c.rgb * (0.22 + 0.85 * d1 + 0.3 * d2) + uEmi;
                gl_FragColor = vec4(pow(clamp(lin, 0.0, 1.0), vec3(1.0 / 2.2)), c.a);
            }
        """
    }
}
