package ru.def1ned.phonetracker

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGL14.*
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.os.Handler
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

internal data class TagPreviewTarget(val surface: Surface, val width: Int, val height: Int, val rotation: Int)

/** Offscreen surface for a high-speed session. Open, read and close on the same thread. */
internal class CameraProbeTexture(
    private val width: Int = 160,
    private val height: Int = 120,
    private val packedLuma: Boolean = false
) : AutoCloseable {
    private var display = EGL_NO_DISPLAY
    private var context = EGL_NO_CONTEXT
    private var pbuffer = EGL_NO_SURFACE
    private var window = EGL_NO_SURFACE
    private var windowSurface: Surface? = null
    private var config: android.opengl.EGLConfig? = null
    private var readProgram = 0
    private var videoProgram = 0
    private var texture: SurfaceTexture? = null
    private var output: Surface? = null
    private val readWidth = if (packedLuma) width / 4 else width
    private val pixels = ByteBuffer.allocateDirect(readWidth * height * 4)
    private val transform = FloatArray(16)
    private val sensorCrop = FloatArray(16).apply { this[10] = 1f; this[15] = 1f }
    private val vertices = ByteBuffer.allocateDirect(6 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f))
            rewind()
        }
    val gpu get() = glGetString(GL_RENDERER).orEmpty()

    fun open(width: Int, height: Int, handler: Handler, frame: (SurfaceTexture) -> Unit): Surface {
        require(!packedLuma || this.width % 4 == 0)
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        check(display != EGL_NO_DISPLAY && eglInitialize(display, null, 0, null, 0)) { "EGL: инициализация" }
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val surfaceType = if (packedLuma) EGL_PBUFFER_BIT or EGL_WINDOW_BIT else EGL_PBUFFER_BIT
        val attrs = intArrayOf(EGL_SURFACE_TYPE, surfaceType, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE)
        check(eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] == 1) { "EGL: конфигурация" }
        config = configs[0]
        context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
        pbuffer = eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL_WIDTH, readWidth, EGL_HEIGHT, this.height, EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT && pbuffer != EGL_NO_SURFACE &&
            eglMakeCurrent(display, pbuffer, pbuffer, context)) { "EGL: контекст" }
        val program = program("""
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES image;
            uniform mat4 transform;
            varying vec2 uv;
            float luma(vec2 p) {
                vec2 mapped = (transform * vec4(p, 0.0, 1.0)).xy;
                return dot(texture2D(image, mapped).rgb, vec3(0.299, 0.587, 0.114));
            }
            void main() {
                ${if (packedLuma) """
                // Four adjacent luma samples per RGBA pixel. Readback starts at the top sensor row.
                vec2 p = uv;
                vec2 dx = vec2(1.0 / ${this.width}.0, 0.0);
                gl_FragColor = vec4(luma(p - 1.5 * dx), luma(p - 0.5 * dx),
                                   luma(p + 0.5 * dx), luma(p + 1.5 * dx));
                """ else """
                float y = luma(uv);
                gl_FragColor = vec4(y, y, y, 1.0);
                """}
            }
        """)
        readProgram = program
        glUseProgram(program)
        transformLocation = glGetUniformLocation(program, "transform")
        glUniform1i(glGetUniformLocation(program, "image"), 0)
        bindPosition(program)
        glViewport(0, 0, readWidth, this.height)
        if (packedLuma) glDisable(GL_DITHER)
        val name = IntArray(1)
        glGenTextures(1, name, 0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, name[0])
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        val source = SurfaceTexture(name[0])
        texture = source
        source.setDefaultBufferSize(width, height)
        source.setOnFrameAvailableListener({ frame(it) }, handler)
        return Surface(source).also { output = it }
    }

    private var transformLocation = -1
    private var videoCrop = -1
    private var videoRotation = -1

    fun read(source: SurfaceTexture, luma: ByteArray? = null) {
        source.getTransformMatrix(transform)
        // The producer can rotate or reflect the sampling quad for preview.
        // Here the detector and Camera2 intrinsics both use the unrotated buffer axes.
        if (packedLuma) {
            sensorCrop[0] = abs(transform[0]) + abs(transform[4])
            sensorCrop[5] = abs(transform[1]) + abs(transform[5])
            sensorCrop[12] = transform[12] + minOf(0f, transform[0]) + minOf(0f, transform[4])
            sensorCrop[13] = transform[13] + minOf(0f, transform[1]) + minOf(0f, transform[5])
        }
        glUseProgram(readProgram)
        bindPosition(readProgram)
        glViewport(0, 0, readWidth, height)
        glUniformMatrix4fv(transformLocation, 1, false, if (packedLuma) sensorCrop else transform, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        pixels.clear()
        glReadPixels(0, 0, readWidth, height, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        check(glGetError() == GL_NO_ERROR) { "OpenGL: чтение кадра" }
        if (luma != null) {
            require(packedLuma && luma.size == pixels.capacity())
            pixels.rewind()
            pixels.get(luma)
        }
    }

    fun preview(target: TagPreviewTarget?, sensorDegrees: Int): Boolean {
        if (target?.surface !== windowSurface) {
            releaseWindow()
            if (target != null && target.surface.isValid) {
                window = eglCreateWindowSurface(display, config, target.surface, intArrayOf(EGL_NONE), 0)
                if (window != EGL_NO_SURFACE) windowSurface = target.surface
            }
        }
        if (target == null || window == EGL_NO_SURFACE) return false
        if (!eglMakeCurrent(display, window, window, context)) {
            releaseWindow()
            return false
        }
        return try {
            if (videoProgram == 0) {
                videoProgram = program("""
                    #extension GL_OES_EGL_image_external : require
                    precision highp float;
                    uniform samplerExternalOES image;
                    uniform mat4 crop;
                    uniform int rotation;
                    varying vec2 uv;
                    void main() {
                        vec2 p = vec2(uv.x, 1.0 - uv.y);
                        if (rotation == 1) p = vec2(p.y, 1.0 - p.x);
                        else if (rotation == 2) p = vec2(1.0 - p.x, 1.0 - p.y);
                        else if (rotation == 3) p = vec2(1.0 - p.y, p.x);
                        gl_FragColor = texture2D(image, (crop * vec4(p, 0.0, 1.0)).xy);
                    }
                """)
                videoCrop = glGetUniformLocation(videoProgram,"crop")
                videoRotation = glGetUniformLocation(videoProgram,"rotation")
                eglSwapInterval(display,0)
            }
            val turns = ((sensorDegrees / 90 - target.rotation) % 4 + 4) % 4
            val w = if (turns % 2 == 0) width else height
            val h = if (turns % 2 == 0) height else width
            val scale = min(target.width.toDouble()/w, target.height.toDouble()/h)
            val fitW = (w*scale).roundToInt()
            val fitH = (h*scale).roundToInt()
            glClearColor(.035f,.055f,.08f,1f)
            glClear(GL_COLOR_BUFFER_BIT)
            glViewport((target.width-fitW)/2,(target.height-fitH)/2,fitW,fitH)
            glUseProgram(videoProgram)
            bindPosition(videoProgram)
            glUniformMatrix4fv(videoCrop,1,false,sensorCrop,0)
            glUniform1i(videoRotation,turns)
            glDrawArrays(GL_TRIANGLES,0,3)
            eglSwapBuffers(display,window)
        } finally {
            check(eglMakeCurrent(display,pbuffer,pbuffer,context)) { "EGL: возврат к обработке кадра" }
        }
    }

    private fun releaseWindow() {
        if (window != EGL_NO_SURFACE) eglDestroySurface(display,window)
        window = EGL_NO_SURFACE
        windowSurface = null
    }

    private fun bindPosition(program: Int) {
        val point = glGetAttribLocation(program,"point")
        glVertexAttribPointer(point,2,GL_FLOAT,false,0,vertices)
        glEnableVertexAttribArray(point)
    }

    private fun program(fragment: String): Int {
        val program = glCreateProgram()
        val vertex = shader(GL_VERTEX_SHADER, """
            attribute vec2 point;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(point, 0.0, 1.0);
                uv = point * 0.5 + 0.5;
            }
        """)
        val pixel = shader(GL_FRAGMENT_SHADER,fragment)
        glAttachShader(program,vertex)
        glAttachShader(program,pixel)
        glLinkProgram(program)
        glDeleteShader(vertex)
        glDeleteShader(pixel)
        val linked = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, linked, 0)
        check(linked[0] == GL_TRUE) { glGetProgramInfoLog(program) }
        return program
    }

    private fun shader(kind: Int, code: String): Int {
        val shader = glCreateShader(kind)
        glShaderSource(shader, code.trimIndent())
        glCompileShader(shader)
        val success = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, success, 0)
        check(success[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
        return shader
    }

    override fun close() {
        output?.release()
        texture?.release()
        if (display != EGL_NO_DISPLAY) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
            releaseWindow()
            if (pbuffer != EGL_NO_SURFACE) eglDestroySurface(display, pbuffer)
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            eglTerminate(display)
        }
    }

}
