package ru.def1ned.phonetracker

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class TrackingEngineTest {
    private val zero = Vec3(0f,0f,0f)
    private val gravity = Vec3(0f,9.81f,0f)
    private val q = Quaternion(0f,0f,0f,1f)
    private val poses = mutableListOf<PoseData>()
    private val engine = TrackingEngine { poses += it }
    private fun ns(ms: Int) = 10_000_000_000L + ms * 1_000_000L
    private fun fix(ms: Int, x: Float = 0f, tracked: Boolean = true): VisualFix {
        val p = if (tracked) PoseData(ns(ms),Tracking.TRACKING,Transform(Vec3(x,0f,0f),q))
            else PoseData(ns(ms),Tracking.PAUSED,null)
        return VisualFix(p,ns(ms),gravity,false,canBridge = !tracked)
    }
    private fun imu(ms: Int) = engine.imu(ns(ms),zero,gravity,ns(ms))
    private fun prime() {
        for (ms in 0..100 step 5) {
            imu(ms)
            if (ms in 20..80 && (ms-20)%30 == 0) engine.visual(fix(ms-20),ns(ms))
        }
        assertTrue(poses.last().predicted)
    }

    @Test fun centerUsesCameraNotDeliveryTime() {
        assertEquals(ns(9),exposureCenter(ns(0),8_000_000L,10_000_000L,ns(70)))
        assertEquals(ns(0),exposureCenter(ns(0),null,null,ns(70)))
        assertEquals(0L,exposureCenter(ns(1),null,null,ns(0)))
        assertEquals(0L,exposureCenter(0,null,null,ns(70)))
    }

    @Test fun asynchronousBatchesDoNotUseFutureOrStaleForce() {
        val faults = mutableListOf<String>()
        val pairs = mutableListOf<Pair<Long, Float>>()
        val join = ImuJoin({ faults += it }) { t, _, a -> pairs += t to a.x }
        fun add(gyro: Boolean, ms: Int, x: Float = 0f) = join.add(gyro,ns(ms),Vec3(x,0f,0f),100f)
        add(true,3); add(true,7); add(false,0)
        assertTrue(pairs.isEmpty())
        add(false,10,10f)
        assertEquals(listOf(ns(3) to 3f, ns(7) to 7f), pairs)
        assertFalse(add(false,9))
        add(true,12); add(false,35)
        assertEquals(2,pairs.size)
        assertFalse(add(true,15,Float.NaN))
        assertFalse(add(true,16,100f))
        assertEquals(listOf("ACCEL_GAP","IMU_CLIPPED","IMU_CLIPPED"),faults)
    }

    @Test fun shortPauseThenSilenceExpiresEvenWithoutEvents() {
        prime()
        val epoch = poses.last().epoch
        engine.visual(fix(90,tracked=false),ns(105))
        imu(110)
        val held = poses.last()
        assertEquals(Tracking.TRACKING,held.state)
        assertEquals("INERTIAL_ONLY",held.quality)
        assertEquals(ns(60),held.visualNs)
        assertEquals(ns(110),held.sourceNs)
        engine.tick(ns(141))
        assertEquals("LOST",poses.last().quality)
        assertNull(poses.last().transform)
        assertNotEquals(epoch,poses.last().epoch)
        for (ms in 150..210 step 30) {
            engine.visual(fix(ms),ns(ms))
            assertEquals(ms == 210,poses.last().transform != null)
        }
        engine.stop()
        assertEquals(Tracking.STOPPED,poses.last().state)
    }

    @Test fun twoConsistentFixesResumeShortBridgeButImuGapCutsIt() {
        prime()
        val epoch = poses.last().epoch
        engine.visual(fix(85,tracked=false),ns(105))
        for (ms in 105..145 step 5) {
            imu(ms)
            if (ms == 115 || ms == 135) engine.visual(fix(ms-20),ns(ms))
            if (ms == 125) assertEquals("INERTIAL_ONLY",poses.last().quality)
        }
        assertEquals(epoch,poses.last().epoch)
        assertEquals("TRACKING",poses.last().quality)
        assertEquals(ns(115),poses.last().visualNs)
        engine.visual(fix(130,tracked=false),ns(150))
        engine.gap("GYRO_GAP")
        imu(155)
        assertNull(poses.last().transform)
        assertEquals("GYRO_GAP",poses.last().reason)
        assertNotEquals(epoch,poses.last().epoch)
    }

    @Test fun lateImuBracketsEarlyVisualAndWatchdogRejectsStaleFix() {
        prime()
        engine.visual(fix(103),ns(104))
        imu(105)
        imu(110)
        assertEquals(ns(103),poses.last().visualNs)
        engine.visual(fix(130),ns(300))
        assertEquals("STALE_FRAME",poses.last().reason)
        assertNull(poses.last().transform)
    }

    @Test fun mapJumpResetOutOfOrderAndUnknownClock() {
        prime()
        val before = poses.last()
        engine.visual(fix(40),ns(105))
        assertSame(before,poses.last())
        engine.visual(fix(90,2f),ns(110))
        assertNull(poses.last().transform)
        assertNotEquals(before.epoch,poses.last().epoch)
        val broken = poses.last().epoch
        for (ms in 120..180 step 30) {
            engine.visual(fix(ms).copy(reset=ms==120,sensorNs=0L),ns(ms))
            imu(ms)
        }
        assertNotEquals(broken,poses.last().epoch)
        assertEquals(0L,poses.last().sourceNs)
        assertFalse(poses.last().predicted)
        assertNotNull(poses.last().transform)
        engine.visual(fix(210,tracked=false).copy(sensorNs=0),ns(210))
        assertNull(poses.last().transform)
    }

    @Test fun midpointClipsBothEndsForDelayedRampedGyro() {
        val predictor = PosePredictor()
        for (ms in 0..60 step 10) predictor.gyro(ns(ms),Vec3(0f,ms*.1f,0f),gravity)
        predictor.anchor(fix(13))
        val out = requireNotNull(predictor.gyro(ns(70),Vec3(0f,7f,0f),gravity)?.transform)
        val angle = 50f*(.070f*.070f-.013f*.013f)
        assertEquals(angle,q.distance(out.orientation),1e-5f)
    }

    @Test fun delayedBiasedRestThenSlowMotionHasBoundedActualError() {
        val p = PosePredictor()
        var maxError = 0f
        var measured = 0
        fun x(ms: Int) = max(0,ms-3000)*.000006f
        for (ms in 0..5000 step 5) {
            val exposure = ms-65
            if (exposure >= 0 && exposure%30 == 0) p.anchor(fix(exposure,x(exposure)))
            val out = p.gyro(ns(ms),Vec3(0f,.012f,0f),Vec3(.12f,9.81f,0f)) ?: continue
            if (ms > 3500) {
                val actual = requireNotNull(out.transform)
                maxError = max(maxError,abs(actual.position.x-x(ms)))
                assertTrue(q.distance(actual.orientation) < .0003f)
                measured++
            }
        }
        assertTrue(measured > 250)
        assertEquals(.012f,p.gyroBias.y,.001f)
        assertEquals(.12f,p.accelBias.x,.01f)
        assertTrue("max error $maxError m",maxError < .00025f)
    }
}
