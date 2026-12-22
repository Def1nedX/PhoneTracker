package ru.def1ned.phonetracker

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock.elapsedRealtimeNanos
import android.view.Surface

internal data class TagStatus(
    val mode: String = "", val cameraHz: Int = 0, val detectorHz: Int = 0,
    val processingMs: Double? = null, val lens: TagLens? = null, val rms: Double? = null,
    val preview: Bitmap? = null, val rotation: Int = 0, val detected: Boolean = false,
    val timing: String = "", val scenePoints: Int = 0, val gyroReference: Boolean = false,
    val videoHz: Int = 0, val liveVideo: Boolean = false, val sceneError: Boolean = false
)

private class QueuedTagFrame(
    val timestamp: Long, val arrival: Long, val ready: Long,
    val read: (ByteArray) -> Unit, val release: () -> Unit
) : AutoCloseable {
    override fun close() = release()
}

private data class TagMetadata(val result: TotalCaptureResult, val arrival: Long)

internal class AprilTagProvider(
    private val context: Context,
    private val send: (PoseData) -> Unit,
    private val onError: (String) -> Unit
) : TrackingProvider<PoseData> {
    private val manager = checkNotNull(context.getSystemService(CameraManager::class.java))
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var current: Run? = null
    @Volatile private var previewTarget: TagPreviewTarget? = null
    var config = TagConfig()
    var sceneSeed: SceneSeed? = null
    override val latest get() = current?.fusion?.latest
    val status get() = current?.status ?: TagStatus()

    fun preview(target: TagPreviewTarget?) {
        previewTarget = target
    }

    override fun start(): Boolean {
        if (current != null) return true
        if (!config.valid) return false
        val run = Run(config,sceneSeed)
        current = run
        run.fusion.start(true)
        run.camera.post { run.guard { run.open() } }
        return true
    }

    override fun resetOrigin() {
        current?.let { it.camera.post { if (current === it) it.coordinates.resetOrigin() } }
    }

    /** Complete on the main thread only after CameraDevice.onClosed, including stop during open. */
    fun release(after: () -> Unit) {
        val run = current ?: return after()
        current = null
        run.camera.post { run.stop(after) }
    }
    override fun stop() = release {}
    override fun close() = stop()

    // All state except the published snapshots and detector is confined to the camera looper.
    private inner class Run(val settings: TagConfig, private val seed: SceneSeed?) {
        private val cameraThread = HandlerThread("Tag-Camera2").apply { start() }
        val camera = Handler(cameraThread.looper)
        private val computeThread = HandlerThread("Tag-AprilTag").apply { start() }
        private val compute = Handler(computeThread.looper)
        private var detector: AprilTagDetector? = null
        private var scene: AprilTagScene? = null
        private var sceneWarning = false
        private var frameIndex = 0
        private val frames = TagFrames<QueuedTagFrame, TagMetadata>()
        private lateinit var mode: AprilTagCamera
        private lateinit var y: ByteArray
        private var reader: ImageReader? = null
        private var texture: CameraProbeTexture? = null
        private val pixelPool = ArrayDeque<ByteArray>()
        private var device: CameraDevice? = null
        private var session: CameraCaptureSession? = null
        private var opening = false
        private var failed = false
        private var onReleased: (() -> Unit)? = null
        private var fusionStopped = false
        private var busy = false
        private var lastImage = 0L
        private var lastPreview = 0L
        private var lastDone = 0L
        private var lastScenePose = 0L
        private var firstDone = 0L
        private val cameraRate = Rate()
        private val detectorRate = Rate()
        private val videoRate = Rate()
        private val timings = TagTimings()
        @Volatile private var measuredCameraHz = 0
        @Volatile var status = TagStatus()
        val coordinates = AprilTagCoordinates()
        val fusion = HybridTracker(context) { pose ->
            if (current === this || pose.state == Tracking.STOPPED) {
                val reason = if (pose.transform != null && !pose.reason.startsWith("APRILTAG"))
                    "APRILTAG_" + pose.reason.ifBlank { "IMU" } else pose.reason
                send(pose.copy(cameraHz = measuredCameraHz, reason = reason))
            }
        }

        fun guard(action: () -> Unit) {
            if (current !== this || failed) return
            try { action() } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            }
        }

        private fun fail(reason: String) {
            if (failed || current !== this) return
            failed = true
            main.post { if (current === this) onError("Camera2 + AprilTag · $reason") }
        }

        @SuppressLint("MissingPermission") // MainActivity checks CAMERA before every start.
        fun open() {
            mode = AprilTagCamera.select(manager, settings)
            status = TagStatus(mode.label, rotation = mode.rotation, gyroReference = mode.opticalCenterFromGyro != null,
                liveVideo = mode.highSpeed)
            val (w,h) = mode.size.width to mode.size.height
            y = ByteArray(w*h)
            val surface = if (mode.highSpeed) {
                repeat(4) { pixelPool.addLast(ByteArray(w*h)) }
                val gl = CameraProbeTexture(w,h,packedLuma = true).also { texture = it }
                gl.open(w,h,camera) { source -> guard { captureTexture(gl,source) } }
            } else openYuv(w,h)
            manager.openCamera(mode.id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    opening = false
                    device = d
                    if (current !== this@Run || failed) d.close() else guard { configure(d,surface) }
                }
                private fun error(d: CameraDevice, reason: String) {
                    opening = false
                    device = d
                    d.close()
                    fail(reason)
                }
                override fun onDisconnected(d: CameraDevice) = error(d,"Камера отключилась")
                override fun onError(d: CameraDevice, error: Int) = error(d,"Ошибка камеры $error")
                override fun onClosed(d: CameraDevice) {
                    device = null
                    if (onReleased != null) finish() else fail("Камера закрылась")
                }
            }, camera)
            opening = true
            tick()
            camera.postDelayed({ if (lastDone == 0L) fail("Нет кадров с метаданными за 10 с") },10_000)
        }

        private fun openYuv(w: Int, h: Int): Surface {
            // Three unmatched Images at most, plus two slots for acquireLatestImage.
            val images = ImageReader.newInstance(w,h,ImageFormat.YUV_420_888,5)
            reader = images
            images.setOnImageAvailableListener({ source ->
                guard {
                    val image = source.acquireLatestImage() ?: return@guard
                    val arrival = elapsedRealtimeNanos()
                    enqueue(QueuedTagFrame(image.timestamp,arrival,arrival, { output ->
                        val r = image.cropRect
                        check(image.width == w && image.height == h &&
                            r.left == 0 && r.top == 0 && r.right == w && r.bottom == h) {
                            "Неожиданная обрезка YUV"
                        }
                        val plane = image.planes[0]
                        copyLuma(plane.buffer,plane.rowStride,plane.pixelStride,w,h,output)
                    }, image::close))
                }
            }, camera)
            return images.surface
        }

        private fun captureTexture(gl: CameraProbeTexture, source: SurfaceTexture) {
            val arrival = elapsedRealtimeNanos()
            source.updateTexImage()
            val timestamp = source.timestamp
            if (timestamp <= lastImage) return
            val pixels = pixelPool.removeFirst()
            try {
                gl.read(source,pixels)
            } catch (e: Exception) {
                pixelPool.addLast(pixels)
                throw e
            }
            enqueue(QueuedTagFrame(timestamp,arrival,elapsedRealtimeNanos(), { pixels.copyInto(it) },
                { pixelPool.addLast(pixels) }))
            if (gl.preview(previewTarget,mode.rotation)) videoRate.record(elapsedRealtimeNanos())
        }

        private fun enqueue(frame: QueuedTagFrame) {
            if (frame.timestamp <= lastImage) return frame.close()
            lastImage = frame.timestamp
            cameraRate.record(frame.arrival)
            frames.image(frame.timestamp,frame)
            pump()
        }

        private fun tick() {
            if (current !== this || failed) return
            val now = elapsedRealtimeNanos()
            val lastPoseOrStart = lastScenePose.takeIf { it > 0L } ?: firstDone
            if (seed != null && lastPoseOrStart > 0L && now-lastPoseOrStart > 2_500_000_000L)
                return fail("Не удалось привязаться к карте сцены")
            if (lastDone != 0L && now-lastDone > 3_000_000_000L) return fail("Поток кадров остановлен")
            if (now-lastDone > 250_000_000L) {
                status = status.copy(cameraHz = cameraRate.at(now), detectorHz = 0,
                    processingMs = null, rms = null, detected = false, preview = null, timing = "")
            }
            camera.postDelayed(::tick, 15)
        }

        private fun configure(d: CameraDevice, surface: Surface) {
            val request = mode.request(d,surface)
            val output = OutputConfiguration(surface)
            val callbacks = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (current !== this@Run || failed) return s.close()
                    session = s
                    guard {
                        if (mode.highSpeed) {
                            val hs = s as CameraConstrainedHighSpeedCaptureSession
                            hs.setRepeatingBurst(hs.createHighSpeedRequestList(request), captures, camera)
                        } else s.setRepeatingRequest(request, captures, camera)
                    }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    s.close()
                    fail("Устройство отклонило режим ${mode.label}")
                }
            }
            val type = if (mode.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
            d.createCaptureSession(SessionConfiguration(type,
                listOf(output), { camera.post(it) }, callbacks))
        }

        private val captures = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest,
                                            result: TotalCaptureResult) = guard {
                val t = result[CaptureResult.SENSOR_TIMESTAMP] ?: return@guard
                frames.metadata(t,TagMetadata(result,elapsedRealtimeNanos()))
                pump()
            }
        }

        private fun pump() {
            if (busy) return
            val (queued, metadata) = frames.latest() ?: return
            val result = metadata.result
            val w = mode.size.width
            val h = mode.size.height
            val timestamp = queued.timestamp
            val dequeued = elapsedRealtimeNanos()
            queued.use { it.read(y) }
            val copied = elapsedRealtimeNanos()
            val lens = mode.calibration(result,settings.lens)
            val now = elapsedRealtimeNanos()
            val sensorNs = if (mode.realtime) exposureCenter(timestamp,
                result[CaptureResult.SENSOR_EXPOSURE_TIME], result[CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW],now)
                else 0L
            val previewDue = !mode.highSpeed && now-lastPreview >= 100_000_000L
            busy = true
            compute.post {
                try {
                    val start = elapsedRealtimeNanos()
                    if (scene == null && !sceneWarning) try {
                        scene = AprilTagScene(seed)
                    } catch (e: LinkageError) {
                        sceneWarning = true
                    } catch (e: Exception) {
                        sceneWarning = true
                    }
                    val scanTag = seed == null && (scene?.mapped != true || frameIndex++ % 4 == 0)
                    val points = if (scanTag) {
                        val worker = detector ?: AprilTagDetector(when {
                            !mode.highSpeed -> 1f
                            w >= 1280 -> 3f
                            else -> 2f
                        }).also { detector = it }
                        worker.detect(y,w,h)
                    } else null
                    val solution = if (points != null && lens != null)
                        AprilTagGeometry.solve(points,settings.sideMm/1000,lens,mode.rotation) else null
                    val visual = scene?.update(y,w,h,lens,mode.rotation,solution?.phone,points,timestamp)
                    val optical = visual?.pose ?: solution?.phone
                    val phone = optical?.let {
                        val offset = mode.opticalCenterFromGyro
                        if (offset == null) it else it.copy(position = it.position - it.orientation.rotate(offset))
                    }
                    val solved = elapsedRealtimeNanos()
                    camera.post {
                        guard {
                            val done = elapsedRealtimeNanos()
                            lastDone = done
                            if (firstDone == 0L) firstDone = done
                            detectorRate.record(done)
                            measuredCameraHz = cameraRate.at(done)
                            // Include the wait for metadata and for the previous detection, even on UNKNOWN clocks.
                            val stale = done - queued.arrival !in 0L..HORIZON ||
                                sensorNs > 0L && done - sensorNs !in 0L..HORIZON
                            val badTime = mode.realtime && sensorNs == 0L
                            val reason = when {
                                badTime -> "BAD_CAMERA_TIME"
                                stale -> "STALE_FRAME"
                                lens == null -> "TAG_CALIBRATION"
                                visual?.pose != null && solution == null -> "APRILTAG_SCENE"
                                seed != null -> "SCENE_LOST"
                                points == null -> "TAG_LOST"
                                solution == null -> "TAG_UNRELIABLE"
                                sensorNs == 0L -> "APRILTAG_NO_REALTIME"
                                else -> "APRILTAG"
                            }
                            if (phone != null && !stale && !badTime) lastScenePose = done
                            coordinates.fix(timestamp,sensorNs,phone?.takeUnless { stale || badTime },reason,
                                canBridge = !stale && !badTime && lens != null)?.let(fusion::accept)
                            val published = elapsedRealtimeNanos()
                            val timing = timings.record(published, TagTiming(
                                (queued.arrival - sensorNs).takeIf { sensorNs > 0L && it >= 0L },
                                queued.ready - queued.arrival + copied - dequeued,
                                (metadata.arrival - queued.ready).coerceAtLeast(0L),
                                (dequeued - maxOf(queued.ready, metadata.arrival)).coerceAtLeast(0L) + start - copied,
                                solved - start, published - solved,
                                (published - sensorNs).takeIf { sensorNs > 0L && it >= 0L }
                            ))
                            status = status.copy(cameraHz = cameraRate.at(done),detectorHz = detectorRate.at(done),
                                processingMs = (solved-start)/1e6, lens = lens, rms = solution?.rms,
                                detected = if (scanTag) points != null else status.detected, timing = timing,
                                scenePoints = visual?.landmarks ?: 0, videoHz = videoRate.at(done), sceneError = sceneWarning)
                        }
                    }
                    // Finish using the shared luma buffer before the camera pumps the next pair.
                    val preview = if (previewDue) tagPreview(y,w,h,points,solution != null) else null
                    camera.post {
                        guard {
                            if (preview != null) {
                                lastPreview = elapsedRealtimeNanos()
                                status = status.copy(preview = preview)
                            }
                            busy = false
                            pump()
                        }
                    }
                } catch (e: LinkageError) {
                    camera.post { fail("Не удалось загрузить AprilTag JNI · ${e.message}") }
                } catch (e: Exception) {
                    camera.post { fail(e.message ?: e.javaClass.simpleName) }
                }
            }
        }

        fun stop(after: () -> Unit) {
            onReleased = after
            fusion.close { camera.post { fusionStopped = true; finish() } }
            reader?.setOnImageAvailableListener(null,null)
            frames.close()
            compute.post {
                detector?.close()
                scene?.close()
            }
            computeThread.quitSafely()
            session?.close()
            device?.close()
            finish()
        }

        private fun finish() {
            if (opening || device != null || !fusionStopped) return
            val callback = onReleased ?: return
            onReleased = null
            reader?.close()
            texture?.close()
            cameraThread.quitSafely()
            main.post { callback() }
        }
    }
}
