package ru.def1ned.phonetracker

import java.util.concurrent.atomic.AtomicLong

// Safe as JS integers; unique across streams/activities, random prefix across process restarts.
private val epochs = AtomicLong(kotlin.random.Random.nextLong(1L, 1L shl 51))

internal class TrackingEngine(private val emit: (PoseData) -> Unit) {
    private var epoch = epochs.incrementAndGet()
    private var predictor = PosePredictor()
    private var lastFrame = 0L
    private var lastVisual: VisualFix? = null
    private var lastArrival = 0L
    private var output: PoseData? = null
    private var bridge = ""
    private var fault = ""
    private var confirmations = 0
    private var pending: VisualFix? = null
    private var pendingSince = 0L
    private var rejoining: VisualFix? = null
    private var lastPrediction = 0L
    private var lastPublished = 0L

    private fun publish(pose: PoseData) {
        val packet = pose.copy(epoch = epoch)
        output = packet
        emit(packet)
    }

    private fun interrupt(reason: String, state: Tracking = Tracking.PAUSED, recovering: Boolean = false) {
        if (output?.transform != null || reason == "RESET") epoch = epochs.incrementAndGet()
        pending = null
        rejoining = null
        predictor = PosePredictor()
        lastPrediction = 0L
        lastPublished = 0L
        lastVisual = null
        bridge = ""
        confirmations = 0
        publish(PoseData(lastFrame, state, null, quality = if (recovering) "RECOVERING" else "LOST", reason = reason))
    }

    fun stop() = interrupt("LIFECYCLE", Tracking.STOPPED)

    fun gap(reason: String) {
        fault = reason
        if (lastPrediction != 0L || bridge.isNotEmpty()) interrupt(reason)
        else predictor = PosePredictor()
    }

    private fun Transform.valid(): Boolean = position.length() < 100_000f && orientation.run {
        x*x+y*y+z*z+w*w in .99f..1.01f
    }

    private fun plausible(a: Transform, b: Transform, dt: Long): Boolean {
        val seconds = dt.coerceIn(0L, 100_000_000L) * 1e-9f
        return (a.position - b.position).length() <= minOf(.42f, .012f + seconds*16f) &&
            a.orientation.distance(b.orientation) <= minOf(1.1f, .05f + seconds*35f)
    }

    fun visual(fix: VisualFix, now: Long) {
        val pose = fix.pose
        if (pose.timestampNs <= lastFrame) return
        if (fix.reset || pose.transform == null) pending = null else flush(now)
        lastFrame = pose.timestampNs
        if (fix.reset) interrupt("RESET", recovering = true)
        if (pose.transform != null && predictor.last > 0 && fix.sensorNs > predictor.last &&
            fix.sensorNs <= now && now - predictor.last in 0L..GAP) {
            pending = fix
            pendingSince = now
            return
        }
        correct(fix, now)
    }

    private fun flush(now: Long) {
        val fix = pending ?: return
        pending = null
        correct(fix, now)
    }

    private fun correct(fix: VisualFix, now: Long) {
        val pose = fix.pose
        val previous = lastVisual
        val t = fix.sensorNs
        if (t != 0L && (t > now || now - t > HORIZON)) {
            interrupt("STALE_FRAME")
            return
        }
        val transform = pose.transform
        if (transform == null) {
            if (fix.canBridge && pose.state == Tracking.PAUSED && t > 0 && usable(now)) {
                rejoining = null
                bridge = pose.reason.ifEmpty { "CAMERA_PAUSED" }
                return
            }
            interrupt(pose.reason.ifEmpty { pose.state.name }, pose.state)
            return
        }
        if (!transform.valid() || !fix.gravity.length().isFinite()) {
            interrupt("INVALID_FIX")
            return
        }
        if (previous != null) {
            val dt = pose.timestampNs - previous.pose.timestampNs
            if (t > 0 && previous.sensorNs > 0 && t <= previous.sensorNs) return
            if (dt > HORIZON || t - previous.sensorNs > HORIZON || now - lastArrival > HORIZON ||
                (previous.sensorNs == 0L) != (t == 0L) ||
                !plausible(requireNotNull(previous.pose.transform), transform, dt)) {
                interrupt("VISUAL_BREAK", recovering = true)
                return
            }
        }
        if (bridge.isNotEmpty()) {
            // Do not change the inertial reference on one unconfirmed relocalization.
            val candidate = rejoining
            if (!usable(now)) {
                interrupt("BRIDGE_EXPIRED")
                return
            }
            if (candidate == null) {
                rejoining = fix
                return
            }
            if (t <= candidate.sensorNs || !plausible(requireNotNull(candidate.pose.transform),
                    transform, t - candidate.sensorNs)) {
                interrupt("RELOCALIZATION", recovering = true)
                return
            }
        }
        rejoining = null
        if (!predictor.anchor(fix)) {
            interrupt("INNOVATION", recovering = true)
            return
        }
        lastArrival = now
        lastVisual = fix
        bridge = ""
        confirmations = minOf(3, confirmations + 1)
        if (confirmations < 3) {
            publish(PoseData(lastFrame, Tracking.PAUSED, null, quality = "RECOVERING", reason = "CONFIRM_$confirmations"))
            return
        }
        if (lastPrediction != 0L && now - lastPrediction <= 25_000_000L) return
        if (lastPrediction != 0L) {
            interrupt("IMU_STALLED")
            return
        }
        val reason = pose.reason.ifEmpty { fault }
        offer(pose.copy(sourceNs = t, visualNs = t, correctionM = predictor.correctionM, reason = reason), now)
    }

    private fun offer(pose: PoseData, now: Long) {
        val prior = output
        if (prior?.transform != null) {
            val dt = if (pose.sourceNs > 0 && prior.sourceNs > 0) pose.sourceNs - prior.sourceNs
                else pose.timestampNs - prior.timestampNs
            if (dt <= 0 || pose.timestampNs <= prior.timestampNs) return
            if (dt > HORIZON || !plausible(prior.transform, requireNotNull(pose.transform), dt)) {
                interrupt("OUTPUT_BREAK", recovering = true)
                return
            }
        }
        lastPublished = now
        publish(pose)
    }

    private fun usable(now: Long): Boolean {
        val t = lastVisual?.sensorNs ?: return false
        return confirmations == 3 && t > 0 && now - t in 0L..HORIZON &&
            lastPrediction != 0L && now - lastPrediction in 0L..25_000_000L && now - predictor.last in 0L..25_000_000L
    }

    fun imu(t: Long, rate: Vec3, force: Vec3, now: Long) {
        val pose = predictor.gyro(t, rate, force)
        val queued = pending
        if (queued != null && t >= queued.sensorNs) {
            flush(now)
            return
        }
        if (pose == null) return
        if (confirmations < 3 || now - t !in 0L..25_000_000L || now - pose.visualNs > HORIZON) return
        fault = ""
        lastPrediction = now
        if (now - lastArrival > 65_000_000L && bridge.isEmpty()) bridge = "CAMERA_SILENT"
        offer(if (bridge.isEmpty()) pose else pose.copy(quality = "INERTIAL_ONLY", reason = bridge), now)
    }

    fun tick(now: Long) {
        if (pending != null && now - pendingSince >= GAP) flush(now)
        val base = lastVisual ?: return
        if (lastPrediction != 0L && now - lastPrediction > 35_000_000L) {
            interrupt("IMU_STALLED")
            return
        }
        if (now - lastArrival > HORIZON || (base.sensorNs > 0 && now - base.sensorNs > HORIZON) ||
            (output?.transform != null && now - lastPublished > HORIZON) ||
            (bridge.isNotEmpty() && !usable(now))) interrupt("TIMEOUT")
    }
}
