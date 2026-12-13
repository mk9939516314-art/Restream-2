package com.restream.app

import android.content.Context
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
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import com.pedro.encoder.input.sources.video.VideoSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Where the phone screen sits inside the stream frame (like a source box in OBS). */
object Scene {
    @Volatile var mode = "fit"      // fit | fill | custom
    @Volatile var rx = 0f           // custom box: fractions of the stream frame, top-left origin
    @Volatile var ry = 0f
    @Volatile var rw = 1f
    @Volatile var rh = 1f
    @Volatile var zoom = 1f         // extra zoom inside the box (1 = whole screen visible)
    @Volatile var cx = 0.5f
    @Volatile var cy = 0.5f
    @Volatile var locked = false
    @Volatile var onChange: (() -> Unit)? = null
    fun set(z: Float = zoom, x: Float = cx, y: Float = cy) { zoom = z; cx = x; cy = y; onChange?.invoke() }
    fun load(c: Context) {
        val p = c.getSharedPreferences("rs", Context.MODE_PRIVATE)
        mode = p.getString("sc_mode", "fit") ?: "fit"
        rx = p.getFloat("sc_rx", 0f); ry = p.getFloat("sc_ry", 0f); rw = p.getFloat("sc_rw", 1f); rh = p.getFloat("sc_rh", 1f)
        zoom = p.getFloat("sc_zoom", 1f); cx = p.getFloat("sc_cx", 0.5f); cy = p.getFloat("sc_cy", 0.5f)
        locked = p.getBoolean("sc_lock", false)
        onChange?.invoke()
    }
    fun save(c: Context) {
        c.getSharedPreferences("rs", Context.MODE_PRIVATE).edit().putString("sc_mode", mode)
            .putFloat("sc_rx", rx).putFloat("sc_ry", ry).putFloat("sc_rw", rw).putFloat("sc_rh", rh)
            .putFloat("sc_zoom", zoom).putFloat("sc_cx", cx).putFloat("sc_cy", cy).putBoolean("sc_lock", locked).apply()
    }
    /** Box rectangle (x, y, w, h fractions of the frame) for a source aspect `sa` inside a frame aspect `ao`. */
    fun box(sa: Float, ao: Float): FloatArray = when (mode) {
        "fill" -> floatArrayOf(0f, 0f, 1f, 1f)
        "custom" -> floatArrayOf(rx, ry, rw, rh)
        else -> if (sa >= ao) { val h = ao / sa; floatArrayOf(0f, (1f - h) / 2f, 1f, h) }
                else { val w = sa / ao; floatArrayOf((1f - w) / 2f, 0f, w, 1f) }
    }
}

/**
 * Screen capture with a custom GPU transform stage. The phone screen is captured at native
 * resolution, then zoomed / panned / fitted into the stream frame at full quality.
 * It follows phone rotation, so a landscape game can be zoomed to fill a portrait (Shorts) stream.
 */
class SceneSource(
    private val context: Context,
    private val mp: MediaProjection,
    private val projectionCallback: MediaProjection.Callback
) : VideoSource() {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var vd: VirtualDisplay? = null
    private var src: SurfaceTexture? = null
    private var outW = 0; private var outH = 0
    private var capW = 1920; private var capH = 1080
    private val dpi = context.resources.displayMetrics.densityDpi
    private val m = FloatArray(16)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prog = 0; private var texId = 0
    private var uST = 0; private var uCrop = 0; private var uRect = 0; private var aPos = 0; private var uTex = 0
    private val quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == 0) handler?.postDelayed({ resizeCapture() }, 250) }
    }

    override fun create(width: Int, height: Int, fps: Int, rotation: Int): Boolean {
        if (width % 2 != 0 || height % 2 != 0) throw IllegalArgumentException("width and height must be even")
        return true
    }

    private fun computeCapture() {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        var w = dm.widthPixels.toFloat(); var h = dm.heightPixels.toFloat()
        val long = maxOf(w, h)
        if (long > 2560f) { val k = 2560f / long; w *= k; h *= k }
        capW = (w.toInt() / 2) * 2; capH = (h.toInt() / 2) * 2
    }

    private fun resizeCapture() {
        try {
            computeCapture()
            src?.setDefaultBufferSize(capW, capH)
            vd?.resize(capW, capH, dpi)
            draw(false)
        } catch (_: Exception) {}
    }

    override fun start(surfaceTexture: SurfaceTexture) {
        if (isRunning()) return
        this.surfaceTexture = surfaceTexture
        val rotated = rotation == 90 || rotation == 270
        outW = if (rotated) height else width
        outH = if (rotated) width else height
        surfaceTexture.setDefaultBufferSize(outW, outH)
        computeCapture()
        val t = HandlerThread("scene-render").also { it.start() }
        thread = t
        val h = Handler(t.looper); handler = h
        val latch = CountDownLatch(1)
        var error: Exception? = null
        h.post {
            try {
                initGl(Surface(surfaceTexture))
                val st = SurfaceTexture(texId)
                st.setDefaultBufferSize(capW, capH)
                st.setOnFrameAvailableListener({ draw(true) }, h)
                src = st
                mp.registerCallback(projectionCallback, h)
                vd = mp.createVirtualDisplay("RestreamScene", capW, capH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, Surface(st), null, h)
                Scene.onChange = { handler?.post { draw(false) } }
                (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager).registerDisplayListener(displayListener, h)
            } catch (e: Exception) { error = e }
            latch.countDown()
        }
        latch.await(5, TimeUnit.SECONDS)
        error?.let { stop(); throw IllegalArgumentException("Screen capture failed: ${it.message}") }
    }

    private fun draw(newFrame: Boolean) {
        val s = src ?: return
        if (eglSurface == EGL14.EGL_NO_SURFACE) return
        try {
            if (newFrame) s.updateTexImage()
            s.getTransformMatrix(m)
            val ao = outW.toFloat() / outH; val sa = capW.toFloat() / capH
            val bx = Scene.box(sa, ao)
            val boxAspect = (bx[2] * outW) / (bx[3] * outH).coerceAtLeast(1f)
            var rw = 1f; var rh = 1f
            if (sa >= boxAspect) rw = boxAspect / sa else rh = sa / boxAspect
            val z = Scene.zoom.coerceIn(1f, 12f)
            rw /= z; rh /= z
            val cxv = Scene.cx.coerceIn(rw / 2, 1f - rw / 2)
            val cyv = (1f - Scene.cy).coerceIn(rh / 2, 1f - rh / 2)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glClearColor(0f, 0f, 0f, 1f); GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(prog)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glUniform1i(uTex, 0)
            GLES20.glUniformMatrix4fv(uST, 1, false, m, 0)
            GLES20.glUniform4f(uCrop, cxv - rw / 2, cyv - rh / 2, rw, rh)
            GLES20.glUniform4f(uRect, bx[0] * 2f - 1f, 1f - (bx[1] + bx[3]) * 2f, (bx[0] + bx[2]) * 2f - 1f, 1f - bx[1] * 2f)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, quad)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPos)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        } catch (_: Exception) {}
    }

    private fun shader(type: Int, code: String): Int {
        val s = GLES20.glCreateShader(type); GLES20.glShaderSource(s, code); GLES20.glCompileShader(s); return s
    }

    private fun initGl(out: Surface) {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(eglDisplay, v, 0, v, 1)
        val attr = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE)
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attr, 0, cfgs, 0, 1, n, 0)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfgs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfgs[0], out, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
        val vs = shader(GLES20.GL_VERTEX_SHADER, """
            uniform mat4 uST; uniform vec4 uCrop; uniform vec4 uRect; attribute vec2 aPos; varying vec2 vTex; varying vec2 vSrc;
            void main(){ gl_Position = vec4(mix(uRect.x, uRect.z, aPos.x), mix(uRect.y, uRect.w, aPos.y), 0.0, 1.0);
              vec2 st = uCrop.xy + uCrop.zw * aPos; vSrc = st; vTex = (uST * vec4(st, 0.0, 1.0)).xy; }""")
        val fs = shader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float; uniform samplerExternalOES uTex; varying vec2 vTex; varying vec2 vSrc;
            void main(){ if (vSrc.x < 0.0 || vSrc.x > 1.0 || vSrc.y < 0.0 || vSrc.y > 1.0) gl_FragColor = vec4(0.0,0.0,0.0,1.0);
              else gl_FragColor = texture2D(uTex, vTex); }""")
        prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs); GLES20.glAttachShader(prog, fs); GLES20.glLinkProgram(prog)
        uST = GLES20.glGetUniformLocation(prog, "uST"); uCrop = GLES20.glGetUniformLocation(prog, "uCrop"); uRect = GLES20.glGetUniformLocation(prog, "uRect")
        uTex = GLES20.glGetUniformLocation(prog, "uTex"); aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); texId = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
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
            src = null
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
