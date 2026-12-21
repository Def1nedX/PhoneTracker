package ru.def1ned.phonetracker

import android.hardware.*
import android.os.*
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.util.Locale
import kotlin.math.sqrt

/** Run manually on a compatible phone with camera permission already granted. */
class ImuRateTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private fun report(text: String) {
        instrumentation.sendStatus(2, Bundle().apply { putString("stream", "\n$text\n") })
    }

    private class Samples {
        var first = 0L
        var last = 0L
        val intervals = ArrayList<Long>()
        fun add(time: Long) {
            if (first == 0L) first = time else intervals.add(time - last)
            last = time
        }
        fun summary(): String {
            if (last <= first) return "no usable events"
            intervals.sort()
            return String.format(Locale.US, "n=%d Hz=%.2f p99_ms=%.3f max_ms=%.3f nonIncreasing=%d",
                intervals.size + 1, intervals.size * 1e9 / (last - first),
                intervals[intervals.size * 99 / 100] / 1e6, intervals.last() / 1e6, intervals.count { it <= 0 })
        }
    }

    @Test fun measureWithArCore() {
        val manager = checkNotNull(instrumentation.targetContext.getSystemService(SensorManager::class.java))
        val types = listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE_UNCALIBRATED, Sensor.TYPE_ACCELEROMETER_UNCALIBRATED,
            Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_MAGNETIC_FIELD)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            fun pose(): PoseData? {
                var value: PoseData? = null
                scenario.onActivity { value = it.trackingSnapshot() }
                return value
            }
            val deadline = SystemClock.elapsedRealtime() + 12000
            while (pose()?.state != Tracking.TRACKING && SystemClock.elapsedRealtime() < deadline) Thread.sleep(250)
            val thread = HandlerThread("ImuRateTest").apply { start() }
            val handler = Handler(thread.looper)
            val stats = types.associateWith { Samples() }
            val start = SystemClock.elapsedRealtimeNanos() + 1_500_000_000L
            val listener = object : SensorEventListener {
                override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
                override fun onSensorChanged(event: SensorEvent) {
                    if (event.timestamp in start until start + 10_000_000_000L) stats.getValue(event.sensor.type).add(event.timestamp)
                }
            }
            val poses = mutableListOf<PoseData>()
            try {
                for (type in types) {
                    val sensor = manager.getDefaultSensor(type) ?: continue
                    val ok = manager.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_FASTEST, 0, handler)
                    report("${sensor.name}: registered=$ok minDelay_us=${sensor.minDelay}")
                }
                Thread.sleep(1500)
                repeat(21) {
                    pose()?.let(poses::add)
                    Thread.sleep(500)
                }
            } finally {
                manager.unregisterListener(listener)
                thread.quitSafely()
                thread.join(2000)
            }
            stats.forEach { (type, samples) -> report("type=$type ${samples.summary()}") }
            report("ARCore polling: ${poses.size} samples, ${poses.count { it.state == Tracking.TRACKING }} tracking, ${poses.distinctBy { it.timestampNs }.size} unique, span_ns=${if (poses.isEmpty()) 0L else poses.last().timestampNs - poses.first().timestampNs}")
            report("quality=${poses.groupingBy { it.quality }.eachCount()} reasons=${poses.groupingBy { it.reason }.eachCount()} epochs=${poses.map { it.epoch }.distinct().size}")
            poses.lastOrNull()?.let { report("worker gyro=${it.gyroHz} accel=${it.accelHz} camera=${it.cameraHz} pose=${it.poseHz} Hz maxCorrectionM=${poses.maxOf { p -> p.correctionM }}") }
            check(poses.all { it.epoch > 0 && it.sourceNs >= it.visualNs && (it.transform != null) == (it.state == Tracking.TRACKING) })
            val segment = poses.filter { it.transform != null }.groupBy { it.epoch }.values.maxByOrNull { it.size }
            if (!segment.isNullOrEmpty()) {
                val origin = requireNotNull(segment.first().transform)
                val positions = segment.map { requireNotNull(it.transform).position }
                val errors = positions.map { p ->
                    val x = p.x - origin.position.x
                    val y = p.y - origin.position.y
                    val z = p.z - origin.position.z
                    sqrt(x*x + y*y + z*z)
                }
                report("stationary protocol only: n=${errors.size} rms_m=${sqrt(errors.map { it*it }.average())} max_m=${errors.maxOrNull()} return_m=${errors.last()}")
            }
            check(poses.any { it.transform != null })
            check(poses.distinctBy { it.timestampNs }.size >= 20)
            check(listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER).all { stats.getValue(it).intervals.isNotEmpty() })
        }
    }
}
