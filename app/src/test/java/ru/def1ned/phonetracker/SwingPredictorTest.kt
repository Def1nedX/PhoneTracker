package ru.def1ned.phonetracker

import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SwingPredictorTest {
    private val predictor = PosePredictor()
    private val zero = Vec3(0f, 0f, 0f)
    private val gravity = Vec3(0f, 9.81f, 0f)

    private fun sensorNs(ms: Int) = 1_000_000_000L + ms * 1_000_000L

    private fun anchor(ms: Int, x: Float = 0f, yawDegrees: Float = 0f, reset: Boolean = false) {
        val halfYaw = Math.toRadians(yawDegrees.toDouble()) / 2
        val rotation = Quaternion(0f, sin(halfYaw).toFloat(), 0f, cos(halfYaw).toFloat())
        val transform = Transform(Vec3(x, 0f, 0f), rotation)
        val pose = PoseData(2_000_000_000L + ms * 1_000_000L, Tracking.TRACKING, transform)
        predictor.anchor(VisualFix(pose, sensorNs(ms), gravity, reset))
    }

    private fun sample(ms: Int, accel: Vec3 = gravity) = predictor.gyro(sensorNs(ms), zero, accel)

    @Test fun brakeWithImuScaleErrorSettlesBeforeNextCameraCallback() {
        anchor(0)
        sample(0)
        // Build up to 4 m/s; the measured brake impulse is 10% too weak.
        for (ms in 5..40 step 5) sample(ms, Vec3(100f, 9.81f, 0f))
        for (ms in 45..80 step 5) sample(ms, Vec3(-90f, 9.81f, 0f))
        var position = 0f
        for (ms in 85..135 step 5) position = requireNotNull(sample(ms)?.transform).position.x
        assertEquals(.16f, position, .018f)
        val restarted = requireNotNull(sample(140, Vec3(-100f, 9.81f, 0f))?.transform)
        // Midpoint samples the transition from 0 to -100 at -50 m/s².
        assertEquals(position - .000625f, restarted.position.x, .00008f)
    }

    private fun swingX(ms: Int): Float {
        val seconds = ms / 1000f
        return 25f * seconds * seconds
    }

    @Test fun delayedSwingTracksAccelerationWithoutDroppingVelocityAboveEightMetersPerSecond() {
        val accel = Vec3(50f, 9.81f, 0f)
        var previousX = 0f
        // Speed reaches 8 m/s at 160 ms. The first visual interval averaging >8 m/s
        // is 150..180 ms, so include its delayed callback at 255 ms and the next tick.
        for (ms in 0..260 step 5) {
            val exposure = ms - 75
            if (exposure >= 0 && exposure % 30 == 0) {
                anchor(exposure, swingX(exposure), reset = exposure == 0)
            }
            val pose = sample(ms, accel)
            if (ms < 75) continue
            val p = requireNotNull(pose?.transform) { "Missing prediction at $ms ms" }.position
            if (ms >= 150) {
                assertEquals("x at $ms ms", swingX(ms), p.x, 0.025f)
                assertEquals("gravity drift at $ms ms", 0f, p.y, 0.001f)
                assertEquals("out of plane at $ms ms", 0f, p.z, 0.001f)
                assertEquals("step at $ms ms", swingX(ms) - swingX(ms - 5), p.x - previousX, 0.01f)
            }
            previousX = p.x
        }
    }

    @Test fun circularSwingWithDelayedCameraKeepsRadiusAndDirection() {
        // A 60 cm arm rotating around world Y at 12 rad/s. The radial
        // acceleration stays fixed in phone coordinates, not world coordinates.
        val radius = .6f
        val omega = 12f
        val accel = Vec3(-radius * omega * omega, 9.81f, 0f)
        fun point(ms: Int): Vec3 {
            val theta = ms * .001f * omega
            return Vec3(radius * cos(theta), 0f, -radius * sin(theta))
        }
        for (ms in 0..500 step 2) {
            val exposure = ms - 76
            if (exposure >= 0 && exposure % 34 == 0) {
                val half = exposure * .0005f * omega
                val q = Quaternion(0f, sin(half), 0f, cos(half))
                val pose = PoseData(sensorNs(exposure), Tracking.TRACKING, Transform(point(exposure),q))
                predictor.anchor(VisualFix(pose,sensorNs(exposure),gravity,false))
            }
            val result = predictor.gyro(sensorNs(ms), Vec3(0f,omega,0f),accel) ?: continue
            if (ms < 260) continue
            val p = requireNotNull(result.transform).position
            val actual = point(ms)
            assertEquals("arc X at $ms", actual.x, p.x, .025f)
            assertEquals("arc Z at $ms", actual.z, p.z, .025f)
        }
        assertTrue(requireNotNull(predictor.gyro(sensorNs(508), Vec3(0f,omega,0f), accel)).predicted)
    }

    @Test fun quietImuAloneDoesNotStopConstantVelocity() {
        for (ms in 0..400 step 5) {
            val exposure = ms - 75
            if (exposure >= 0 && exposure % 30 == 0) anchor(exposure, exposure * .0003f)
            val pose = sample(ms)
            if (ms >= 270) assertEquals(ms * .0003f, requireNotNull(pose?.transform).position.x, .002f)
        }
    }

    @Test fun stationaryCameraJitterIsNotProjectedAsVelocity() {
        for (ms in 0..450 step 5) {
            val exposure = ms - 75
            if (exposure >= 0 && exposure % 30 == 0) {
                anchor(exposure, if (exposure % 60 == 0) .001f else -.001f)
            }
            val pose = sample(ms)
            if (ms >= 240) assertEquals(0f, requireNotNull(pose?.transform).position.x, .0012f)
        }
    }

    private fun startCorrection() {
        anchor(0, reset = true)
        for (ms in 0..110 step 5) sample(ms)
        // Outside the 100 ms visual velocity window, but the previous pose is still
        // valid. This isolates correction smoothing from inferred translation speed.
        anchor(110, x = 0.02f, yawDegrees = 4f)
    }

    @Test fun smallVisualCorrectionEasesIntoPositionAndYaw() {
        startCorrection()
        var lastPosition = 0f
        var lastYaw = 0f
        for (ms in 115..190 step 5) {
            val transform = requireNotNull(sample(ms)?.transform) { "Missing prediction at $ms ms" }
            val position = transform.position.x / 0.02f
            val yaw = transform.orientation.angles().y / 4f
            assertTrue("position reversed at $ms ms", position >= lastPosition - 0.001f)
            assertTrue("yaw reversed at $ms ms", yaw >= lastYaw - 0.001f)
            // A ~20 ms time constant should apply about 63% in one time constant.
            val progress = when (ms) {
                115 -> 0f..0.4f
                130 -> 0.45f..0.8f
                190 -> 0.94f..1.01f
                else -> 0f..1.01f
            }
            assertTrue("position fraction $position at $ms ms", position in progress)
            assertTrue("yaw fraction $yaw at $ms ms", yaw in progress)
            lastPosition = position
            lastYaw = yaw
        }
    }

    @Test fun resetBypassesSmoothingAndDiscardsPendingCorrection() {
        startCorrection()
        requireNotNull(sample(115))
        anchor(115, x = -0.01f, yawDegrees = -2f, reset = true)
        for (ms in 120..160 step 5) {
            val transform = requireNotNull(sample(ms)?.transform)
            assertEquals(-0.01f, transform.position.x, 1e-5f)
            assertEquals(-2f, transform.orientation.angles().y, 0.001f)
        }
    }
}
