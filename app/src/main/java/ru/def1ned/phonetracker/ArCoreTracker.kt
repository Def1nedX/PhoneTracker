package ru.def1ned.phonetracker

import android.app.Activity
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import com.google.ar.core.*
import java.util.concurrent.atomic.AtomicBoolean

class ArCoreTracker(private val sample: (VisualFix, FrameRates, String) -> Unit) {
    private var realtime = false
    @Volatile var session: Session? = null
        private set
    private var requestedInstall = false
    private val processor = PoseProcessor()
    private val reset = AtomicBoolean()
    private var anchor: Anchor? = null
    private var lastCamera = 0L
    private var last = 0L
    private var meter = FrameMeter()
    lateinit var catalog: CameraCatalog
        private set
    var current: CameraMode? = null
        private set

    // Resume before starting the GL thread; pause only after it has stopped.
    fun resume(activity: Activity, request: CameraMode): Boolean {
        val ar = ArCoreApk.getInstance()
        if (session == null) {
            if (ar.requestInstall(activity, !requestedInstall) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                requestedInstall = true
                return false
            }
            session = Session(activity)
        }
        val active = checkNotNull(session)
        if (current == null) {
            val manager = checkNotNull(activity.getSystemService(CameraManager::class.java))
            catalog = CameraCatalog(active, manager)
            val candidates = request.rank(catalog.modes)
            check(candidates.isNotEmpty())
            for (mode in candidates) {
                try {
                    active.cameraConfig = catalog.config(mode)
                    configure(active, activity)
                    active.resume()
                    current = active.cameraConfig.mode()
                    break
                } catch (e: Exception) {
                    if (e is SecurityException || mode == candidates.last()) throw e
                    android.util.Log.w("PhoneTracker", "Cannot start ${mode.label}", e)
                    active.pause()
                }
            }
        } else active.resume()
        last = 0L
        lastCamera = 0L
        meter = FrameMeter()
        return true
    }

    private fun configure(active: Session, activity: Activity) {
        active.configure(active.config.apply {
            focusMode = Config.FocusMode.AUTO
            updateMode = Config.UpdateMode.BLOCKING
            planeFindingMode = Config.PlaneFindingMode.DISABLED
            lightEstimationMode = Config.LightEstimationMode.DISABLED
        })
        // Physical camera axes follow sensor readout, not the natural device axes.
        val manager = activity.getSystemService(CameraManager::class.java)
        val info = checkNotNull(manager).getCameraCharacteristics(active.cameraConfig.cameraId)
        realtime = info[CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE] ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    }

    private fun visualTime(frame: Frame, start: Long): Long {
        if (!realtime || start <= 0) return 0L
        val metadata = runCatching { frame.imageMetadata }.getOrNull()
        fun field(key: Int) = runCatching { metadata?.getLong(key) }.getOrNull()
        return exposureCenter(start, field(ImageMetadata.SENSOR_EXPOSURE_TIME),
            field(ImageMetadata.SENSOR_ROLLING_SHUTTER_SKEW), android.os.SystemClock.elapsedRealtimeNanos())
    }

    fun pause() {
        reset.set(false)
        session?.pause()
    }

    fun close(after: (() -> Unit)? = null) {
        anchor?.detach()
        anchor = null
        val old = session
        session = null
        current = null
        last = 0L
        Thread {
            try { old?.close() } finally { after?.invoke() }
        }.start()
    }

    fun resetOrigin() = reset.set(true)

    private fun Pose.transform() = Transform(Vec3(tx(), ty(), tz()), Quaternion(qx(), qy(), qz(), qw()))

    fun accept(frame: Frame): Pose? {
        val time = frame.timestamp
        val camera = frame.camera
        if (time <= last) return null
        val raw = frame.androidCameraTimestamp
        if (raw > 0 && raw <= lastCamera) return null
        if (raw > 0) lastCamera = raw
        last = time
        val cameraTime = raw.takeIf { it > 0L } ?: time
        val pose = if (camera.trackingState == TrackingState.TRACKING) frame.androidSensorPose else null
        var message = ""
        var calibrated = false
        if (reset.getAndSet(false)) {
            if (pose != null) {
                try {
                    val next = checkNotNull(session).createAnchor(pose)
                    anchor?.detach()
                    anchor = next
                    calibrated = true
                } catch (e: Exception) {
                    message = "Сброс не выполнен: ${e.javaClass.simpleName}"
                }
            } else message = "Повторите сброс при TRACKING"
        }
        val reference = anchor
        val state = when {
            camera.trackingState != TrackingState.TRACKING -> {
                message = camera.trackingFailureReason.name
                Tracking.valueOf(camera.trackingState.name)
            }
            reference != null && reference.trackingState != TrackingState.TRACKING -> {
                message = "Якорь недоступен • сбросьте начало"
                Tracking.PAUSED
            }
            else -> Tracking.TRACKING
        }
        val origin = if (state == Tracking.TRACKING) reference?.pose else null
        val result = if (state == Tracking.TRACKING) processor.relative(checkNotNull(pose).transform(), origin?.transform()) else null
        meter.record(cameraTime, System.nanoTime())
        val up = origin?.inverse()?.rotateVector(floatArrayOf(0f, 9.80665f, 0f))
        val gravity = if (up == null) Vec3(0f, 9.80665f, 0f) else Vec3(up[0], up[1], up[2])
        val sensorNs = visualTime(frame, raw)
        val reason = when {
            state != Tracking.TRACKING -> message
            !realtime -> "NO_REALTIME"
            sensorNs == 0L -> "BAD_CAMERA_TIME"
            else -> ""
        }
        val data = PoseData(time, state, result, sourceNs = sensorNs, visualNs = sensorNs, reason = reason)
        sample(VisualFix(data, sensorNs, gravity, calibrated,
            canBridge = state == Tracking.PAUSED && camera.trackingState == TrackingState.PAUSED &&
                (reference == null || reference.trackingState != TrackingState.STOPPED)), meter.rates, message)
        return origin
    }
}
