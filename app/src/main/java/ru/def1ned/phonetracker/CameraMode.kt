package ru.def1ned.phonetracker

import kotlin.math.abs
import kotlin.math.roundToInt

data class CameraMode(val width: Int, val height: Int, val fps: Int) {
    val size get() = "$width×$height"
    val label get() = "$size · $fps FPS"

    // fps=0 represents Auto only in a request, never a hardware configuration.
    fun rank(modes: List<CameraMode>) = modes.distinct().sortedWith(
        compareBy<CameraMode> {
            val dx = it.width.toLong() - width
            val dy = it.height.toLong() - height
            dx*dx + dy*dy
        }.thenBy { if (fps == 0) -it.fps else abs(it.fps - fps) }.thenBy { it.fps }
    )
}

data class FrameRates(val camera: Int = 0, val processed: Int = 0)

/** Independent clock domains. Count unique camera timestamps, not display refreshes. */
class FrameMeter {
    private var firstCamera = 0L
    private var firstDone = 0L
    private var lastCamera = 0L
    private var received = 0
    private var processed = 0
    var rates = FrameRates()
        private set

    fun record(camera: Long, done: Long): Boolean {
        if (firstDone == 0L || camera < lastCamera) {
            firstCamera = camera
            firstDone = done
            lastCamera = camera
            received = 0
            processed = 0
            return false
        }
        if (camera > lastCamera) received++
        lastCamera = camera
        processed++
        if (done - firstDone < 1_000_000_000L) return false
        rates = FrameRates(
            if (camera > firstCamera) (received * 1e9 / (camera - firstCamera)).roundToInt() else 0,
            (processed * 1e9 / (done - firstDone)).roundToInt()
        )
        firstCamera = camera
        firstDone = done
        received = 0
        processed = 0
        return true
    }
}

class AutoRate {
    private var slowWindows = 0
    fun lowerIfUnstable(current: CameraMode, modes: List<CameraMode>, rates: FrameRates): CameraMode? {
        val actual = minOf(rates.camera, rates.processed)
        slowWindows = if (actual < current.fps * .8) slowWindows + 1 else 0
        if (slowWindows < 6) return null
        slowWindows = 0
        return modes.filter { it.size == current.size && it.fps < current.fps && it.fps >= actual * .9 }
            .maxByOrNull { it.fps }
    }
}
