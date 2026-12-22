package ru.def1ned.phonetracker

import kotlin.math.cos
import kotlin.math.sin

internal data class SceneView(val center: Vec3, val worldFromOptical: Quaternion) {
    fun local(point: Vec3) = worldFromOptical.inverse().rotate(point - center)

    fun phonePose(sensorDegrees: Int): Transform =
        Transform(center, worldFromOptical * opticalFromPhone(sensorDegrees))

    companion object {
        fun of(pose: Transform, sensorDegrees: Int) =
            SceneView(pose.position, pose.orientation * opticalFromPhone(sensorDegrees).inverse())
    }
}

private fun opticalFromPhone(sensorDegrees: Int): Quaternion {
    val angle = -Math.toRadians(sensorDegrees.toDouble()) / 2
    return Quaternion(0f, 0f, sin(angle).toFloat(), cos(angle).toFloat()) * Quaternion(1f, 0f, 0f, 0f)
}

internal data class SceneRay(val view: SceneView, val ray: Vec3) {
    fun intersect(other: SceneRay): Vec3? {
        val offset = other.view.center - view.center
        if (offset.length() < .045f) return null
        val a = view.worldFromOptical.rotate(ray) * (1f / ray.length())
        val b = other.view.worldFromOptical.rotate(other.ray) * (1f / other.ray.length())
        val cosine = dot(a, b)
        val determinant = 1f - cosine*cosine
        if (determinant < .0005f) return null
        val first = (dot(offset,a) - cosine*dot(offset,b)) / determinant
        val second = (cosine*dot(offset,a) - dot(offset,b)) / determinant
        if (first !in .12f..6f || second !in .12f..6f) return null
        val p = view.center + a*first
        val q = other.view.center + b*second
        return ((p + q)*.5f).takeIf { (p-q).length() < .006f + .004f*first }
    }
}

private fun dot(a: Vec3, b: Vec3) = a.x*b.x + a.y*b.y + a.z*b.z
