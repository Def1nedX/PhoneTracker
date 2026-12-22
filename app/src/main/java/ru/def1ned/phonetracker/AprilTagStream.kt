package ru.def1ned.phonetracker

import java.nio.ByteBuffer
import java.util.TreeMap

internal enum class TagVideo(val label: String, val width: Int, val height: Int, val highSpeed: Boolean) {
    FAST("Скорость · 640×480", 640, 480, true),
    HD("Детали · 1280×720", 1280, 720, true),
    YUV("Совместимость · YUV", 640, 480, false)
}

internal data class TagConfig(val sideMm: Double = 160.0, val manual: String = "", val video: TagVideo = TagVideo.FAST) {
    val lens = TagLens.parse(manual)
    val valid = sideMm in 10.0..2000.0 && (manual.isBlank() || lens != null)
}

/** Converts world poses and world up to the coordinates captured by the origin button. */
internal class AprilTagCoordinates {
    private val processor = PoseProcessor()
    private var origin: Transform? = null
    private var reset = false
    private var last = 0L

    fun resetOrigin() { reset = true }

    fun fix(timestamp: Long, sensorNs: Long, phone: Transform?, reason: String,
            canBridge: Boolean = false): VisualFix? {
        if (timestamp <= last) return null
        last = timestamp
        val changed = reset && phone != null
        if (changed) origin = phone
        if (changed) reset = false
        val relative = phone?.let { processor.relative(it, origin) }
        val state = if (relative == null) Tracking.PAUSED else Tracking.TRACKING
        val data = PoseData(timestamp, state, relative, reason = reason)
        val up = Vec3(0f,9.80665f,0f)
        val gravity = origin?.orientation?.inverse()?.rotate(up) ?: up
        return VisualFix(data, sensorNs, gravity, changed, canBridge)
    }
}

/** At most three Images waiting for matching metadata. Never use another frame's crop or exposure. */
internal class TagFrames<I : AutoCloseable, M : Any> : AutoCloseable {
    private val images = TreeMap<Long,I>()
    private val metadata = TreeMap<Long,M>()
    private var consumed = 0L
    fun image(ns: Long, image: I) {
        if (ns <= consumed) return image.close()
        images.put(ns, image)?.close()
        if (images.size > 3) images.pollFirstEntry()?.value?.close()
    }
    fun metadata(ns: Long, result: M) {
        if (ns > consumed) metadata[ns] = result
        if (metadata.size > 8) metadata.pollFirstEntry()
    }
    fun latest(): Pair<I,M>? {
        val t = images.descendingKeySet().firstOrNull { it in metadata } ?: return null
        consumed = t
        val pair = checkNotNull(images.remove(t)) to checkNotNull(metadata.remove(t))
        images.headMap(t).values.forEach { it.close() }
        images.headMap(t).clear()
        metadata.headMap(t).clear()
        return pair
    }
    override fun close() {
        images.values.forEach { it.close() }
        images.clear()
        metadata.clear()
    }
}

internal fun copyLuma(src: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int, dst: ByteArray) {
    val base = src.position()
    require(width > 0 && height > 0 && pixelStride > 0 && dst.size == width*height)
    require(rowStride >= (width-1)*pixelStride+1)
    if (rowStride == width && pixelStride == 1) {
        src.get(dst)
        return
    }
    for (row in 0 until height) {
        val index = base + row*rowStride
        if (pixelStride == 1) {
            src.position(index)
            src.get(dst, row*width, width)
        } else for (col in 0 until width) dst[row*width+col] = src.get(index + col*pixelStride)
    }
}
