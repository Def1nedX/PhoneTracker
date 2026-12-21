package ru.def1ned.phonetracker

import kotlin.math.*

data class Vec3(val x: Float, val y: Float, val z: Float)
data class Quaternion(val x: Float, val y: Float, val z: Float, val w: Float) {
    // Intrinsic Y-X-Z: R = Ry(yaw) Rx(pitch) Rz(roll).
    fun angles(): Vec3 {
        val s = (2f * (w*x - y*z)).coerceIn(-1f, 1f)
        val singular = abs(s) > 0.999999f
        val yaw = if (singular) atan2(2f*(w*y - x*z), 1f - 2f*(y*y + z*z))
                  else atan2(2f*(x*z + w*y), 1f - 2f*(x*x + y*y))
        val roll = if (singular) 0f else atan2(2f*(x*y + w*z), 1f - 2f*(x*x + z*z))
        val deg = (180 / PI).toFloat()
        return Vec3(asin(s)*deg, yaw*deg, roll*deg)
    }

    fun rotate(v: Vec3): Vec3 {
        val a = 2*(y*v.z - z*v.y)
        val b = 2*(z*v.x - x*v.z)
        val c = 2*(x*v.y - y*v.x)
        return Vec3(v.x+w*a+y*c-z*b, v.y+w*b+z*a-x*c, v.z+w*c+x*b-y*a)
    }
}

internal fun Quaternion.inverse() = Quaternion(-x,-y,-z,w)
internal fun Quaternion.unit(): Quaternion {
    val n = sqrt(x*x + y*y + z*z + w*w)
    return Quaternion(x/n,y/n,z/n,w/n)
}
internal operator fun Quaternion.times(b: Quaternion) = Quaternion(
    w*b.x + x*b.w + y*b.z - z*b.y,
    w*b.y - x*b.z + y*b.w + z*b.x,
    w*b.z + x*b.y - y*b.x + z*b.w,
    w*b.w - x*b.x - y*b.y - z*b.z
).unit()

data class Transform(val position: Vec3, val orientation: Quaternion)
enum class Tracking { TRACKING, PAUSED, STOPPED }

data class PoseData(val timestampNs: Long, val state: Tracking, val transform: Transform?,
                    val arTimestampNs: Long = timestampNs,
                    val epoch: Long = 1L,
                    val sourceNs: Long = 0L,
                    val visualNs: Long = 0L,
                    val quality: String = if (transform == null) "LOST" else "TRACKING",
                    val reason: String = "",
                    val gyroHz: Int = 0,
                    val accelHz: Int = 0,
                    val cameraHz: Int = 0,
                    val poseHz: Int = 0,
                    val correctionM: Float = 0f) {
    val predicted get() = timestampNs > arTimestampNs && transform != null
    init { require((state == Tracking.TRACKING) == (transform != null)) }
}
