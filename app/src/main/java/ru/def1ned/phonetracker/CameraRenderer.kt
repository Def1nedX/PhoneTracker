package ru.def1ned.phonetracker

import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Pose
import com.google.ar.core.Session
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Attach to a GLSurfaceView configured with setEGLContextClientVersion(3). */
class CameraRenderer(
    val tracker: ArCoreTracker,
    val rotation: () -> Int,
    val error: (String) -> Unit
) : GLSurfaceView.Renderer {
    @Volatile var observeFrame: ((com.google.ar.core.Frame) -> Unit)? = null
    private val restarting = AtomicBoolean(true)
    private var failed = false
    private var registered: Session? = null
    private var width = 0
    private var height = 0
    private var displayRotation = -1
    private var updateUv = true
    private val texture = IntArray(1)
    private var background = 0
    private var axes = 0
    private var mvpLocation = -1

    private val quad = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val uv = floats(*FloatArray(8))
    private val endpoints = floats(
        0f, 0f, 0f, 0.1f, 0f, 0f,
        0f, 0f, 0f, 0f, 0.1f, 0f,
        0f, 0f, 0f, 0f, 0f, 0.1f
    )
    private val colors = floats(
        1f, 0f, 0f, 1f, 0f, 0f,
        0f, 1f, 0f, 0f, 1f, 0f,
        0f, 0f, 1f, 0f, 0f, 1f
    )
    private val model = FloatArray(16)
    private val view = FloatArray(16)
    private val projection = FloatArray(16)
    private val modelView = FloatArray(16)
    private val mvp = FloatArray(16)

    // The UI thread only signals; registration and error handling stay on the GL thread.
    fun restart() = restarting.set(true)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        registered = null
        background = 0
        axes = 0
        failed = false
        restarting.set(false)
        glClearColor(0f, 0f, 0f, 1f)
        try {
            initialize()
        } catch (e: Exception) {
            report(e)
        }
    }

    private fun initialize() {
        if (background == 0) {
            // GLSL ES 1.00 also works on ES 3 devices without the ESSL3 OES extension.
            background = program(
                """
                attribute vec2 position;
                attribute vec2 data;
                varying vec2 texCoord;
                void main() {
                    gl_Position = vec4(position, 0.0, 1.0);
                    texCoord = data;
                }
                """,
                """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES cameraTexture;
                varying vec2 texCoord;
                void main() { gl_FragColor = texture2D(cameraTexture, texCoord); }
                """
            )
            glUseProgram(background)
            glUniform1i(glGetUniformLocation(background, "cameraTexture"), 0)
            glGenTextures(1, texture, 0)
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture[0])
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        }
        if (axes == 0) {
            axes = program(
                """
                attribute vec3 position;
                attribute vec3 data;
                uniform mat4 mvp;
                varying vec3 color;
                void main() {
                    gl_Position = mvp * vec4(position, 1.0);
                    color = data;
                }
                """,
                """
                precision mediump float;
                varying vec3 color;
                void main() { gl_FragColor = vec4(color, 1.0); }
                """
            )
            mvpLocation = glGetUniformLocation(axes, "mvp")
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        this.width = width
        this.height = height
        displayRotation = -1
        glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (restarting.getAndSet(false)) {
            registered = null
            failed = false
        }
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        if (failed || width <= 0 || height <= 0) return
        val session = tracker.session ?: return
        try {
            if (registered !== session) {
                initialize()
                session.setCameraTextureNames(texture)
                registered = session
                displayRotation = -1
            }
            val current = rotation()
            if (current != displayRotation) {
                session.setDisplayGeometry(current, width, height)
                displayRotation = current
                updateUv = true
            }
            val frame = session.update()
            if (frame.hasDisplayGeometryChanged()) updateUv = true
            if (frame.timestamp == 0L) return
            val origin = tracker.accept(frame)
            observeFrame?.invoke(frame)
            if (updateUv) {
                quad.rewind()
                uv.rewind()
                frame.transformCoordinates2d(
                    Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad,
                    Coordinates2d.TEXTURE_NORMALIZED, uv
                )
                updateUv = false
            }
            glDisable(GL_DEPTH_TEST)
            glUseProgram(background)
            glActiveTexture(GL_TEXTURE0)
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture[0])
            draw(GL_TRIANGLE_STRIP, 2, quad, uv)
            if (origin != null) drawAxes(frame.camera, origin)
        } catch (e: Exception) {
            report(e)
        }
    }

    private fun drawAxes(camera: Camera, origin: Pose) {
        origin.toMatrix(model, 0)
        camera.getViewMatrix(view, 0)
        camera.getProjectionMatrix(projection, 0, 0.02f, 100f)
        Matrix.multiplyMM(modelView, 0, view, 0, model, 0)
        Matrix.multiplyMM(mvp, 0, projection, 0, modelView, 0)
        // The last column is the clip-space origin. At calibration it is at the camera.
        val w = mvp[15]
        if (w <= 0f || (12..14).any { mvp[it] !in -w..w }) return
        glUseProgram(axes)
        glUniformMatrix4fv(mvpLocation, 1, false, mvp, 0)
        glEnable(GL_DEPTH_TEST)
        glLineWidth(3f)
        draw(GL_LINES, 3, endpoints, colors)
    }

    private fun draw(mode: Int, size: Int, positions: FloatBuffer, data: FloatBuffer) {
        positions.rewind()
        data.rewind()
        glVertexAttribPointer(0, size, GL_FLOAT, false, 0, positions)
        glVertexAttribPointer(1, size, GL_FLOAT, false, 0, data)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(mode, 0, positions.capacity() / size)
        glDisableVertexAttribArray(0)
        glDisableVertexAttribArray(1)
    }

    private fun program(vertex: String, fragment: String): Int {
        val id = glCreateProgram()
        val status = IntArray(1)
        fun attach(type: Int, source: String) {
            val shader = glCreateShader(type)
            try {
                glShaderSource(shader, source.trimIndent())
                glCompileShader(shader)
                glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
                check(status[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
                glAttachShader(id, shader)
            } finally {
                glDeleteShader(shader)
            }
        }
        try {
            attach(GL_VERTEX_SHADER, vertex)
            attach(GL_FRAGMENT_SHADER, fragment)
            glBindAttribLocation(id, 0, "position")
            glBindAttribLocation(id, 1, "data")
            glLinkProgram(id)
            glGetProgramiv(id, GL_LINK_STATUS, status, 0)
            check(status[0] == GL_TRUE) { glGetProgramInfoLog(id) }
            return id
        } catch (e: Exception) {
            glDeleteProgram(id)
            throw e
        }
    }

    private fun report(e: Exception) {
        failed = true
        error(e.message ?: e.javaClass.simpleName)
    }

    private fun floats(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(values); rewind() }
}
