package ru.def1ned.phonetracker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock.elapsedRealtimeNanos
import android.view.Surface

internal class CameraProbe(
    context: Context,
    private val mode: CameraProbeMode,
    private val seconds: Int,
    private val update: (String) -> Unit,
    private val done: (String) -> Unit
) {
    private val cameras = context.getSystemService(CameraManager::class.java)
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Camera2-Probe").apply { start() }
    private val worker = Handler(thread.looper)
    private var device: CameraDevice? = null
    private var opening = false
    private var closing = false
    private var finished = false
    private var result = ""
    private var reader: ImageReader? = null
    private var texture: CameraProbeTexture? = null
    private var firstFrameAt = 0L
    private var lastTextureNs = 0L
    private var rejectedTextures = 0L
    private var failedCaptures = 0L
    private var lostBuffers = 0L
    private var realtime = false
    private lateinit var report: CameraProbeReport
    private val gyro = ArrayDeque<Long>(128)
    private val accel = ArrayDeque<Long>(128)

    fun start() { worker.post { guarded { open() } } }
    fun stop() { worker.post { finish("Замер остановлен") } }

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val times = if (event.sensor.type == Sensor.TYPE_GYROSCOPE) gyro else accel
            if (times.size == 128) times.removeFirst()
            times.addLast(event.timestamp)
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    @SuppressLint("MissingPermission") // The activity checks CAMERA before starting.
    private fun open() {
        val manager = checkNotNull(cameras)
        realtime = manager.getCameraCharacteristics(mode.id)[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        report = CameraProbeReport(mode, realtime)
        if (realtime) {
            for (type in listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER)) {
                sensors?.getDefaultSensor(type)?.let { sensors.registerListener(listener, it, 0, 0, worker) }
            }
        }
        val width = mode.size.width
        val height = mode.size.height
        val surface = if (mode.highSpeed) {
            val gl = CameraProbeTexture().also { texture = it }
            gl.open(width, height, worker) { source ->
                guarded {
                    val start = elapsedRealtimeNanos()
                    source.updateTexImage()
                    val arrived = elapsedRealtimeNanos()
                    val ns = source.timestamp
                    if (ns > lastTextureNs) {
                        lastTextureNs = ns
                        gl.read(source)
                        frame(ns, start, arrived)
                    } else rejectedTextures++
                }
            }.also { report.renderer = gl.gpu }
        } else {
            val y = ByteArray(width * height)
            val images = ImageReader.newInstance(width, height, ImageFormat.YUV_420_888, 4)
            reader = images
            images.setOnImageAvailableListener({ source ->
                guarded {
                    // Drain in order. acquireLatestImage would hide part of the output under load.
                    source.acquireNextImage()?.use { image ->
                        val now = elapsedRealtimeNanos()
                        val plane = image.planes[0]
                        val data = plane.buffer
                        val offset = data.position()
                        for (row in 0 until height) {
                            data.position(offset + row * plane.rowStride)
                            data.get(y, row * width, width)
                        }
                        frame(image.timestamp, now, now)
                    }
                }
            }, worker)
            images.surface
        }
        manager.openCamera(mode.id, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                opening = false
                device = camera
                if (closing) camera.close()
                else guarded { configure(camera, surface) }
            }
            override fun onDisconnected(camera: CameraDevice) = cameraError(camera, "Камера отключилась")
            override fun onError(camera: CameraDevice, error: Int) = cameraError(camera, "Ошибка Camera2 ($error)")
            override fun onClosed(camera: CameraDevice) = release()
        }, worker)
        opening = true
        worker.postDelayed({
            if (report.startedNs == 0L) finish("Камера не начала выдавать кадры после прогрева за 10 с")
        }, 10_000)
    }

    private fun configure(camera: CameraDevice, surface: Surface) {
        val request = camera.createCaptureRequest(if (mode.highSpeed) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
            .apply {
                addTarget(surface)
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mode.fps)
            }.build()
        val type = if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
        camera.createCaptureSession(SessionConfiguration(type, listOf(OutputConfiguration(surface)),
            { worker.post(it) }, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (closing) {
                        session.close()
                        return
                    }
                    guarded {
                        if (session is CameraConstrainedHighSpeedCaptureSession) {
                            val burst = session.createHighSpeedRequestList(request)
                            report.requestRanges = burst.map { it[CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE] }
                                .distinct().joinToString()
                            session.setRepeatingBurst(burst, captures, worker)
                        } else session.setRepeatingRequest(request, captures, worker)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = finish("Сессия Camera2 отклонила этот режим")
            }))
    }

    private val captures = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, data: TotalCaptureResult) {
            if (closing || report.startedNs == 0L) return
            data[CaptureResult.SENSOR_TIMESTAMP]?.let { report.capture.record(it, mode.fps.upper) }
        }

        override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: android.hardware.camera2.CaptureFailure) {
            if (!closing && report.startedNs > 0L) failedCaptures++
        }

        override fun onCaptureBufferLost(session: CameraCaptureSession, request: CaptureRequest, target: Surface, frameNumber: Long) {
            if (!closing && report.startedNs > 0L) lostBuffers++
        }
    }

    private fun frame(ns: Long, started: Long, arrived: Long) {
        if (ns <= 0L) return
        val now = elapsedRealtimeNanos()
        if (firstFrameAt == 0L) {
            firstFrameAt = now
            main.post { update("Прогрев камеры · 2 с") }
        }
        if (now - firstFrameAt < 2_000_000_000L) return
        if (report.startedNs == 0L) {
            report.startedNs = now
            report.startedCpuMs = Process.getElapsedCpuTime()
            report.firstThermal = thermal()
            rejectedTextures = 0
            tick()
        }
        if (ns <= report.output.last) {
            report.output.record(ns, mode.fps.upper)
            return
        }
        report.output.record(ns, mode.fps.upper)
        report.processing.record(now - started)
        if (realtime) {
            report.arrival.record(arrived - ns)
            report.ready.record(now - ns)
            closest(gyro, ns)?.let(report.gyroDelta::record)
            closest(accel, ns)?.let(report.accelDelta::record)
        }
    }

    private fun closest(times: ArrayDeque<Long>, ns: Long): Long? {
        var best = Long.MAX_VALUE
        for (i in times.lastIndex downTo 0) {
            val delta = times[i] - ns
            best = minOf(best, kotlin.math.abs(delta))
            if (delta <= 0) break
        }
        return best.takeUnless { it == Long.MAX_VALUE }
    }

    private fun thermal() = power?.currentThermalStatus ?: -1

    private fun summary(now: Long) = report.snapshot(now, Process.getElapsedCpuTime(), thermal()) +
        "\nОшибок захвата $failedCaptures · потерянных буферов по Camera2 $lostBuffers" +
        if (mode.highSpeed) " · повторных уведомлений OES $rejectedTextures" else ""

    private fun tick() {
        if (closing) return
        val now = elapsedRealtimeNanos()
        if (now - report.startedNs >= seconds * 1_000_000_000L) finish("Замер завершён")
        else {
            if (report.output.count > 0) {
                val value = summary(now)
                main.post { update(value) }
            }
            worker.postDelayed({ tick() }, 1000)
        }
    }

    private fun guarded(action: () -> Unit) {
        if (closing) return
        try {
            action()
        } catch (e: Exception) {
            finish("${e.javaClass.simpleName} · ${e.message.orEmpty()}")
        }
    }

    private fun cameraError(camera: CameraDevice, message: String) {
        opening = false
        device = camera
        if (closing) camera.close() else finish(message)
    }

    private fun finish(message: String) {
        if (closing) return
        closing = true
        result = if (::report.isInitialized && report.startedNs > 0L)
            "$message\n\n${summary(elapsedRealtimeNanos())}" else "$message\n${mode.label}"
        sensors?.unregisterListener(listener)
        device?.close()
        if (device == null && !opening) release()
    }

    private fun release() {
        if (finished) return
        finished = true
        reader?.close()
        texture?.close()
        worker.removeCallbacksAndMessages(null)
        thread.quitSafely()
        main.post { done(result) }
    }
}
