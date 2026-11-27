package com.easysavevideo.app.recording

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.easysavevideo.app.recording.nativeregion.RegionFrameCadence
import com.easysavevideo.recording.RecordingError
import com.easysavevideo.recording.RecordingFailure
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-owner EGL OES adapter for full-screen basic recording. Resizes its [SurfaceTexture] buffer
 * alongside the [android.hardware.display.VirtualDisplay] and maps rotated display frames onto the
 * fixed encoder canvas so rotating between portrait and landscape records the full screen instead
 * of shrinking the display into a letterboxed strip.
 */
internal class BasicDisplayGlCapture(
    private val canvasWidth: Int,
    private val canvasHeight: Int,
    frameRate: Int,
    private val initialRotation: Int,
    initialSourceWidth: Int,
    initialSourceHeight: Int,
) {
    private val cadence = RegionFrameCadence(frameRate)
    private val owner = Thread.currentThread()
    private val framePending = AtomicBoolean()
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var parking: EGLSurface = EGL14.EGL_NO_SURFACE
    private var output: EGLSurface = EGL14.EGL_NO_SURFACE
    private var texture = 0
    private var program = 0
    private var sourceTexture: SurfaceTexture? = null
    private var source: Surface? = null
    private var positionLocation = -1
    private var texCoordLocation = -1
    private var transformLocation = -1
    private var samplerLocation = -1
    private val transform = FloatArray(16)
    private var maxTextureSize = 4096
    private var sourceWidth = initialSourceWidth
    private var sourceHeight = initialSourceHeight
    private var currentRotation = initialRotation
    private var hasLatchedFrame = false
    private var released = false
    private var releaseUncertain = false

    private val vertices: FloatBuffer = ByteBuffer.allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        .apply { position(0) }

    private val texCoordsByQuarterTurn: Array<FloatBuffer> = Array(4) { turn ->
        ByteBuffer.allocateDirect(8 * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .put(BasicDisplayTexturePolicy.uvCornersForQuarterTurns(turn))
            .apply { position(0) }
    }

    val sourceSurface: Surface get() = requireNotNull(source)

    fun initialize(encoderSurface: Surface): BasicCaptureSize {
        assertOwner()
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        requireNative(display != EGL14.EGL_NO_DISPLAY)
        val versions = IntArray(2)
        requireNative(EGL14.eglInitialize(display, versions, 0, versions, 1))
        val extensions = EGL14.eglQueryString(display, EGL14.EGL_EXTENSIONS) ?: ""
        requireNative(extensions.split(' ').contains("EGL_ANDROID_presentation_time"))
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        val attributes = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        requireNative(EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] == 1)
        config = configs[0] ?: fail()
        context = EGL14.eglCreateContext(
            display,
            config,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        requireNative(context != EGL14.EGL_NO_CONTEXT)
        parking = EGL14.eglCreatePbufferSurface(
            display,
            config,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
            0,
        )
        requireNative(parking != EGL14.EGL_NO_SURFACE)
        current(parking)
        val maxTexture = IntArray(1)
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTexture, 0)
        maxTextureSize = maxTexture[0].coerceAtLeast(256)
        requireNative(maxOf(canvasWidth, canvasHeight) <= maxTextureSize)
        val glExtensions = GLES20.glGetString(GLES20.GL_EXTENSIONS) ?: ""
        requireNative(glExtensions.split(' ').contains("GL_OES_EGL_image_external"))
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        texture = ids[0]
        requireNative(texture != 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        program = createProgram()
        positionLocation = GLES20.glGetAttribLocation(program, "position")
        texCoordLocation = GLES20.glGetAttribLocation(program, "texCoord")
        transformLocation = GLES20.glGetUniformLocation(program, "sourceTransform")
        samplerLocation = GLES20.glGetUniformLocation(program, "sourceImage")
        requireNative(listOf(positionLocation, texCoordLocation, transformLocation, samplerLocation).all { it >= 0 })
        checkGl()
        val initialClamped = BasicDisplayTexturePolicy.clampSourceSize(
            BasicCaptureSize(sourceWidth, sourceHeight, 160),
            maxTextureSize,
        )
        sourceWidth = initialClamped.width
        sourceHeight = initialClamped.height
        sourceTexture = SurfaceTexture(texture).also {
            it.setDefaultBufferSize(sourceWidth, sourceHeight)
            it.setOnFrameAvailableListener({ framePending.set(true) }, Handler(Looper.getMainLooper()))
        }
        source = Surface(requireNotNull(sourceTexture))
        setEncoderSurface(encoderSurface)
        return initialClamped
    }

    private fun setEncoderSurface(encoderSurface: Surface) {
        assertOwner()
        check(output == EGL14.EGL_NO_SURFACE)
        output = EGL14.eglCreateWindowSurface(display, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        requireNative(output != EGL14.EGL_NO_SURFACE)
        val size = IntArray(1)
        requireNative(EGL14.eglQuerySurface(display, output, EGL14.EGL_WIDTH, size, 0) && size[0] == canvasWidth)
        requireNative(EGL14.eglQuerySurface(display, output, EGL14.EGL_HEIGHT, size, 0) && size[0] == canvasHeight)
        current(parking)
    }

    fun clampSourceSize(requested: BasicCaptureSize): BasicCaptureSize {
        assertOwner()
        return BasicDisplayTexturePolicy.clampSourceSize(requested, maxTextureSize)
    }

    fun updateSourceSize(width: Int, height: Int) {
        assertOwner()
        if (width <= 0 || height <= 0) return
        sourceWidth = width
        sourceHeight = height
        requireNotNull(sourceTexture).setDefaultBufferSize(width, height)
    }

    fun updateDisplayRotation(rotation: Int) {
        assertOwner()
        currentRotation = rotation
    }

    fun resetCadence() {
        assertOwner()
        cadence.reset()
    }

    fun clearEncoderSurface() {
        assertOwner()
        if (output == EGL14.EGL_NO_SURFACE) return
        current(parking)
        GLES20.glFinish()
        checkGl()
        requireNative(EGL14.eglDestroySurface(display, output))
        output = EGL14.EGL_NO_SURFACE
    }

    fun pump(encode: Boolean, earliestFrameNs: Long): Boolean {
        assertOwner()
        val latched = latch()
        if (!encode || !hasLatchedFrame) return latched
        val now = System.nanoTime()
        if (now < earliestFrameNs) return latched
        var presented = 0
        while (presented < RegionFrameCadence.MAX_TICKS_PER_PUMP) {
            val tickNs = cadence.due(now, now) ?: break
            if (presented > 0) {
                try {
                    Thread.sleep(RegionFrameCadence.CATCH_UP_SPACING_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw RecordingFailure(RecordingError.CANCELLED)
                }
            }
            requireNative(output != EGL14.EGL_NO_SURFACE)
            current(output)
            draw()
            requireNative(EGLExt.eglPresentationTimeANDROID(display, output, tickNs))
            requireNative(EGL14.eglSwapBuffers(display, output))
            current(parking)
            cadence.presented()
            presented++
        }
        return latched || presented > 0
    }

    private fun latch(): Boolean {
        if (!framePending.getAndSet(false)) return false
        current(parking)
        val image = requireNotNull(sourceTexture)
        image.updateTexImage()
        image.getTransformMatrix(transform)
        if (transform.any { !it.isFinite() }) throw RecordingFailure(RecordingError.PROFILE_UNSUPPORTED)
        hasLatchedFrame = true
        return true
    }

    private fun draw() {
        val viewport = BasicDisplayTexturePolicy.resolveViewport(
            canvasWidth = canvasWidth,
            canvasHeight = canvasHeight,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
            initialRotation = initialRotation,
            currentRotation = currentRotation,
        )
        if (viewport.x != 0 || viewport.y != 0 || viewport.width != canvasWidth || viewport.height != canvasHeight) {
            val zeroChannel = 0f
            GLES20.glViewport(0, 0, canvasWidth, canvasHeight)
            GLES20.glClearColor(zeroChannel, zeroChannel, zeroChannel, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }
        GLES20.glViewport(viewport.x, viewport.y, viewport.width, viewport.height)
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
        GLES20.glUniform1i(samplerLocation, 0)
        GLES20.glUniformMatrix4fv(transformLocation, 1, false, transform, 0)
        vertices.position(0)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, vertices)
        GLES20.glEnableVertexAttribArray(positionLocation)
        val texCoords = texCoordsByQuarterTurn[viewport.quarterTurnsCcw]
        texCoords.position(0)
        GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glEnableVertexAttribArray(texCoordLocation)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(texCoordLocation)
        GLES20.glDisableVertexAttribArray(positionLocation)
        checkGl()
    }

    fun release(): Boolean {
        assertOwner()
        if (released) return true
        var confirmed = !releaseUncertain
        fun releasePart(action: () -> Unit) {
            try {
                action()
            } catch (_: Exception) {
                confirmed = false
                releaseUncertain = true
            }
        }
        releasePart { clearEncoderSurface() }
        releasePart { source?.release(); source = null }
        releasePart { sourceTexture?.setOnFrameAvailableListener(null); sourceTexture?.release(); sourceTexture = null }
        if (context != EGL14.EGL_NO_CONTEXT && parking != EGL14.EGL_NO_SURFACE) {
            releasePart {
                current(parking)
                if (program != 0) { GLES20.glDeleteProgram(program); program = 0 }
                if (texture != 0) { GLES20.glDeleteTextures(1, intArrayOf(texture), 0); texture = 0 }
                GLES20.glFinish()
                checkGl()
            }
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            releasePart { requireNative(EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)) }
            if (parking != EGL14.EGL_NO_SURFACE) releasePart { requireNative(EGL14.eglDestroySurface(display, parking)); parking = EGL14.EGL_NO_SURFACE }
            if (context != EGL14.EGL_NO_CONTEXT) releasePart { requireNative(EGL14.eglDestroyContext(display, context)); context = EGL14.EGL_NO_CONTEXT }
            releasePart { requireNative(EGL14.eglTerminate(display)); display = EGL14.EGL_NO_DISPLAY }
            releasePart { requireNative(EGL14.eglReleaseThread()) }
        }
        released = confirmed
        return confirmed
    }

    private fun createProgram(): Int {
        val vertex = compile(
            GLES20.GL_VERTEX_SHADER,
            """
            attribute vec2 position;
            attribute vec2 texCoord;
            uniform mat4 sourceTransform;
            varying highp vec2 uv;
            void main() {
                uv = (sourceTransform * vec4(texCoord, 0.0, 1.0)).xy;
                gl_Position = vec4(position, 0.0, 1.0);
            }
            """.trimIndent(),
        )
        var fragment = 0
        var linked = 0
        try {
            fragment = compile(
                GLES20.GL_FRAGMENT_SHADER,
                """
                #extension GL_OES_EGL_image_external : require
                precision highp float;
                uniform samplerExternalOES sourceImage;
                varying highp vec2 uv;
                void main() { gl_FragColor = texture2D(sourceImage, uv); }
                """.trimIndent(),
            )
            linked = GLES20.glCreateProgram()
            requireNative(linked != 0)
            GLES20.glAttachShader(linked, vertex)
            GLES20.glAttachShader(linked, fragment)
            GLES20.glLinkProgram(linked)
            val status = IntArray(1)
            GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, status, 0)
            requireNative(status[0] == GLES20.GL_TRUE)
            return linked
        } catch (error: RuntimeException) {
            if (linked != 0) GLES20.glDeleteProgram(linked)
            throw error
        } finally {
            GLES20.glDeleteShader(vertex)
            if (fragment != 0) GLES20.glDeleteShader(fragment)
        }
    }

    private fun compile(type: Int, text: String): Int {
        val shader = GLES20.glCreateShader(type)
        requireNative(shader != 0)
        try {
            GLES20.glShaderSource(shader, text)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            requireNative(status[0] == GLES20.GL_TRUE)
            return shader
        } catch (error: RuntimeException) {
            GLES20.glDeleteShader(shader)
            throw error
        }
    }

    private fun current(surface: EGLSurface) {
        requireNative(EGL14.eglMakeCurrent(display, surface, surface, context))
    }

    private fun checkGl() {
        requireNative(GLES20.glGetError() == GLES20.GL_NO_ERROR)
    }

    private fun assertOwner() {
        check(Thread.currentThread() === owner)
    }

    private fun requireNative(value: Boolean) {
        if (!value) fail()
    }

    private fun fail(): Nothing = throw RecordingFailure(RecordingError.CAPTURE_UNAVAILABLE)

    private companion object {
        const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}
