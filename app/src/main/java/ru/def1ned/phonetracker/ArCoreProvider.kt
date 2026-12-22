package ru.def1ned.phonetracker

import android.app.Activity
import android.opengl.GLSurfaceView

internal class ArCoreProvider(
    private val activity: Activity,
    send: (PoseData) -> Unit,
    onFrame: (FrameRates, String) -> Unit,
    onError: (String) -> Unit
) : TrackingProvider<PoseData> {
    private val fusion = HybridTracker(activity.applicationContext, send)
    private var running = false
    @Volatile private var generation = 0
    private val tracker = ArCoreTracker { fix, rates, reason ->
        val source = generation
        fusion.accept(fix)
        activity.runOnUiThread { if (running && generation == source) onFrame(rates, reason) }
    }
    private val renderer = CameraRenderer(tracker, { activity.display?.rotation ?: 0 }) { error ->
        val source = generation
        activity.runOnUiThread { if (running && generation == source) onError(error) }
    }
    val preview = GLSurfaceView(activity).apply {
        setEGLContextClientVersion(3)
        setRenderer(renderer)
        keepScreenOn = true
        onPause()
    }
    var request = CameraMode(1920, 1080, 0)
    var prediction = true
        set(value) {
            if (field == value) return
            field = value
            if (running) fusion.start(value)
        }
    val hasSession get() = tracker.session != null
    val current get() = tracker.current
    val catalog get() = tracker.catalog
    fun observeFrames(observer: ((com.google.ar.core.Frame) -> Unit)?) {
        renderer.observeFrame = observer
    }
    override val latest get() = fusion.latest

    override fun start(): Boolean {
        if (running) return true
        if (!tracker.resume(activity, request)) return false
        running = true
        try {
            fusion.start(prediction)
            renderer.restart()
            preview.onResume()
        } catch (e: Exception) {
            stop()
            throw e
        }
        return true
    }

    override fun stop() {
        if (!running) return
        running = false
        generation++
        fusion.stop()
        try {
            preview.onPause()
        } finally {
            tracker.pause()
        }
    }

    override fun resetOrigin() = tracker.resetOrigin()

    /** A configuration change needs a fresh ARCore session. */
    fun discardSession(after: () -> Unit) {
        stop()
        tracker.close { activity.runOnUiThread { after() } }
    }

    override fun close() {
        stop()
        fusion.close()
        tracker.close()
    }
}
