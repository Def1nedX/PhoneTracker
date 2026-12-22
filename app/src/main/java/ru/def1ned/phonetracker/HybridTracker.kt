package ru.def1ned.phonetracker

import android.content.Context
import android.hardware.*
import android.os.*
import kotlin.math.roundToInt

internal class Rate {
    private var start = 0L
    private var count = 0
    private var last = 0L
    private var hz = 0
    fun record(now: Long) {
        if (start == 0L || now - last > 1_000_000_000L) {
            start = now
            count = 0
            hz = 0
        } else count++
        last = now
        if (now - start >= 1_000_000_000L) {
            hz = (count * 1e9 / (now - start)).roundToInt()
            count = 0
            start = now
        }
    }
    fun at(now: Long) = if (now - last > 250_000_000L) 0 else hz
}

/** A generation owns listener registration, watchdog, IMU join and fusion on one looper. */
class HybridTracker(context: Context, private val send: (PoseData) -> Unit) {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val thread = HandlerThread("VR-IMU").apply { start() }
    private val handler = Handler(thread.looper)
    @Volatile private var stream: Stream? = null
    val latest get() = stream?.latest

    fun start(enabled: Boolean) {
        stop()
        val s = Stream()
        stream = s
        handler.post { if (stream === s) s.start(enabled) }
    }

    fun stop() {
        val old = stream ?: return
        stream = null
        handler.post {
            handler.removeCallbacks(old)
            manager?.unregisterListener(old)
            old.engine.stop()
        }
    }

    fun close(after: (() -> Unit)? = null) {
        stop()
        if (after != null) handler.post(after)
        thread.quitSafely()
    }

    fun accept(fix: VisualFix) {
        val s = stream ?: return
        handler.post { if (stream === s) s.correct(fix) }
    }

    private inner class Stream : SensorEventListener, Runnable {
        @Volatile var latest: PoseData? = null
        val engine = TrackingEngine(::publish)
        private val gyroRate = Rate()
        private val accelRate = Rate()
        private val cameraRate = Rate()
        private val poseRate = Rate()
        private var fallback = ""
        private val join = ImuJoin(engine::gap) { t, gyro, accel ->
            engine.imu(t, gyro, accel, SystemClock.elapsedRealtimeNanos())
        }

        fun start(enabled: Boolean) {
            handler.postDelayed(this, 10)
            fallback = if (enabled) "NO_IMU" else "IMU_OFF"
            if (!enabled || manager == null) return
            val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
            val accel = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            try {
                if (manager.registerListener(this, accel, 0, 0, handler) &&
                    manager.registerListener(this, gyro, 0, 0, handler)) fallback = ""
            } catch (_: SecurityException) { fallback = "IMU_PERMISSION" }
            if (fallback.isNotEmpty()) manager.unregisterListener(this)
        }

        override fun run() {
            if (stream !== this) return
            engine.tick(SystemClock.elapsedRealtimeNanos())
            handler.postDelayed(this, 10)
        }

        fun correct(fix: VisualFix) {
            val now = SystemClock.elapsedRealtimeNanos()
            cameraRate.record(now)
            engine.visual(fix, now)
        }

        private fun publish(pose: PoseData) {
            if (stream !== this && pose.reason != "LIFECYCLE") return
            val now = SystemClock.elapsedRealtimeNanos()
            if (pose.transform != null) poseRate.record(now)
            val packet = pose.copy(gyroHz = gyroRate.at(now), accelHz = accelRate.at(now),
                cameraHz = cameraRate.at(now), poseHz = if (pose.transform == null) 0 else poseRate.at(now),
                reason = pose.reason.ifEmpty { fallback })
            latest = packet
            send(packet)
        }

        override fun onSensorChanged(event: SensorEvent) {
            if (stream !== this || fallback.isNotEmpty()) return
            val now = SystemClock.elapsedRealtimeNanos()
            val t = event.timestamp
            if (t <= 0 || t > now || now - t > HORIZON) {
                join.clear("IMU_TIME")
                return
            }
            val v = event.values
            val gyro = event.sensor.type == Sensor.TYPE_GYROSCOPE
            if (join.add(gyro, t, Vec3(v[0],v[1],v[2]), event.sensor.maximumRange)) {
                (if (gyro) gyroRate else accelRate).record(now)
            }
        }
        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
            if (stream === this && accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) join.clear("IMU_UNRELIABLE")
        }
    }
}
