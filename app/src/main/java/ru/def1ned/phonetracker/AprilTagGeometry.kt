package ru.def1ned.phonetracker

import kotlin.math.*

/** Coordinates at pixel edges, before display rotation. Brown coefficients in Camera2 order. */
internal data class TagLens(
    val width: Int, val height: Int, val fx: Double, val fy: Double,
    val cx: Double, val cy: Double, val skew: Double = 0.0, val d: List<Double> = emptyList()
) {
    fun valid() = width in 32..16384 && height in 32..16384 &&
        fx in width * .15..width * 10.0 && fy in height * .15..height * 10.0 &&
        fx / fy in .5..2.0 && cx in 0.0..width.toDouble() && cy in 0.0..height.toDouble() &&
        abs(skew) < .1 * fx && (d.isEmpty() || d.size == 5 && d.all { abs(it) <= 10.0 })

    /** SCALER_CROP_REGION in the same coordinate system as K, then centered stream aspect crop. */
    fun forStream(left: Int, top: Int, w: Int, h: Int, outW: Int, outH: Int): TagLens? {
        if (!valid() || w <= 0 || h <= 0 || outW <= 0 || outH <= 0 ||
            left < 0 || top < 0 || left > width - w || top > height - h) return null
        val scale = max(outW.toDouble()/w, outH.toDouble()/h)
        val x0 = left + (w - outW/scale) / 2
        val y0 = top + (h - outH/scale) / 2
        return TagLens(outW, outH, fx*scale, fy*scale, (cx-x0)*scale, (cy-y0)*scale,
            skew*scale, d).takeIf { it.valid() }
    }

    /** Invert distortion on four points only. Never feed an unconverged inversion to the solver. */
    fun rayAt(px: Double, py: Double): Vec3? {
            if (px !in 2.0..width-2.0 || py !in 2.0..height-2.0) return null
            val v = (py-cy)/fy
            val u = (px-cx-skew*v)/fx
            var x = u
            var y = v
            if (d.isNotEmpty()) {
                val (k1,k2,k3,p1,p2) = d
                for (n in 0..12) {
                    val r2 = x*x + y*y
                    val radial = 1 + r2*(k1 + r2*(k2 + r2*k3))
                    val dx = 2*p1*x*y + p2*(r2 + 2*x*x)
                    val dy = 2*p2*x*y + p1*(r2 + 2*y*y)
                    if (radial !in .2..5.0) return null
                    if (hypot((x*radial+dx-u)*fx, (y*radial+dy-v)*fy) < .01) break
                    if (n == 12) return null
                    x = (u-dx)/radial
                    y = (v-dy)/radial
                }
            }
            return Vec3(x.toFloat(), y.toFloat(), 1f)
    }

    fun rectify(p: DoubleArray): DoubleArray? {
        if (!valid() || p.size != 8) return null
        val out = DoubleArray(8)
        for (i in 0..6 step 2) {
            val ray = rayAt(p[i], p[i+1]) ?: return null
            out[i] = fx*ray.x + cx
            out[i+1] = fy*ray.y + cy
        }
        return out
    }

    companion object {
        fun cameraIntrinsics(width: Int, height: Int, frame: FloatArray?, camera: FloatArray?,
                             distortion: List<Double>): TagLens? {
            for (values in listOf(frame, camera)) {
                if (values == null || values.size != 5) continue
                val (fx, fy, cx, cy, skew) = values
                // Some Camera2 implementations report a zero principal point in capture results.
                if (cx <= 0f || cy <= 0f || cx >= width || cy >= height) continue
                val lens = TagLens(width, height, fx.toDouble(), fy.toDouble(), cx.toDouble(),
                    cy.toDouble(), skew.toDouble(), distortion)
                if (lens.valid()) return lens
            }
            return null
        }

        // Explicit resolution prevents applying a sensor/portrait calibration to a different stream.
        fun parse(text: String): TagLens? {
            val a = text.trim().split(Regex("\\s+")).map { it.toDoubleOrNull() ?: return null }
            if (a.size !in listOf(6,11) || a[0]%1.0 != 0.0 || a[1]%1.0 != 0.0) return null
            return TagLens(a[0].toInt(), a[1].toInt(), a[2], a[3], a[4], a[5],
                d = a.drop(6)).takeIf { it.valid() }
        }
    }
}

internal object AprilTagNative {
    init { System.loadLibrary("phone_apriltag") }
    external fun create(decimate: Float): Long
    external fun destroy(handle: Long)
    external fun detect(handle: Long, y: ByteArray, width: Int, height: Int): DoubleArray?
    external fun estimate(points: DoubleArray, side: Double, fx: Double, fy: Double,
                          cx: Double, cy: Double): DoubleArray?
}

internal class AprilTagDetector(decimate: Float = 1f) : AutoCloseable {
    private var handle = AprilTagNative.create(decimate).also { check(it != 0L) }
    fun detect(y: ByteArray, width: Int, height: Int) = AprilTagNative.detect(handle, y, width, height)
    override fun close() {
        AprilTagNative.destroy(handle)
        handle = 0
    }
}

internal data class TagSolution(val phone: Transform, val rms: Double)

internal object AprilTagGeometry {
    // p[0..3] are bottom-left, bottom-right, top-right, top-left in the printed tag's frame.
    private fun usable(p: DoubleArray): Boolean {
        var area2 = 0.0
        for (i in 0..6 step 2) {
            val j = (i+2)%8
            val k = (i+4)%8
            val dx = p[j]-p[i]
            val dy = p[j+1]-p[i+1]
            if (hypot(dx,dy) < 22 || dx*(p[k+1]-p[j+1]) - dy*(p[k]-p[j]) >= -100) return false
            area2 += p[i+1]*p[j] - p[i]*p[j+1]
        }
        return area2.isFinite() && area2 >= 2048
    }

    fun solve(corners: DoubleArray, sideM: Double, lens: TagLens, sensorDegrees: Int): TagSolution? {
        if (sideM !in .01..2.0 || sensorDegrees !in 0..270 || sensorDegrees % 90 != 0) return null
        val p = lens.rectify(corners) ?: return null
        if (!usable(corners) || !usable(p)) return null
        val raw = AprilTagNative.estimate(p,sideM,lens.fx,lens.fy,lens.cx,lens.cy) ?: return null
        val candidates = (raw.indices step 12).mapNotNull {
            validate(raw.copyOfRange(it, it+12), p, sideM, lens, sensorDegrees)
        }.sortedBy { it.rms }
        val best = candidates.firstOrNull() ?: return null
        val second = candidates.getOrNull(1)
        if (second != null && second.rms - best.rms < max(.2, best.rms*.25) &&
            best.phone.orientation.distance(second.phone.orientation) > .10f) return null
        return best
    }

    private fun validate(m: DoubleArray, p: DoubleArray, side: Double,
                         k: TagLens, degrees: Int): TagSolution? {
        if (!m.all { it.isFinite() }) return null
        for (i in 0..2) for (j in i..2) {
            val dot = (0..2).sumOf { m[3*it+i]*m[3*it+j] }
            if (abs(dot - if (i == j) 1.0 else 0.0) > 1e-4) return null
        }
        val det = m[0]*(m[4]*m[8]-m[5]*m[7]) - m[1]*(m[3]*m[8]-m[5]*m[6]) +
            m[2]*(m[3]*m[7]-m[4]*m[6])
        val depth = m[2]*m[9] + m[5]*m[10] + m[8]*m[11]
        if (det < .999 || m[11] !in .03..20.0 || depth < .2*hypot(hypot(m[9],m[10]),m[11])) return null
        var sum = 0.0
        for (i in 0..3) {
            val x = if (i == 1 || i == 2) side/2 else -side/2
            val y = if (i < 2) side/2 else -side/2
            val z = m[6]*x + m[7]*y + m[11]
            if (z <= .01) return null
            val dx = k.cx + k.fx*(m[0]*x + m[1]*y + m[9])/z - p[i*2]
            val dy = k.cy + k.fy*(m[3]*x + m[4]*y + m[10])/z - p[i*2+1]
            sum += dx*dx + dy*dy
        }
        val rms = sqrt(sum/4)
        if (!rms.isFinite() || rms > 2.0) return null

        // C <- T = (R,t). Invert first; F changes right/down/in to right/up/out.
        // M <- D = F R^T Rz(-SENSOR_ORIENTATION) F. No display rotation in the pose.
        val inv = quaternion(m).inverse()
        val flip = Quaternion(1f,0f,0f,0f)
        val half = -degrees*PI/360
        val mount = Quaternion(0f,0f,sin(half).toFloat(),cos(half).toFloat())
        val center = (flip*inv).rotate(Vec3(-m[9].toFloat(),-m[10].toFloat(),-m[11].toFloat()))
        return TagSolution(Transform(center, flip*inv*mount*flip.inverse()), rms)
    }

    // Largest component branch stays well conditioned even at a 180 degree roll.
    internal fun quaternion(m: DoubleArray): Quaternion {
        val trace = m[0]+m[4]+m[8]
        fun q(x: Double,y: Double,z: Double,w: Double) =
            Quaternion(x.toFloat(),y.toFloat(),z.toFloat(),w.toFloat()).unit()
        return when {
            trace > 0 -> q(m[7]-m[5],m[2]-m[6],m[3]-m[1],1+trace)
            m[0] > m[4] && m[0] > m[8] -> q(1+2*m[0]-trace,m[1]+m[3],m[2]+m[6],m[7]-m[5])
            m[4] > m[8] -> q(m[1]+m[3],1+2*m[4]-trace,m[5]+m[7],m[2]-m[6])
            else -> q(m[2]+m[6],m[5]+m[7],1+2*m[8]-trace,m[3]-m[1])
        }
    }
}
