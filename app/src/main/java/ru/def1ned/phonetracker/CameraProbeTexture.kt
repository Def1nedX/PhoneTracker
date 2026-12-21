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

/** Offscreen surface for a high-speed session. All EGL and texture calls use the probe thread. */
internal class CameraProbeTexture : AutoCloseable {
    private var display = EGL_NO_DISPLAY
    private var context = EGL_NO_CONTEXT
    private var pbuffer = EGL_NO_SURFACE
    private var texture: SurfaceTexture? = null
    private var output: Surface? = null
    private val pixels = ByteBuffer.allocateDirect(WIDTH * HEIGHT * 4)
    private val transform = FloatArray(16)
    private val vertices = ByteBuffer.allocateDirect(6 * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f))
            rewind()
        }
    val gpu get() = glGetString(GL_RENDERER).orEmpty()

    fun open(width: Int, height: Int, handler: Handler, frame: (SurfaceTexture) -> Unit): Surface {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        check(display != EGL_NO_DISPLAY && eglInitialize(display, null, 0, null, 0)) { "EGL: инициализация" }
        val configs = arrayOfNulls<android.opengl.EGLConfig>(1)
        val count = IntArray(1)
        val attrs = intArrayOf(EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8, EGL_NONE)
        check(eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) && count[0] == 1) { "EGL: конфигурация" }
        context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
        pbuffer = eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL_WIDTH, WIDTH, EGL_HEIGHT, HEIGHT, EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT && pbuffer != EGL_NO_SURFACE &&
            eglMakeCurrent(display, pbuffer, pbuffer, context)) { "EGL: контекст" }
        val program = glCreateProgram()
        glAttachShader(program, shader(GL_VERTEX_SHADER, """
            attribute vec2 point;
            uniform mat4 transform;
            varying vec2 uv;
            void main() {
                gl_Position = vec4(point, 0.0, 1.0);
                uv = (transform * vec4(point * 0.5 + 0.5, 0.0, 1.0)).xy;
            }
        """))
        glAttachShader(program, shader(GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES image;
            varying vec2 uv;
            void main() {
                float luma = dot(texture2D(image, uv).rgb, vec3(0.299, 0.587, 0.114));
                gl_FragColor = vec4(luma, luma, luma, 1.0);
            }
        """))
        glLinkProgram(program)
        val linked = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, linked, 0)
        check(linked[0] == GL_TRUE) { glGetProgramInfoLog(program) }
        glUseProgram(program)
        transformLocation = glGetUniformLocation(program, "transform")
        glUniform1i(glGetUniformLocation(program, "image"), 0)
        val point = glGetAttribLocation(program, "point")
        glVertexAttribPointer(point, 2, GL_FLOAT, false, 0, vertices)
        glEnableVertexAttribArray(point)
        glViewport(0, 0, WIDTH, HEIGHT)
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

    fun read(source: SurfaceTexture) {
        source.getTransformMatrix(transform)
        glUniformMatrix4fv(transformLocation, 1, false, transform, 0)
        glDrawArrays(GL_TRIANGLES, 0, 3)
        pixels.clear()
        glReadPixels(0, 0, WIDTH, HEIGHT, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
        check(glGetError() == GL_NO_ERROR) { "OpenGL: чтение кадра" }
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
            if (pbuffer != EGL_NO_SURFACE) eglDestroySurface(display, pbuffer)
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            EGL14.eglReleaseThread()
            eglTerminate(display)
        }
    }

    private companion object {
        const val WIDTH = 160
        const val HEIGHT = 120
    }
}
