package ru.def1ned.phonetracker

import org.junit.Assert.*
import org.junit.Test

class CameraModeTest {
    private val full = CameraMode(1920, 1080, 60)
    private val low = full.copy(fps = 30)
    private val fast = CameraMode(1280, 720, 120)
    private val modes = listOf(low, fast, full)

    @Test fun autoPrioritizesResolution() {
        assertEquals(full, full.copy(fps = 0).rank(modes).first())
        assertEquals(fast, fast.copy(fps = 0).rank(modes).first())
    }

    @Test fun fallbackDoesNotInventPairs() {
        assertEquals(full, full.copy(fps = 120).rank(modes).first())
        assertEquals(low, CameraMode(1900, 1080, 32).rank(modes).first())
        assertTrue(full.rank(emptyList()).isEmpty())
    }

    @Test fun sustainedDropOnly() {
        val auto = AutoRate()
        repeat(5) { assertNull(auto.lowerIfUnstable(full, modes, FrameRates(30,30))) }
        assertEquals(low, auto.lowerIfUnstable(full, modes, FrameRates(30,30)))
        repeat(10) { assertNull(auto.lowerIfUnstable(full, modes, FrameRates(44,44))) }
    }

    @Test fun independentClocks() {
        val meter = FrameMeter()
        for (i in 0L..30L) meter.record(1 + i*1_000_000_000/60, 1 + i*1_000_000_000/30)
        assertEquals(FrameRates(60,30), meter.rates)
    }
}
