package ru.def1ned.phonetracker

import org.junit.Assert.*
import org.junit.Test
import org.opencv.core.Point
import org.opencv.core.Size
import kotlin.math.roundToInt
import kotlin.random.Random

class AprilTagSceneTest {
    @Test fun camera2RelocalizesFromSceneSeedWithoutAnyTag() {
        val w = 640
        val h = 480
        val lens = TagLens(w,h,500.0,500.0,320.0,240.0)
        val random = Random(31)
        val pattern = ByteArray((w/2)*(h/2)) { random.nextInt(20,236).toByte() }
        fun depth(y: Int) = 1.5 + (y/160)*.5
        fun image(offset: Double) = ByteArray(w*h) { i ->
            val y = i/w
            val x = i%w + (lens.fx*offset/depth(y)).roundToInt()
            if (x >= w) 120 else pattern[(y/2)*(w/2)+x/2]
        }
        val cloud = (30 until h-30 step 5).flatMap { y ->
            (30 until w-30 step 5).map { x ->
                val z = depth(y)
                SceneProjection(Point(x.toDouble(),y.toDouble()),
                    Vec3(((x-lens.cx)*z/lens.fx).toFloat(),((y-lens.cy)*z/lens.fy).toFloat(),z.toFloat()))
            }
        }
        val seed = requireNotNull(SceneSeedBuilder.build(image(0.0),Size(w.toDouble(),h.toDouble()),cloud))
        AprilTagScene(seed).use { scene ->
            for (i in 0..5) {
                val expected = .060 + i*.006
                val result = scene.update(image(expected),w,h,lens,90,null,null,(i+1)*16_666_667L)
                val pose = requireNotNull(result.pose) { "frame $i, points ${result.landmarks}" }
                assertTrue("pose $pose", (pose.position-Vec3(expected.toFloat(),0f,0f)).length() < .045f)
            }
        }
    }

    @Test fun followsSceneAfterTagDisappears() {
        val lens = TagLens(640,480,500.0,500.0,320.0,240.0)
        val random = Random(23)
        val landmarks = (0 until 8).flatMap { row -> (0 until 10).map { col ->
            val z = random.nextDouble(1.0, 2.8)
            val x = (58 + col*56 - lens.cx)*z/lens.fx
            val y = (57 + row*51 - lens.cy)*z/lens.fy
            val patch = ByteArray(49) { if (random.nextBoolean()) 20 else 230.toByte() }
            Triple(Vec3(x.toFloat(),y.toFloat(),z.toFloat()),patch,z)
        } }
        fun image(offset: Double): ByteArray {
            val image = ByteArray(lens.width*lens.height) { 115 }
            for ((point,patch,z) in landmarks) {
                val px = (lens.cx + lens.fx*(point.x-offset)/z).roundToInt()
                val py = (lens.cy + lens.fy*point.y/z).roundToInt()
                if (px !in 10 until lens.width-10) continue
                for (y in 0 until 14) for (x in 0 until 14)
                    image[(py+y-7)*lens.width + px+x-7] = patch[(y/2)*7+x/2]
            }
            return image
        }
        val opticalAxes = Quaternion(0f,0f,0f,1f)
        AprilTagScene().use { scene ->
            for (i in 0..15) {
                val x = i*.018
                val expected = SceneView(Vec3(x.toFloat(),0f,0f),opticalAxes).phonePose(90)
                val result = scene.update(image(x),lens.width,lens.height,lens,90,
                    expected.takeIf { i < 7 },null,(i+1)*16_666_667L)
                if (i >= 7) {
                    assertTrue("frame $i, points ${result.landmarks}", result.bootstrapped)
                    val pose = requireNotNull(result.pose)
                    assertTrue("frame $i, pose $pose", (pose.position-expected.position).length() < .045f)
                    assertTrue("frame $i, pose $pose", pose.orientation.distance(expected.orientation) < .045f)
                }
            }
        }
    }
}
