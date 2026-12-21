package ru.def1ned.phonetracker

internal const val HORIZON = 140_000_000L
internal const val GAP = 20_000_000L

// Camera2 reports first row start. Missing metadata contributes zero, never callback time.
internal fun exposureCenter(start: Long, exposure: Long?, skew: Long?, now: Long): Long {
    if (start <= 0 || start > now) return 0
    val e = exposure ?: 0L
    val s = skew ?: 0L
    if (e !in 0..200_000_000L || s !in 0..200_000_000L) return 0
    val offset = (e + s) / 2
    return if (offset <= now - start) start + offset else 0L
}

/** FIFO per sensor; only release a gyro when accelerometer samples bracket it. */
internal class ImuJoin(private val gap: (String) -> Unit, private val emit: (Long, Vec3, Vec3) -> Unit) {
    private data class Reading(val t: Long, val v: Vec3)
    private val rates = ArrayDeque<Reading>()
    private val forces = ArrayDeque<Reading>()
    private var gyroTime = 0L
    private var accelTime = 0L

    fun add(gyro: Boolean, time: Long, v: Vec3, limit: Float): Boolean {
        val last = if (gyro) gyroTime else accelTime
        if (time <= last) return false
        if (gyro) gyroTime = time else accelTime = time
        val peak = maxOf(kotlin.math.abs(v.x), kotlin.math.abs(v.y), kotlin.math.abs(v.z))
        if (!peak.isFinite() || peak >= limit * .999f || peak > (if (gyro) 100f else 500f)) {
            clear("IMU_CLIPPED")
            return false
        }
        if (last > 0 && time - last > GAP) clear(if (gyro) "GYRO_GAP" else "ACCEL_GAP")
        val queue = if (gyro) rates else forces
        if (queue.size >= 256 || (queue.isNotEmpty() && time - queue.first().t > HORIZON)) clear("IMU_BACKLOG")
        queue.addLast(Reading(time, v))
        while (rates.isNotEmpty() && forces.isNotEmpty()) {
            val r = rates.first()
            while (forces.size > 1 && forces[1].t <= r.t) forces.removeFirst()
            val a = forces.first()
            if (a.t < r.t && forces.size == 1) break
            rates.removeFirst()
            if (a.t > r.t) continue
            val f = if (a.t == r.t) a.v else {
                val b = forces[1]
                a.v + (b.v - a.v) * ((r.t - a.t).toFloat() / (b.t - a.t))
            }
            emit(r.t, r.v, f)
        }
        return true
    }

    fun clear(reason: String) {
        forces.clear()
        rates.clear()
        gap(reason)
    }
}
