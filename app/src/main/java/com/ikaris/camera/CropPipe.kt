package com.ikaris.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Takes camera frames of srcW x srcH and draws the centre outW x outH into the encoder surface.
 * The buffer is not rotated, matching what the recorder gets directly from the camera.
 */
class CropPipe(private val target: Surface, private val srcW: Int, private val srcH: Int,
               private val outW: Int, private val outH: Int,
               private val sharpen: Float = 0f) {
    private val thread = HandlerThread("crop").apply { start() }
    private val handler = Handler(thread.looper)
    private var display = EGL14.EGL_NO_DISPLAY
    private var context = EGL14.EGL_NO_CONTEXT
    private var window = EGL14.EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var program = 0
    @Volatile var live = false
    lateinit var input: Surface
        private set

    init {
        val ready = CountDownLatch(1)
        var failure: Exception? = null
        handler.post {
            try { setUp() } catch (e: Exception) { failure = e }
            ready.countDown()
        }
        check(ready.await(3, TimeUnit.SECONDS)) { "Crop setup timed out" }
        failure?.let { release(); throw it }
    }

    private fun buffer(values: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(values.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); position(0) }

    private fun shader(type: Int, source: String) = GLES20.glCreateShader(type).also {
        GLES20.glShaderSource(it, source)
        GLES20.glCompileShader(it)
    }

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "No EGL" }
        val wanted = intArrayOf(EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, 0x3142 /* recordable */, 1, EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, count, 0) && count[0] > 0) { "No EGL config" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        window = EGL14.eglCreateWindowSurface(display, configs[0], target, intArrayOf(EGL14.EGL_NONE), 0)
        check(window != EGL14.EGL_NO_SURFACE) { "Encoder surface rejected" }
        EGL14.eglMakeCurrent(display, window, window, context)

        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER,
            "attribute vec2 p; attribute vec2 t; varying vec2 v; void main() { gl_Position = vec4(p, 0.0, 1.0); v = t; }"))
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER,
            "#extension GL_OES_EGL_image_external : require\nprecision highp float; varying vec2 v; " +
            "uniform samplerExternalOES s; uniform vec2 d; uniform float a; void main() { " +
            "vec3 c = texture2D(s, v).rgb; if (a > 0.0) { " +
            "vec3 n = texture2D(s, v + vec2(d.x, 0.0)).rgb + texture2D(s, v - vec2(d.x, 0.0)).rgb + " +
            "texture2D(s, v + vec2(0.0, d.y)).rgb + texture2D(s, v - vec2(0.0, d.y)).rgb; " +
            "c = clamp(c + a * (4.0 * c - n), 0.0, 1.0); } gl_FragColor = vec4(c, 1.0); }"))
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { "Shader failed" }

        val id = IntArray(1)
        GLES20.glGenTextures(1, id, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id[0])
        for (name in intArrayOf(GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_TEXTURE_MAG_FILTER))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, GLES20.GL_LINEAR)
        for (name in intArrayOf(GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_TEXTURE_WRAP_T))
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name, GLES20.GL_CLAMP_TO_EDGE)

        val sx = outW / srcW.toFloat() / 2
        val sy = outH / srcH.toFloat() / 2
        val positions = buffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        // The top of the output takes the first rows of the crop
        val coords = buffer(floatArrayOf(.5f - sx, .5f + sy, .5f + sx, .5f + sy, .5f - sx, .5f - sy, .5f + sx, .5f - sy))
        GLES20.glUseProgram(program)
        val p = GLES20.glGetAttribLocation(program, "p")
        val t = GLES20.glGetAttribLocation(program, "t")
        GLES20.glEnableVertexAttribArray(p)
        GLES20.glEnableVertexAttribArray(t)
        GLES20.glVertexAttribPointer(p, 2, GLES20.GL_FLOAT, false, 0, positions)
        GLES20.glVertexAttribPointer(t, 2, GLES20.GL_FLOAT, false, 0, coords)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "d"), 1f / srcW, 1f / srcH)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "a"), sharpen)
        GLES20.glViewport(0, 0, outW, outH)

        val source = SurfaceTexture(id[0])
        source.setDefaultBufferSize(srcW, srcH)
        source.setOnFrameAvailableListener({ frame ->
            if (display != EGL14.EGL_NO_DISPLAY) {
                frame.updateTexImage()
                if (live) {
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    // Same clock as the audio track
                    EGLExt.eglPresentationTimeANDROID(display, window, System.nanoTime())
                    EGL14.eglSwapBuffers(display, window)
                }
            }
        }, handler)
        texture = source
        input = Surface(source)
    }

    /** Stops drawing and frees everything before the recorder is stopped. */
    fun release() {
        live = false
        val done = CountDownLatch(1)
        handler.post {
            texture?.setOnFrameAvailableListener(null)
            texture?.release()
            if (::input.isInitialized) input.release()
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window)
                EGL14.eglDestroyContext(display, context)
                display = EGL14.EGL_NO_DISPLAY
            }
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        thread.quitSafely()
    }
}
