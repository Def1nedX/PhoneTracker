package ru.def1ned.phonetracker

import org.opencv.android.OpenCVLoader
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.features2d.BFMatcher
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import kotlin.math.abs
import kotlin.math.hypot

/** A local metric map initialized from ARCore landmarks or two observed tag poses. */
internal class AprilTagScene(private val seed: SceneSeed? = null) : AutoCloseable {
    private data class Track(val pixel: Point, var first: SceneRay? = null, var world: Vec3? = null)
    private data class Observation(val track: Track, val ray: Vec3)
    internal data class Result(val pose: Transform?, val landmarks: Int, val bootstrapped: Boolean)

    init {
        check(OpenCVLoader.initLocal()) { "Не удалось загрузить OpenCV" }
        Core.setNumThreads(2)
    }

    private val raw = Mat()
    private var previous = Mat()
    private var current = Mat()
    private val mask = Mat()
    private val oldPoints = MatOfPoint2f()
    private val newPoints = MatOfPoint2f()
    private val reverse = MatOfPoint2f()
    private val forwardStatus = MatOfByte()
    private val backwardStatus = MatOfByte()
    private val error = MatOfFloat()
    private val reverseError = MatOfFloat()
    private val corners = MatOfPoint()
    private val objectPoints = MatOfPoint3f()
    private val imagePoints = MatOfPoint2f()
    private val k = Mat.eye(3,3,CvType.CV_64F)
    private val distortion = MatOfDouble()
    private val rvec = Mat()
    private val tvec = Mat()
    private val rotation = Mat()
    private val inliers = Mat()
    private val trackLimit = if (seed == null) 140 else 100
    private val tracks = ArrayList<Track>(trackLimit)
    private val lkWindow = Size(19.0,19.0)
    private val lkStop = TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 16, .025)
    private val identity = Quaternion(0f,0f,0f,1f)
    private var lastTime = 0L
    private var lastSize: Pair<Int, Int>? = null
    private var lastLens: TagLens? = null
    private var lastPose: Transform? = null
    private var turns = 0
    private var lastMatch = 0L
    private val relocalizer = seed?.let(::SceneRelocalizer)
    var mapped = false
        private set

    fun update(y: ByteArray, width: Int, height: Int, lens: TagLens?, sensorDegrees: Int,
               tag: Transform?, tagCorners: DoubleArray?, timestamp: Long): Result {
        if (lens == null) {
            clear()
            return Result(null,0,false)
        }
        val size = width to height
        val priorLens = lastLens
        if (lastTime != 0L && (timestamp - lastTime !in 1L..100_000_000L || lastSize != size ||
                priorLens != null && !compatible(priorLens,lens))) clear()
        lastTime = timestamp
        lastSize = size
        lastLens = lens
        raw.create(height,width,CvType.CV_8UC1)
        raw.put(0,0,y)
        val w = minOf(640,width)
        val h = height*w/width
        if (w == width) raw.copyTo(current)
        else Imgproc.resize(raw,current,Size(w.toDouble(),h.toDouble()),0.0,0.0,Imgproc.INTER_AREA)
        val sx = width.toDouble()/w
        val sy = height.toDouble()/h
        follow(lens,sx,sy)
        val estimated = if (mapped) locate(tracks,lens,sx,sy,sensorDegrees) else null
        val estimate = estimated ?: relocalize(lens,sx,sy,sensorDegrees,timestamp)
        if (estimate == null && tag != null && (mapped || lastPose?.let {
                (it.position-tag.position).length() > .35f
            } == true)) {
            tracks.clear()
            mapped = false
        } else if (estimate != null && tag != null &&
            ((estimate.position-tag.position).length() > .10f || estimate.orientation.distance(tag.orientation) > .20f)) {
            tracks.clear()
            mapped = false
        }
        val pose = tag ?: estimate
        if (pose != null) {
            if (tracks.size < trackLimit*3/4 && (turns++ % 3 == 0 || tracks.size < 35)) seed(tagCorners,sx,sy)
            extend(SceneView.of(pose,sensorDegrees),lens,sx,sy)
            lastPose = pose
        }
        val points = tracks.count { it.world != null }
        mapped = points >= 14
        val swap = previous
        previous = current
        current = swap
        return Result(pose,points,mapped)
    }

    private fun compatible(a: TagLens, b: TagLens): Boolean =
        abs(a.fx-b.fx) <= a.fx*.025 && abs(a.fy-b.fy) <= a.fy*.025 &&
            abs(a.cx-b.cx) <= 3 && abs(a.cy-b.cy) <= 3

    private fun clear() {
        tracks.clear()
        lastTime = 0L
        lastPose = null
        lastMatch = 0L
        mapped = false
    }

    private fun follow(lens: TagLens, sx: Double, sy: Double) {
        if (tracks.isEmpty()) return
        oldPoints.fromList(tracks.map { it.pixel })
        Video.calcOpticalFlowPyrLK(previous,current,oldPoints,newPoints,forwardStatus,error,lkWindow,2,lkStop)
        Video.calcOpticalFlowPyrLK(current,previous,newPoints,reverse,backwardStatus,reverseError,lkWindow,2,lkStop)
        val next = newPoints.toArray()
        val back = reverse.toArray()
        val good = forwardStatus.toArray()
        val reverseGood = backwardStatus.toArray()
        val residual = error.toArray()
        val retained = tracks.indices.mapNotNull { i ->
            val before = tracks[i]
            val p = next[i]
            if (good[i] == 0.toByte() || reverseGood[i] == 0.toByte() || residual[i] > 28f ||
                hypot(back[i].x-before.pixel.x, back[i].y-before.pixel.y) > 1.15 ||
                lens.rayAt((p.x+.5)*sx,(p.y+.5)*sy) == null) null
            else before.copy(pixel = p)
        }
        tracks.clear()
        tracks.addAll(retained)
    }

    private fun seed(tagCorners: DoubleArray?, sx: Double, sy: Double) {
        mask.create(current.rows(),current.cols(),CvType.CV_8UC1)
        mask.setTo(Scalar(255.0))
        if (tagCorners != null) {
            val xs = (0..6 step 2).map { tagCorners[it]/sx }
            val ys = (1..7 step 2).map { tagCorners[it]/sy }
            Imgproc.rectangle(mask,Point(xs.min()-6,ys.min()-6),Point(xs.max()+6,ys.max()+6),Scalar(0.0),-1)
        }
        for (track in tracks) Imgproc.circle(mask,track.pixel,12,Scalar(0.0),-1)
        Imgproc.goodFeaturesToTrack(current,corners,trackLimit-tracks.size,.015,13.0,mask)
        for (point in corners.toArray()) tracks.add(Track(point))
    }

    private fun extend(view: SceneView, lens: TagLens, sx: Double, sy: Double) {
        for (track in tracks) {
            if (track.world != null) continue
            val ray = lens.rayAt((track.pixel.x+.5)*sx,(track.pixel.y+.5)*sy) ?: continue
            val sample = SceneRay(view,ray)
            val first = track.first
            if (first == null || (first.view.center-view.center).length() > .75f) {
                track.first = sample
                continue
            }
            val point = first.intersect(sample) ?: continue
            if (reprojection(first,point,lens,sx,sy) < 1.6 && reprojection(sample,point,lens,sx,sy) < 1.6)
                track.world = point
        }
    }

    private fun reprojection(sample: SceneRay, point: Vec3, lens: TagLens, sx: Double, sy: Double): Double {
        val local = sample.view.local(point)
        if (local.z < .1) return Double.POSITIVE_INFINITY
        return hypot((local.x/local.z-sample.ray.x)*lens.fx/sx,(local.y/local.z-sample.ray.y)*lens.fy/sy)
    }

    private fun relocalize(lens: TagLens, sx: Double, sy: Double, degrees: Int, timestamp: Long): Transform? {
        val matcher = relocalizer ?: return null
        if (lastMatch > 0L && timestamp-lastMatch < 280_000_000L) return null
        lastMatch = timestamp
        val matches = matcher.matches(current).map { (point, world) -> Track(point,world = world) }
        val pose = locate(matches,lens,sx,sy,degrees,relocalizing = true) ?: return null
        tracks.clear()
        tracks.addAll(matches.filter { it.world != null }.take(trackLimit))
        return pose
    }

    private fun locate(candidates: List<Track>, lens: TagLens, sx: Double, sy: Double, degrees: Int,
                       relocalizing: Boolean = false): Transform? {
        val visible = candidates.mapNotNull { track ->
            if (track.world == null) null
            else lens.rayAt((track.pixel.x+.5)*sx,(track.pixel.y+.5)*sy)?.let { Observation(track,it) }
        }
        if (visible.size < 12) return null
        objectPoints.fromList(visible.map { it.track.world!!.run { Point3(x.toDouble(),y.toDouble(),z.toDouble()) } })
        val fx = lens.fx/sx
        val fy = lens.fy/sy
        k.put(0,0,fx,0.0,0.0,0.0,fy,0.0,0.0,0.0,1.0)
        imagePoints.fromList(visible.map { Point(it.ray.x*fx,it.ray.y*fy) })
        val iterations = if (relocalizing) 100 else 40
        val threshold = if (relocalizing) 3.5f else 2.4f
        if (!Calib3d.solvePnPRansac(objectPoints,imagePoints,k,distortion,rvec,tvec,
                false,iterations,threshold,.995,inliers,Calib3d.SOLVEPNP_EPNP)) return null
        if (inliers.rows() < maxOf(12,(visible.size*if (relocalizing) .35 else .55).toInt())) return null
        val indices = IntArray(inliers.rows())
        inliers.get(0,0,indices)
        val pixels = indices.map { visible[it].track.pixel }
        if (!sceneSpread(pixels,current.cols().toDouble(),current.rows().toDouble())) return null
        Calib3d.Rodrigues(rvec,rotation)
        val matrix = DoubleArray(9)
        val translation = DoubleArray(3)
        rotation.get(0,0,matrix)
        tvec.get(0,0,translation)
        if (!matrix.all { it.isFinite() } || !translation.all { it.isFinite() }) return null
        val worldFromOptical = AprilTagGeometry.quaternion(matrix).inverse()
        if (!worldFromOptical.distance(identity).isFinite()) return null
        val center = worldFromOptical.rotate(Vec3(-translation[0].toFloat(),-translation[1].toFloat(),-translation[2].toFloat()))
        val view = SceneView(center,worldFromOptical)
        if (indices.count { view.local(visible[it].track.world!!).z > .1f } < indices.size*.9) return null
        val pose = view.phonePose(degrees)
        val prior = lastPose
        if (!relocalizing && prior != null && ((pose.position-prior.position).length() > .26f ||
                    pose.orientation.distance(prior.orientation) > .60f)) return null
        if (relocalizing) {
            val accepted = indices.toHashSet()
            visible.forEachIndexed { index, item -> if (index !in accepted) item.track.world = null }
        }
        return pose
    }

    override fun close() {
        relocalizer?.close()
        listOf(raw,previous,current,mask,oldPoints,newPoints,reverse,forwardStatus,backwardStatus,error,
            reverseError,corners,objectPoints,imagePoints,k,distortion,rvec,tvec,rotation,inliers).forEach(Mat::release)
    }
}

private class SceneRelocalizer(private val seed: SceneSeed) : AutoCloseable {
    private val orb = sceneOrb()
    private val matcher = BFMatcher.create(Core.NORM_HAMMING,false)
    private val map = Mat(seed.landmarks.size,seed.descriptorSize,CvType.CV_8UC1).apply {
        put(0,0,seed.descriptors)
    }
    private val descriptors = Mat()
    private val keys = MatOfKeyPoint()
    private val noMask = Mat()

    fun matches(gray: Mat): List<Pair<Point,Vec3>> {
        orb.detectAndCompute(gray,noMask,keys,descriptors)
        if (descriptors.empty()) return emptyList()
        val neighbors = ArrayList<MatOfDMatch>()
        try {
            matcher.knnMatch(descriptors,map,neighbors,2)
            val bestMatches = neighbors.mapNotNull {
                val pair = it.toArray()
                if (pair.size == 2 && pair[0].distance < 55f && pair[0].distance < pair[1].distance*.76f)
                    pair[0] else null
            }.sortedBy { it.distance }.distinctBy { it.trainIdx }
            val pixels = keys.toArray()
            return bestMatches.map { pixels[it.queryIdx].pt to seed.landmarks[it.trainIdx] }
        } finally {
            neighbors.forEach(Mat::release)
        }
    }

    override fun close() {
        orb.clear()
        matcher.clear()
        listOf(map,descriptors,keys,noMask).forEach(Mat::release)
    }
}
