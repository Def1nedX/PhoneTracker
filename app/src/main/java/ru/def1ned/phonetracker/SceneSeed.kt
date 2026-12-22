package ru.def1ned.phonetracker

import android.media.Image
import com.google.ar.core.Frame
import com.google.ar.core.TrackingState
import org.opencv.android.OpenCVLoader
import org.opencv.core.*
import org.opencv.features2d.ORB
import org.opencv.imgproc.Imgproc
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal data class SceneSeed(val landmarks: List<Vec3>, val descriptors: ByteArray, val descriptorSize: Int)
internal data class SceneProjection(val pixel: Point, val world: Vec3)

/** Snapshot only. ARCore owns the Frame and all acquired buffers on the renderer thread. */
internal class ArCoreSceneBootstrap(
    private val ready: (SceneSeed) -> Unit,
    private val failed: (String) -> Unit
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean()
    @Volatile private var closed = false
    @Volatile private var done = false
    private var last = 0L

    fun accept(frame: Frame) {
        if (closed || done || frame.camera.trackingState != TrackingState.TRACKING ||
            frame.timestamp - last < 240_000_000L || !busy.compareAndSet(false,true)) return
        last = frame.timestamp
        val snapshot = try {
            frame.acquireCameraImage().use { image ->
                val intrinsics = frame.camera.imageIntrinsics
                val (width,height) = intrinsics.imageDimensions
                if (width != image.width || height != image.height) return@use null
                val pose = frame.camera.pose
                val q = pose.rotationQuaternion
                // ARCore's optical pose looks along local -Z and has +Y up.
                val view = SceneView(Vec3(pose.tx(),pose.ty(),pose.tz()),
                    Quaternion(q[0],q[1],q[2],q[3]) * Quaternion(1f,0f,0f,0f))
                val (fx,fy) = intrinsics.focalLength
                val (cx,cy) = intrinsics.principalPoint
                val points = frame.acquirePointCloud().use { cloud ->
                    val buffer = cloud.points
                    val list = ArrayList<SceneProjection>()
                    while (buffer.remaining() >= 4) {
                        val world = Vec3(buffer.get(),buffer.get(),buffer.get())
                        val confidence = buffer.get()
                        if (confidence < .20f) continue
                        val p = view.local(world)
                        if (p.z !in .2f..8f) continue
                        val x = fx*p.x/p.z + cx
                        val y = fy*p.y/p.z + cy
                        if (x in 20f..(width-20f) && y in 20f..(height-20f))
                            list.add(SceneProjection(Point(x.toDouble(),y.toDouble()),world))
                    }
                    list
                }
                if (points.size < 22) null else Triple(readLuma(image),Size(width.toDouble(),height.toDouble()),points)
            }
        } catch (_: com.google.ar.core.exceptions.NotYetAvailableException) {
            null
        } catch (_: com.google.ar.core.exceptions.DeadlineExceededException) {
            null
        } catch (_: com.google.ar.core.exceptions.ResourceExhaustedException) {
            null
        }
        if (snapshot == null) {
            busy.set(false)
            return
        }
        val work = Runnable {
            try {
                if (!closed && !done) SceneSeedBuilder.build(snapshot.first,snapshot.second,snapshot.third)?.let {
                    if (!closed) {
                        done = true
                        ready(it)
                    }
                }
            } catch (e: LinkageError) {
                done = true
                if (!closed) failed("OpenCV не загрузился")
            } catch (e: Exception) {
                done = true
                if (!closed) failed(e.message ?: "Не удалось создать карту сцены")
            } finally {
                busy.set(false)
            }
        }
        try {
            worker.execute(work)
        } catch (_: RejectedExecutionException) {
            busy.set(false)
        }
    }

    private fun readLuma(image: Image): ByteArray {
        val plane = image.planes[0]
        return ByteArray(image.width*image.height).also {
            copyLuma(plane.buffer,plane.rowStride,plane.pixelStride,image.width,image.height,it)
        }
    }

    override fun close() {
        closed = true
        worker.shutdown()
    }
}

internal object SceneSeedBuilder {
    fun build(y: ByteArray, size: Size, points: List<SceneProjection>): SceneSeed? {
        check(OpenCVLoader.initLocal()) { "OpenCV не загрузился" }
        val full = Mat(size,CvType.CV_8UC1)
        val gray = Mat()
        val keys = MatOfKeyPoint()
        val descriptors = Mat()
        val noMask = Mat()
        val orb = sceneOrb()
        try {
            full.put(0,0,y)
            val w = minOf(640.0,size.width)
            val h = (size.height*w/size.width).toInt().toDouble()
            val sx = size.width/w
            val sy = size.height/h
            if (w == size.width) full.copyTo(gray) else Imgproc.resize(full,gray,Size(w,h),0.0,0.0,Imgproc.INTER_AREA)
            orb.detectAndCompute(gray,noMask,keys,descriptors)
            if (descriptors.empty()) return null
            val locations = ArrayList<Vec3>()
            val pixels = ArrayList<Point>()
            val rows = ByteArray(descriptors.rows()*descriptors.cols())
            val row = ByteArray(descriptors.cols())
            val used = HashSet<Int>()
            val cellUse = HashMap<Pair<Int,Int>,Int>()
            for ((i,key) in keys.toArray().withIndex()) {
                val px = key.pt.x*sx
                val py = key.pt.y*sy
                val cell = (key.pt.x.toInt()/32) to (key.pt.y.toInt()/32)
                if (cellUse.getOrDefault(cell,0) >= 4) continue
                var match = -1
                var best = (3.0*maxOf(sx,sy)).let { it*it }
                for ((j,point) in points.withIndex()) {
                    if (j in used) continue
                    val dx = point.pixel.x-px
                    val dy = point.pixel.y-py
                    val distance = dx*dx + dy*dy
                    if (distance < best) {
                        best = distance
                        match = j
                    }
                }
                if (match < 0) continue
                used.add(match)
                cellUse[cell] = cellUse.getOrDefault(cell,0) + 1
                descriptors.get(i,0,row)
                row.copyInto(rows, locations.size*row.size)
                locations.add(points[match].world)
                pixels.add(key.pt)
            }
            if (locations.size < 24 || !sceneSpread(pixels,w,h)) return null
            return SceneSeed(locations,rows.copyOf(locations.size*row.size),row.size)
        } finally {
            orb.clear()
            listOf(full,gray,keys,descriptors,noMask).forEach(Mat::release)
        }
    }

}

internal fun sceneOrb(): ORB = ORB.create(650,1.2f,6,24,0,2,ORB.HARRIS_SCORE,31,12)

internal fun sceneSpread(points: List<Point>, width: Double, height: Double): Boolean =
    points.isNotEmpty() &&
        (points.maxOf { it.x }-points.minOf { it.x })*(points.maxOf { it.y }-points.minOf { it.y }) >= width*height*.045
