package ru.def1ned.phonetracker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import javax.imageio.ImageIO
import kotlin.math.*

private class AprilTagStream(emit: (PoseData) -> Unit) {
    private val engine = TrackingEngine(emit)
    private val coordinates = AprilTagCoordinates()
    fun resetOrigin() = coordinates.resetOrigin()
    fun frame(timestamp: Long, sensorNs: Long, now: Long, phone: Transform?, reason: String) {
        coordinates.fix(timestamp,sensorNs,phone,reason)?.let { engine.visual(it,now) }
    }
    fun tick(now: Long) = engine.tick(now)
    fun stop() = engine.stop()
}

class AprilTagTest {
    private val lens = TagLens(640,480,600.0,596.0,318.0,243.0)
    private val front = Transform(Vec3(0f,0f,.6f), Quaternion(0f,0f,0f,1f))
    private fun nativeHost() = assumeTrue(System.getProperty("os.name") == "Linux")

    // Independent forward model: place corners in the printed sheet, then look through the phone.
    private fun project(phone: Transform, sensor: Int = 0, k: TagLens = lens): DoubleArray {
        val points = DoubleArray(8)
        for (i in 0..3) {
            val corner = Vec3(if (i == 1 || i == 2) .08f else -.08f, if (i < 2) -.08f else .08f, 0f)
            val a = phone.orientation.inverse().rotate(corner - phone.position)
            val (right,down) = when (sensor) {
                0 -> a.x to -a.y
                90 -> -a.y to -a.x
                180 -> -a.x to a.y
                270 -> a.y to a.x
                else -> error("Invalid rotation")
            }
            val x = right / -a.z.toDouble()
            val y = down / -a.z.toDouble()
            val r2 = x*x+y*y
            val (k1,k2,k3,p1,p2) = k.d.ifEmpty { List(5) { 0.0 } }
            val s = 1 + k1*r2 + k2*r2*r2 + k3*r2*r2*r2
            val u = x*s + 2*p1*x*y + p2*(r2+2*x*x)
            val v = y*s + p1*(r2+2*y*y) + 2*p2*x*y
            points[2*i] = k.fx*u + k.skew*v + k.cx
            points[2*i+1] = k.fy*v + k.cy
        }
        return points
    }

    private fun recovered(phone: Transform, sensor: Int = 0, k: TagLens = lens): Transform {
        val pose = requireNotNull(AprilTagGeometry.solve(project(phone,sensor,k),.16,k,sensor))
        assertTrue("rms ${pose.rms}",pose.rms < .04)
        assertTrue("position ${pose.phone}",(pose.phone.position-phone.position).length() < .001f)
        assertTrue("rotation ${pose.phone}",pose.phone.orientation.distance(phone.orientation) < .002f)
        return pose.phone
    }

    @Test fun inverseDirectionScaleAndRotation() {
        nativeHost()
        val tilt = Quaternion(.05f,-.08f,.13f,.98f).unit()
        for (sensor in listOf(0,90,180,270)) {
            recovered(front,sensor)
            val moved = recovered(front.copy(position = Vec3(.06f,.04f,.78f)),sensor)
            assertTrue(moved.position.x > 0 && moved.position.y > 0 && moved.position.z > .6)
            recovered(Transform(Vec3(.03f,-.04f,.74f),tilt),sensor)
            recovered(front.copy(orientation = Quaternion(0f,0f,.7071068f,.7071068f)),sensor)
        }
        val half = requireNotNull(AprilTagGeometry.solve(project(front),.08,lens,0))
        assertEquals(.3f,half.phone.position.z,.0002f)
    }

    @Test fun invalidPerFramePrincipalPointFallsBackToCameraCharacteristics() {
        val incomplete = floatArrayOf(2835.75f, 2835.75f, 0f, 0f, 0f)
        val camera = floatArrayOf(2780f, 2780f, 2048f, 1536f, 0f)
        val lens = TagLens.cameraIntrinsics(4096, 3072, incomplete, camera, emptyList())
        val yuv = lens?.forStream(0, 0, 4096, 3072, 640, 480)
        assertNotNull(yuv)
        assertEquals(320.0, yuv!!.cx, 1e-6)
        assertEquals(240.0, yuv.cy, 1e-6)
        assertNull(TagLens.cameraIntrinsics(4096, 3072, incomplete, null, emptyList()))
    }

    @Test fun nonCenteredCropScaleAndDistortion() {
        val sensor = TagLens(4000,3000,3500.0,3600.0,1990.0,1490.0,7.0,
            listOf(-.24,.07,.001,.004,-.003))
        val k = requireNotNull(sensor.forStream(200,300,3200,2400,1280,720))
        assertEquals(1400.0,k.fx,1e-9)
        assertEquals(1440.0,k.fy,1e-9)
        assertEquals(716.0,k.cx,1e-9)
        assertEquals(356.0,k.cy,1e-9)
        val narrow = requireNotNull(sensor.forStream(0,0,4000,3000,480,480))
        assertEquals(238.4,narrow.cx,1e-9)
        assertNull(sensor.forStream(900,0,3200,2400,640,480))
        val tilt = Quaternion(.02f,-.05f,.08f,1f).unit()
        val clipped = project(Transform(Vec3(.09f,-.025f,.85f),tilt),90,k)
        assertTrue(clipped[1] > k.height)
        assertNull(AprilTagGeometry.solve(clipped,.16,k,90))
        nativeHost()
        recovered(Transform(Vec3(.01f,-.025f,.85f),tilt),90,k)
    }

    @Test fun refuseBadCalibrationOrCorners() {
        assertEquals(lens, TagLens.parse("640 480 600 596 318 243"))
        listOf("", "640 480 0 0 320 240", "640 480 NaN 500 320 240",
            "640 480 500 500 320 240 -0.3", "640.5 480 500 500 320 240").forEach {
            assertNull(TagLens.parse(it))
        }
        val good = project(front)
        assertNull(AprilTagGeometry.solve(good,0.0,lens,0))
        assertNull(AprilTagGeometry.solve(good,.16,lens,45))
        assertNull(AprilTagGeometry.solve(good,.16,lens.copy(fx = Double.NaN),0))
        assertNull(AprilTagGeometry.solve(DoubleArray(8) { 300.0 },.16,lens,0))
        assertNull(AprilTagGeometry.solve(DoubleArray(8) { 100.0+it*30 },.16,lens,0))
        assertNull(AprilTagGeometry.solve(good.clone().apply { this[0]=Double.NaN },.16,lens,0))
        assertNull(AprilTagGeometry.solve(good.clone().apply { this[3]=0.0 },.16,lens,0))
        nativeHost()
        assertNull(AprilTagGeometry.solve(good.clone().apply { this[2]-=60 },.16,lens,0))
    }

    @Test fun detectPerspectiveImageWithPortraitMount() {
        nativeHost()
        val tag = ImageIO.read(File(checkNotNull(System.getProperty("tag.image"))))
        val expected = Transform(Vec3(-.05f,-.03f,.55f),Quaternion(.075f,-.12f,.13f,.98f).unit())
        // Trace a ray through each raw sensor pixel to the plane of the printed 10x10 grid.
        // For a 90° back sensor the image right axis points to the bottom of the phone.
        val pixels = ByteArray(lens.width * lens.height) { index ->
            val u = (index%lens.width + .5 - lens.cx)/lens.fx
            val v = (index/lens.width + .5 - lens.cy)/lens.fy
            val dir = expected.orientation.rotate(Vec3(-v.toFloat(),-u.toFloat(),-1f))
            val distance = -expected.position.z / dir.z
            val x = floor(5 + (expected.position.x + distance*dir.x)/.020).toInt()
            val y = floor(5 - (expected.position.y + distance*dir.y)/.020).toInt()
            if (x in 0..9 && y in 0..9) tag.getRGB(x,y).toByte() else -1
        }
        for (decimate in listOf(1f, 2f, 3f)) {
            AprilTagDetector(decimate).use { detector ->
                val p = requireNotNull(detector.detect(pixels,lens.width,lens.height))
                val solution = requireNotNull(AprilTagGeometry.solve(p,.16,lens,90))
                assertTrue("pose $solution at $decimate", (expected.position - solution.phone.position).length() < .01f)
                assertTrue("pose $solution at $decimate", expected.orientation.distance(solution.phone.orientation) < .02f)
            }
        }
    }

    @Test fun detectOfficialImageAndPassRealFramesThroughTrackingAndSerializer() {
        nativeHost()
        val tag = ImageIO.read(File(checkNotNull(System.getProperty("tag.image"))))
        val k = TagLens(640,480,600.0,600.0,320.0,240.0)
        val white = ByteArray(640*480) { -1 }
        fun draw(x0: Int, pixels: ByteArray, dark: Byte = 0) {
            for (y in 0 until 200) for (x in 0 until 200) {
                if ((tag.getRGB(x/20,y/20) and 255) == 0) pixels[(140+y)*640 + x0+x] = dark
            }
        }
        val marked = white.clone().also { draw(220,it) }
        val output = mutableListOf<PoseData>()
        val stream = AprilTagStream { output += it }
        val base = 9_007_199_254_740_993L
        AprilTagDetector().use { detector ->
            assertNull(detector.detect(white.clone().also { draw(50,it); draw(350,it) },640,480))
            assertNull(detector.detect(white.clone().also { draw(220,it,-12) },640,480))
            for (i in 0..7) {
                val visible = i != 3 && i != 4
                val p = detector.detect(if (visible) marked else white,640,480)
                assertEquals(visible,p != null)
                val pose = p?.let { requireNotNull(AprilTagGeometry.solve(it,.16,k,0)).phone }
                if (pose != null) {
                    assertTrue("pose $pose",(front.position - pose.position).length() < .01f)
                    assertTrue(front.orientation.distance(pose.orientation) < .02f)
                }
                val t = base + 33_000_000L*i
                stream.frame(t,t+2_000_000,t+10_000_000,pose,if (visible) "APRILTAG" else "TAG_LOST")
            }
        }
        stream.stop()
        assertEquals(listOf("RECOVERING","RECOVERING","TRACKING","LOST","LOST",
            "RECOVERING","RECOVERING","TRACKING","LOST"),output.map { it.quality })
        assertNotEquals(output[2].epoch,output[7].epoch)
        assertEquals(output[3].epoch,output[7].epoch)
        assertEquals(Tracking.STOPPED,output.last().state)
        val wire = output.mapIndexed { i,pose ->
            val json = PoseSerializer.encode(pose,i+1L,pose.timestampNs+12_000_000L,null)
            val obj = JSONObject(json)
            assertEquals(pose.timestampNs.toString(),obj.get("timestamp_ns"))
            assertEquals(pose.transform == null,obj.isNull("position"))
            assertEquals(pose.transform == null,obj.isNull("orientation"))
            assertFalse(obj.has("predicted"))
            json
        }
        val file = File(checkNotNull(System.getProperty("tag.packets")))
        checkNotNull(file.parentFile).mkdirs()
        file.writeText(wire.joinToString("\n",postfix="\n"))
    }

    @Test fun resetUnknownClockAndTimeoutHaveBoundaries() {
        val out = mutableListOf<PoseData>()
        val stream = AprilTagStream { out += it }
        fun frame(i: Int) = stream.frame(i*30_000_000L,0L,i*30_000_000L,front,"APRILTAG_NO_REALTIME")
        for (i in 1..3) frame(i)
        val epoch = out.last().epoch
        assertEquals(0L,out.last().sourceNs)
        assertNotNull(out.last().transform)
        stream.resetOrigin()
        for (i in 4..6) frame(i)
        assertNotEquals(epoch,out.last().epoch)
        assertTrue(out.last().transform!!.position.length() < 1e-6f)
        frame(5)
        assertEquals(180_000_000L,out.last().timestampNs)
        stream.tick(321_000_000L)
        assertNull(out.last().transform)
        assertEquals("TIMEOUT",out.last().reason)
    }

    @Test fun stridedYAndNewestMatchedFrame() {
        val src = ByteBuffer.wrap(byteArrayOf(99,1,0,2,0,0,3,0,4))
        src.position(1)
        val dst = ByteArray(4)
        copyLuma(src,5,2,2,2,dst)
        assertArrayEquals(byteArrayOf(1,2,3,4),dst)
        copyLuma(ByteBuffer.wrap(byteArrayOf(5,6,0,7,8)),3,1,2,2,dst)
        assertArrayEquals(byteArrayOf(5,6,7,8),dst)
        val closed = mutableListOf<Long>()
        val queue = TagFrames<AutoCloseable,Long>()
        for (i in 1L..8L) queue.image(i,AutoCloseable { closed.add(i) })
        assertEquals((1L..5L).toList(),closed)
        queue.metadata(6,6)
        queue.metadata(7,7)
        val (image,meta) = requireNotNull(queue.latest())
        assertEquals(7L,meta)
        image.close()
        assertNull(queue.latest())
        queue.metadata(8,8)
        queue.close()
        assertEquals((1L..8L).toList(),closed)
    }
}
