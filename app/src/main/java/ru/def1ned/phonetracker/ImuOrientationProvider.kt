package ru.def1ned.phonetracker

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock

internal data class OrientationSample(val timestampNs: Long, val orientation: Quaternion)

/** Android's rotation vector supplies orientation in the phone's natural device axes. */
internal class ImuOrientationProvider(context: Context) : TrackingProvider<OrientationSample> {
    private val manager = context.getSystemService(SensorManager::class.java)
    private var listener: SensorEventListener? = null
    private var origin: Quaternion? = null
    private var sample: OrientationSample? = null
    override val latest: OrientationSample?
        get() = sample?.takeIf { SystemClock.elapsedRealtimeNanos() - it.timestampNs in 0L..250_000_000L }

    override fun start(): Boolean {
        if (listener != null) return true
        val sensors = manager ?: return false
        val events = object : SensorEventListener {
            private val quaternion = FloatArray(4)

            override fun onSensorChanged(event: SensorEvent) {
                if (listener !== this || event.timestamp <= (sample?.timestampNs ?: 0L)) return
                if (SystemClock.elapsedRealtimeNanos() - event.timestamp !in 0L..250_000_000L) return
                SensorManager.getQuaternionFromVector(quaternion, event.values)
                val (w, x, y, z) = quaternion
                val norm = w*w + x*x + y*y + z*z
                if (norm !in .99f..1.01f) return
                val current = Quaternion(x, y, z, w)
                val base = origin ?: current.also { origin = it }
                sample = OrientationSample(event.timestamp, base.inverse() * current)
            }

            override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
        }
        for (type in listOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_ROTATION_VECTOR)) {
            val sensor = sensors.getDefaultSensor(type) ?: continue
            if (sensors.registerListener(events, sensor, SensorManager.SENSOR_DELAY_GAME)) {
                listener = events
                return true
            }
        }
        return false
    }

    override fun resetOrigin() {
        origin = null
        sample = null
    }

    override fun stop() {
        listener?.let { manager?.unregisterListener(it) }
        listener = null
        resetOrigin()
    }

    override fun close() = stop()
}
