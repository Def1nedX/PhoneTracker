package ru.def1ned.phonetracker

import kotlin.math.*

internal operator fun Vec3.plus(b: Vec3) = Vec3(x+b.x, y+b.y, z+b.z)
internal operator fun Vec3.minus(b: Vec3) = Vec3(x-b.x, y-b.y, z-b.z)
internal operator fun Vec3.times(k: Float) = Vec3(x*k, y*k, z*k)
internal fun Vec3.length() = sqrt(x*x + y*y + z*z)
private val zero = Vec3(0f, 0f, 0f)
private val identity = Quaternion(0f, 0f, 0f, 1f)
internal fun Quaternion.distance(b: Quaternion): Float {
    val d = inverse() * b
    return 2f * atan2(Vec3(d.x,d.y,d.z).length(), abs(d.w))
}
private fun Quaternion.advance(rate: Vec3, dt: Float): Quaternion {
    val speed = rate.length()
    if (speed < 1e-7f) return this
    val half = speed * dt * .5f
    val v = rate * (sin(half) / speed)
    return this * Quaternion(v.x, v.y, v.z, cos(half))
}

data class VisualFix(val pose: PoseData, val sensorNs: Long, val gravity: Vec3, val reset: Boolean,
                     val canBridge: Boolean = false)

/** State at exposure + raw history. Corrections affect presentation, never replay. */
class PosePredictor {
    private data class Sample(val t: Long, val gyro: Vec3, val accel: Vec3?)
    private data class State(var p: Vec3, var q: Quaternion, var v: Vec3, var t: Long) {
        var brakeAt = 0L
        var brakeSpeed = 0f
        var quietSince = 0L
    }
    private val history = ArrayDeque<Sample>()
    private var fix: VisualFix? = null
    private var velocity = zero
    private var current: State? = null
    private var offset = zero
    private var rotation = identity
    private var correctionTime = 0L
    private var next = 0L
    var last = 0L
        private set
    var correctionM = 0f
        private set
    var gyroBias = zero
        private set
    var accelBias = zero
        private set
    private var quietBase: VisualFix? = null
    private var previousPosition: Vec3? = null

    private fun State.step(left: Sample, right: Sample, gravity: Vec3, end: Long) {
        val dt = (end - t) * 1e-9f
        val f = ((t - left.t) + (end - t) * .5f) / (right.t - left.t)
        val rate = left.gyro + (right.gyro - left.gyro)*f - gyroBias
        val mid = q.advance(rate, dt*.5f)
        q = q.advance(rate, dt)
        val force = if (left.accel != null && right.accel != null)
            left.accel + (right.accel - left.accel)*f - accelBias else null
        val a = force?.let { mid.rotate(it) - gravity }?.takeUnless { it.length() < 2e-6f } ?: zero
        val speed = v.length()
        if (end - brakeAt > 90_000_000L) brakeSpeed = 0f
        if (speed > .5f && a.x*v.x + a.y*v.y + a.z*v.z < -8f * speed) {
            brakeAt = end
            brakeSpeed = maxOf(brakeSpeed, speed)
        }
        val quiet = force != null && a.length() < .8f && rate.length() < .25f
        if (!quiet) quietSince = 0L else if (quietSince == 0L) quietSince = t
        if (quiet && end - quietSince >= 12_000_000L && speed < minOf(.8f, brakeSpeed * .25f)) {
            v = v * exp(-dt / .007f)
        }
        p += v * dt + a * (.5f * dt * dt)
        v += a * dt
        t = end
    }

    private fun State.output(): Transform {
        val weight = exp(-((t - correctionTime).coerceAtLeast(0L) / 20_000_000f))
        if (weight < .0001f || correctionTime == 0L) return Transform(p,q)
        val r = rotation
        val k = if (r.w < 0f) -weight else weight
        val residual = Quaternion(r.x*k, r.y*k, r.z*k, 1f-weight+r.w*k).unit()
        return Transform(p + offset*weight, residual*q)
    }

    private fun integrate(base: VisualFix, speed: Vec3, until: Long): State {
        val pose = requireNotNull(base.pose.transform)
        val state = State(pose.position, pose.orientation, speed, base.sensorNs)
        for (i in 1 until history.size) {
            val s = history[i]
            if (s.t <= base.sensorNs) continue
            if (state.t >= until) break
            state.step(history[i-1], s, base.gravity, minOf(until, s.t))
        }
        return state
    }

    // Require both a quiet IMU interval and a long visual baseline. Never deadband velocity.
    private fun learn(old: VisualFix, value: VisualFix): Boolean {
        val pose = requireNotNull(value.pose.transform)
        val base = quietBase ?: old
        val start = requireNotNull(base.pose.transform)
        val local = pose.orientation.inverse().rotate(value.gravity)
        var g = zero
        var a = zero
        var count = 0
        for (s in history) {
            if (s.t <= old.sensorNs || s.t > value.sensorNs) continue
            val force = s.accel ?: run { quietBase = null; return false }
            if (s.gyro.length() > .06f || (force - local).length() > .45f) {
                quietBase = null
                return false
            }
            g += s.gyro
            a += force - local
            count++
        }
        if (count == 0 || (pose.position - start.position).length() > .0025f ||
            pose.orientation.distance(start.orientation) > .003f) {
            quietBase = value
            return false
        }
        quietBase = base
        if (value.sensorNs - base.sensorNs >= 300_000_000L) {
            val gain = 1f - exp(-(value.sensorNs - old.sensorNs) / 600_000_000f)
            // Remove visually observed body rotation before estimating residual gyro bias.
            val oldQ = requireNotNull(old.pose.transform).orientation
            val delta = oldQ.inverse() * pose.orientation
            val omega = Vec3(delta.x, delta.y, delta.z) * (sign(delta.w)*2e9f/(value.sensorNs-old.sensorNs))
            val residual = g * (1f/count) - omega
            if (residual.length() < .06f) gyroBias += (residual - gyroBias)*gain
            accelBias += (a * (1f/count) - accelBias)*gain
        }
        return true
    }

    /** False means a map discontinuity; caller must break the output segment. */
    fun anchor(value: VisualFix): Boolean {
        val old = fix
        val prior = current
        val pose = value.pose.transform
        val elapsed = value.sensorNs - (old?.sensorNs ?: 0L)
        if (!value.reset && pose != null && old != null && value.sensorNs > 0 && elapsed <= 0) return false
        val continuous = !value.reset && old != null && pose != null && elapsed in 1L..HORIZON &&
            history.isNotEmpty() && history.first().t <= old.sensorNs && last >= value.sensorNs
        var speed = zero
        correctionM = 0f
        if (continuous) {
            val estimate = integrate(old, velocity, value.sensorNs)
            val error = pose.position - estimate.p
            correctionM = error.length()
            if (correctionM > .45f || estimate.q.distance(pose.orientation) > .75f) return false
            if (elapsed in 5_000_000L..100_000_000L) {
                val gain = if (correctionM < .001f) .35f else .75f
                speed = estimate.v + error * (gain * 1e9f / elapsed)
                val previous = previousPosition
                val from = requireNotNull(old.pose.transform).position
                val quiet = learn(old, value)
                // Suppress alternating jitter, not consistent sub-mm translation.
                val delta = pose.position - from
                if (quiet && previous != null && (pose.position - previous).length() < .0001f &&
                    delta.length() in .0001f.. .0025f) speed = zero
            }
        } else {
            quietBase = null
            gyroBias = zero
            accelBias = zero
        }
        previousPosition = if (continuous) old.pose.transform?.position else null
        velocity = speed
        fix = value.takeIf { pose != null && it.sensorNs > 0L }
        current = fix?.let {
            if (history.isNotEmpty() && history.first().t <= it.sensorNs) integrate(it, velocity, last)
            else integrate(it, velocity, it.sensorNs)
        }
        if (!continuous) next = 0L
        val updated = current
        if (continuous && prior != null && updated != null && prior.t == updated.t) {
            val before = prior.output()
            offset = before.position - updated.p
            rotation = before.orientation * updated.q.inverse()
            correctionTime = updated.t
        } else correctionTime = 0L
        return true
    }

    fun gyro(t: Long, rate: Vec3, acceleration: Vec3?): PoseData? {
        if (t <= last) return null
        if (t - last > GAP) history.clear()
        last = t
        val sample = Sample(t, rate, acceleration)
        history.addLast(sample)
        while (history.first().t < t - 320_000_000L || history.size > 1024) history.removeFirst()
        val base = fix ?: return null
        val age = t - base.sensorNs
        if (age !in 1L..HORIZON || history.first().t > base.sensorNs || history.size < 2) return null
        val state = current ?: return null
        state.step(history[history.lastIndex-1], sample, base.gravity, t)
        if (t < next) return null
        next = if (t - next >= 5_000_000L) t + 5_000_000L else next + 5_000_000L
        return PoseData(base.pose.timestampNs + age, Tracking.TRACKING, state.output(), base.pose.timestampNs,
            sourceNs = t, visualNs = base.sensorNs, correctionM = correctionM)
    }
}
