package com.restream.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import com.pedro.encoder.input.sources.video.VideoSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.sin

/**
 * Draws every layer (screen capture, pictures, text...) on the GPU into the encoder's input,
 * so a picture can sit behind the screen and each source can be moved, scaled and rotated.
 */
class Compositor(
    private val context: Context,
    private val mp: MediaProjection,
    private val projectionCallback: MediaProjection.Callback
) : VideoSource() {
    private class Tex(val id: Int, val aspect: Float)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var vd: VirtualDisplay? = null
    private var src: SurfaceTexture? = null
    private var outW = 0; private var outH = 0
    private var capW = 1920; private var capH = 1080
    private var hasFrame = false
    private val dpi = context.resources.displayMetrics.densityDpi
    private val st = FloatArray(16)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var oesProg = 0; private var bmpProg = 0; private var screenTex = 0
    private val textures = HashMap<String, Tex>()
    private val pos: FloatBuffer = buffer()
    private val uv: FloatBuffer = buffer()
    private fun buffer() = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == 0) handler?.postDelayed({ resizeCapture() }, 250) }
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean =
        width > 0 && height > 0 && width % 2 == 0 && height % 2 == 0

    private fun computeCapture() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        var w = dm.widthPixels.toFloat(); var h = dm.heightPixels.toFloat()
        val long = maxOf(w, h)
        val cap = maxOf(outW, outH).coerceIn(1280, 2560).toFloat()
        if (long > cap) { val k = cap / long; w *= k; h *= k }
        capW = (w.toInt() / 2) * 2; capH = (h.toInt() / 2) * 2
    }

    private fun resizeCapture() {
        try {
            val oldW = capW; val oldH = capH
            computeCapture()
            if (oldW == capW && oldH == capH) return
            src?.setDefaultBufferSize(capW, capH)
            vd?.resize(capW, capH, dpi)
            draw(false)
        } catch (e: Exception) { CrashLog.save(context, "rotate", e) }
    }

    override fun start(surfaceTexture: SurfaceTexture) {
        if (isRunning()) return
        this.surfaceTexture = surfaceTexture
        val rotated = rotation == 90 || rotation == 270
        outW = if (rotated) height else width
        outH = if (rotated) width else height
        surfaceTexture.setDefaultBufferSize(outW, outH)
        computeCapture()
        val t = HandlerThread("compositor").also { it.start() }
        thread = t
        val h = Handler(t.looper); handler = h
        val latch = CountDownLatch(1)
        var error: Throwable? = null
        h.post {
            try {
                initGl(Surface(surfaceTexture))
                val s = SurfaceTexture(screenTex)
                s.setDefaultBufferSize(capW, capH)
                s.setOnFrameAvailableListener({ draw(true) }, h)
                src = s
                mp.registerCallback(projectionCallback, h)
                vd = mp.createVirtualDisplay("RestreamScene", capW, capH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, Surface(s), null, h)
                Scene.onChange = { handler?.post { draw(false) } }
                (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, h)
                draw(false)
            } catch (e: Throwable) { error = e }
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        error?.let { CrashLog.save(context, "screen capture", it); stop(); throw IllegalStateException("Screen capture failed: ${it.message ?: it.javaClass.simpleName}", it) }
    }

    private fun draw(newFrame: Boolean) {
        val s = src ?: return
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        try {
            if (newFrame) { s.updateTexImage(); hasFrame = true }
            s.getTransformMatrix(st)
            val layers = Scene.live
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glEnable(GLES20.GL_BLEND)
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            for (l in layers) {
                if (!l.visible) continue
                if (l.type == "screen") {
                    if (!hasFrame || Scene.hideScreen) continue
                    quad(l.box(capW.toFloat() / capH, outW.toFloat(), outH.toFloat()), l.rot, false)
                    GLES20.glUseProgram(oesProg)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, screenTex)
                    GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(oesProg, "uST"), 1, false, st, 0)
                    render(oesProg)
                } else {
                    val tex = texture(l) ?: continue
                    quad(l.box(tex.aspect, outW.toFloat(), outH.toFloat()), l.rot, true)
                    GLES20.glUseProgram(bmpProg)
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex.id)
                    render(bmpProg)
                }
            }
            prune(layers)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (e: Exception) { CrashLog.save(context, "draw", e) }
    }

    /** Corner order: bottom-left, bottom-right, top-left, top-right. */
    private fun quad(b: FloatArray, rot: Float, flipV: Boolean) {
        val a = Math.toRadians(rot.toDouble()); val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val hw = b[2] / 2; val hh = b[3] / 2
        val corners = floatArrayOf(-hw, hh, hw, hh, -hw, -hh, hw, -hh)
        pos.position(0); uv.position(0)
        for (i in 0 until 4) {
            val x = corners[i * 2]; val y = corners[i * 2 + 1]
            val px = b[0] + x * c - y * s; val py = b[1] + x * s + y * c
            pos.put(px / outW * 2f - 1f); pos.put(1f - py / outH * 2f)
            val u = (i % 2).toFloat(); val v = (i / 2).toFloat()
            uv.put(u); uv.put(if (flipV) 1f - v else v)
        }
        pos.position(0); uv.position(0)
    }

    private fun render(prog: Int) {
        val p = GLES20.glGetAttribLocation(prog, "aPos"); val t = GLES20.glGetAttribLocation(prog, "aUv")
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glEnableVertexAttribArray(p); GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 8, pos)
        GLES20.glEnableVertexAttribArray(t); GLES20.glVertexAttribPointer(t, 2, GLES20.GL_FLOAT, false, 8, uv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(p); GLES20.glDisableVertexAttribArray(t)
    }

    private fun texture(l: Layer): Tex? {
        textures[l.signature()]?.let { return it }
        val bmp: Bitmap = LayerRenderer.bitmap(context, l) ?: return null
        val id = IntArray(1); GLES20.glGenTextures(1, id, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0])
        params(GLES20.GL_TEXTURE_2D)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        return Tex(id[0], bmp.width.toFloat() / bmp.height).also { textures[l.signature()] = it }
    }

    private fun prune(layers: List<Layer>) {
        if (textures.size <= layers.size) return
        val used = layers.map { it.signature() }.toHashSet()
        textures.keys.filter { it !in used }.forEach { key ->
            textures.remove(key)?.let { GLES20.glDeleteTextures(1, intArrayOf(it.id), 0) }
        }
    }

    private fun params(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun program(vertex: String, fragment: String): Int {
        fun shader(type: Int, code: String): Int {
            val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, code); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "Shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vertex))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fragment))
        GLES20.glLinkProgram(p)
        return p
    }

    private fun initGl(out: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); check(EGL14.eglInitialize(eglDisplay, v, 0, v, 1)) { "EGL init failed" }
        val attr = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142 /* EGL_RECORDABLE_ANDROID */, 1, EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attr, 0, cfgs, 0, 1, n, 0)
        if (n[0] == 0) { attr[10] = EGL14.EGL_NONE; EGL14.eglChooseConfig(eglDisplay, attr, 0, cfgs, 0, 1, n, 0) }
        val config = checkNotNull(cfgs[0]) { "No EGL config" }
        eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, out, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "EGL surface failed" }
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) { "EGL makeCurrent failed" }
        oesProg = program(
            "uniform mat4 uST; attribute vec2 aPos; attribute vec2 aUv; varying vec2 vTex; void main(){ gl_Position = vec4(aPos, 0.0, 1.0); vTex = (uST * vec4(aUv, 0.0, 1.0)).xy; }",
            "#extension GL_OES_EGL_image_external : require\nprecision mediump float; uniform samplerExternalOES uTex; varying vec2 vTex; void main(){ gl_FragColor = vec4(texture2D(uTex, vTex).rgb, 1.0); }")
        bmpProg = program(
            "attribute vec2 aPos; attribute vec2 aUv; varying vec2 vTex; void main(){ gl_Position = vec4(aPos, 0.0, 1.0); vTex = aUv; }",
            "precision mediump float; uniform sampler2D uTex; varying vec2 vTex; void main(){ gl_FragColor = texture2D(uTex, vTex); }")
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); screenTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, screenTex)
        params(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
    }

    override fun stop() {
        Scene.onChange = null
        try { (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).unregisterDisplayListener(displayListener) } catch (_: Exception) {}
        val h = handler; val t = thread
        val done = CountDownLatch(1)
        if (h != null) h.post {
            try { vd?.release() } catch (_: Exception) {}
            vd = null
            try { src?.release() } catch (_: Exception) {}
            src = null; hasFrame = false; textures.clear()
            try {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            } catch (_: Exception) {}
            eglSurface = EGL14.EGL_NO_SURFACE; eglContext = EGL14.EGL_NO_CONTEXT; eglDisplay = EGL14.EGL_NO_DISPLAY
            done.countDown()
        } else done.countDown()
        done.await(2, TimeUnit.SECONDS)
        t?.quitSafely(); thread = null; handler = null
    }

    override fun release() { try { mp.unregisterCallback(projectionCallback) } catch (_: Exception) {} }
    override fun isRunning(): Boolean = vd != null
}
