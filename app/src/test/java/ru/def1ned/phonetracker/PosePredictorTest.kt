package ru.def1ned.phonetracker

import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

class PosePredictorTest {
    private val predictor = PosePredictor()
    private val zero = Vec3(0f, 0f, 0f)
    private val gravity = Vec3(0f, 9.81f, 0f)
    private val identity = Quaternion(0f, 0f, 0f, 1f)
    private val sensorStart = 1_000_000_000L
    private val arStart = 9_007_199_254_740_993L

    private fun fix(ms: Int, x: Float = 0f, orientation: Quaternion = identity, reset: Boolean = false): VisualFix {
        val transform = Transform(Vec3(x, 0f, 0f), orientation)
        val pose = PoseData(arStart + ms * 1_000_000L, Tracking.TRACKING, transform)
        return VisualFix(pose, sensorStart + ms * 1_000_000L, gravity, reset)
    }

    private fun sample(ms: Int, rate: Vec3 = zero, accel: Vec3? = null) =
        predictor.gyro(sensorStart + ms * 1_000_000L, rate, accel)

    @Test fun stationaryTiltedDeviceCancelsGravityInWorldSpace() {
        val roll = Quaternion(0f, 0f, 0.70710677f, 0.70710677f)
        val anchor = fix(0, x = 1f, orientation = roll)
        predictor.anchor(anchor)
        val localGravity = Vec3(9.81f, 0f, 0f)
        assertNull(sample(0, accel = localGravity))
        for (ms in 5..100 step 5) {
            assertEquals(anchor.pose.transform, requireNotNull(sample(ms, accel = localGravity)).transform)
        }
    }

    @Test fun delayedAnchorReplaysYawOnlySinceExposure() {
        val yawRate = Vec3(0f, PI.toFloat(), 0f)
        for (ms in 0..65 step 5) assertNull(sample(ms, yawRate))
        predictor.anchor(fix(20))
        val pose = requireNotNull(sample(70, yawRate))
        // 180 degrees/s for 50 ms, including samples buffered before the callback.
        assertEquals(9f, requireNotNull(pose.transform).orientation.angles().y, 0.001f)
        assertEquals(arStart + 70_000_000L, pose.timestampNs)
    }

    @Test fun constantVelocityExtrapolatesFromLatestVisualPosition() {
        predictor.anchor(fix(0))
        sample(0)
        sample(10)
        sample(20)
        predictor.anchor(fix(20, x = 0.02f))
        sample(30)
        val pose = requireNotNull(sample(40))
        // Velocity applies immediately; after 20 ms the old position offset retains 1/e.
        val expected = .02f + .75f * .02f - .02f * kotlin.math.exp(-1f)
        assertEquals(expected, requireNotNull(pose.transform).position.x, 1e-6f)
    }

    @Test fun accelerationAddsHalfATimeSquaredAfterRemovingGravity() {
        predictor.anchor(fix(0))
        val accel = Vec3(2f, 9.81f, 0f)
        sample(0, accel = accel)
        for (ms in 10..90 step 10) sample(ms, accel = accel)
        val pose = requireNotNull(sample(100, accel = accel))
        val position = requireNotNull(pose.transform).position
        assertEquals(0.01f, position.x, 1e-6f)
        assertEquals(0f, position.y, 1e-6f)
        assertEquals(0f, position.z, 1e-6f)
    }

    @Test fun resetClearsVelocityAndRestartsPacing() {
        predictor.anchor(fix(0))
        sample(0)
        sample(10)
        predictor.anchor(fix(10, x = 0.01f))
        val moving = requireNotNull(sample(20))
        assertTrue(requireNotNull(moving.transform).position.x > 0.01f)
        predictor.anchor(fix(20, reset = true))
        assertEquals(zero, requireNotNull(sample(21)).transform?.position)
        assertEquals(zero, requireNotNull(sample(31)).transform?.position)
    }

    @Test fun staleAnchorStopsPredictionsDespiteContinuousGyro() {
        predictor.anchor(fix(0))
        sample(0)
        for (ms in 5..140 step 5) assertNotNull(sample(ms))
        assertNull(sample(145))
        predictor.anchor(fix(145))
        assertNotNull(sample(150))
    }

    @Test fun pausedFixInvalidatesPreviousTrackingPose() {
        predictor.anchor(fix(0))
        sample(0)
        assertNotNull(sample(5))
        val paused = PoseData(arStart + 5_000_000L, Tracking.PAUSED, null)
        predictor.anchor(VisualFix(paused, sensorStart + 5_000_000L, gravity, false))
        assertNull(sample(10))
        assertNull(sample(15))
    }

    @Test fun kilohertzGyroIsPacedAt200Hz() {
        predictor.anchor(fix(0))
        assertNull(sample(0))
        val emitted = (1..100).mapNotNull { sample(it)?.timestampNs }
        assertEquals((1..100 step 5).map { arStart + it * 1_000_000L }, emitted)
    }

    @Test fun predictionRetainsTheVisualReferenceTimestamp() {
        val anchor = fix(0)
        predictor.anchor(anchor)
        sample(0)
        val pose = requireNotNull(sample(5))
        assertTrue(pose.predicted)
        assertEquals(arStart, pose.arTimestampNs)
        assertEquals(arStart + 5_000_000L, pose.timestampNs)
        assertEquals(Tracking.TRACKING, pose.state)
        assertFalse(anchor.pose.predicted)
    }
}
