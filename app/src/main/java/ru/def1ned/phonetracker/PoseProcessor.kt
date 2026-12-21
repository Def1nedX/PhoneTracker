package ru.def1ned.phonetracker

/** The reference may move as ARCore refines its map. Both transforms must be from one frame. */
class PoseProcessor {
    fun relative(camera: Transform, origin: Transform?): Transform {
        if (origin == null) return camera
        val a = origin.orientation.run { Quaternion(-x, -y, -z, w) }
        val b = camera.orientation
        val p = camera.position
        val o = origin.position
        return Transform(a.rotate(Vec3(p.x-o.x, p.y-o.y, p.z-o.z)), Quaternion(
            a.w*b.x + a.x*b.w + a.y*b.z - a.z*b.y,
            a.w*b.y - a.x*b.z + a.y*b.w + a.z*b.x,
            a.w*b.z + a.x*b.y - a.y*b.x + a.z*b.w,
            a.w*b.w - a.x*b.x - a.y*b.y - a.z*b.z
        ))
    }
}
