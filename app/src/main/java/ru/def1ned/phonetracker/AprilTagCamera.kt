package ru.def1ned.phonetracker

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest as Request
import android.hardware.camera2.CaptureResult as Result
import android.util.Range
import android.util.Size
import android.view.Surface

/** One unrotated camera stream, independent of ARCore's catalog. */
internal class AprilTagCamera private constructor(
    val id: String, val size: Size, private val info: C, private val fps: Range<Int>?, val highSpeed: Boolean
) {
    val rotation = checkNotNull(info[C.SENSOR_ORIENTATION])
    val realtime = info[C.SENSOR_INFO_TIMESTAMP_SOURCE] == C.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
    val opticalCenterFromGyro: Vec3? = info[C.LENS_POSE_TRANSLATION]?.takeIf {
        info[C.LENS_POSE_REFERENCE] == C.LENS_POSE_REFERENCE_GYROSCOPE &&
            it.size == 3 && it.all { v -> v.isFinite() && kotlin.math.abs(v) < .20f }
    }?.let { Vec3(it[0],it[1],it[2]) }
    val label = "ID $id · ${size.width}×${size.height} · ${if (highSpeed) "скоростной" else "YUV"} · AE " +
        (fps?.let { "${it.lower}–${it.upper}" } ?: "авто")
    private val keys = info.availableCaptureRequestKeys
    private val pre = info[C.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE]
    private val active = info[C.SENSOR_INFO_ACTIVE_ARRAY_SIZE]
    private var firstPhysical: String? = null
    private var firstCrop: Rect? = null

    fun request(device: CameraDevice, surface: Surface): Request =
        device.createCaptureRequest(if (highSpeed) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(surface)
            fun <T> optional(key: Request.Key<T>, value: T) {
                if (key in keys) set(key, value)
            }
            fps?.let { optional(Request.CONTROL_AE_TARGET_FPS_RANGE, it) }
            optional(Request.SCALER_ROTATE_AND_CROP, Request.SCALER_ROTATE_AND_CROP_NONE)
            optional(Request.CONTROL_VIDEO_STABILIZATION_MODE, Request.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            optional(Request.LENS_OPTICAL_STABILIZATION_MODE, Request.LENS_OPTICAL_STABILIZATION_MODE_OFF)
            if (info[C.CONTROL_ZOOM_RATIO_RANGE]?.contains(1f) == true)
                optional(Request.CONTROL_ZOOM_RATIO, 1f)
            if (info[C.DISTORTION_CORRECTION_AVAILABLE_MODES]?.contains(Request.DISTORTION_CORRECTION_MODE_OFF) == true)
                optional(Request.DISTORTION_CORRECTION_MODE, Request.DISTORTION_CORRECTION_MODE_OFF)
        }.build()

    fun calibration(result: Result, manual: TagLens?): TagLens? {
        val physical = result[Result.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID] ?: id
        if (firstPhysical == null) firstPhysical = physical
        if (physical != firstPhysical || (result[Result.CONTROL_ZOOM_RATIO] ?: 1f) != 1f ||
            (result[Result.SCALER_ROTATE_AND_CROP] ?: 0) != Result.SCALER_ROTATE_AND_CROP_NONE ||
            (result[Result.CONTROL_VIDEO_STABILIZATION_MODE] ?: 0) != Result.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            return null
        val crop = result[Result.SCALER_CROP_REGION] ?: return null
        if (firstCrop == null) firstCrop = Rect(crop)
        // Manual K is already measured in output pixels. Do not apply a second crop/resize.
        if (manual != null) return manual.takeIf {
            it.width == size.width && it.height == size.height && crop == firstCrop && it.valid()
        }
        val array = pre ?: return null
        val off = (result[Result.DISTORTION_CORRECTION_MODE] ?: 0) == Result.DISTORTION_CORRECTION_MODE_OFF
        // Unknown post-correction warp: require calibration on the actual Y stream.
        if (!off && (active != array || info[C.LENS_DISTORTION]?.any { it != 0f } == true)) return null
        val distortion = if (off) result[Result.LENS_DISTORTION] ?: info[C.LENS_DISTORTION] else null
        val lens = TagLens.cameraIntrinsics(array.width(), array.height(),
            result[Result.LENS_INTRINSIC_CALIBRATION], info[C.LENS_INTRINSIC_CALIBRATION],
            distortion?.map { it.toDouble() }.orEmpty()) ?: return null
        return lens.forStream(crop.left, crop.top, crop.width(), crop.height(), size.width, size.height)
    }

    companion object {
        fun select(manager: CameraManager, settings: TagConfig): AprilTagCamera {
            val video = settings.video
            fun distance(size: Size): Long {
                val dx = size.width.toLong() - (settings.lens?.width ?: video.width)
                val dy = size.height.toLong() - (settings.lens?.height ?: video.height)
                return dx*dx + dy*dy
            }
            for (id in manager.cameraIdList) {
                val c = manager.getCameraCharacteristics(id)
                if (c[C.LENS_FACING] != C.LENS_FACING_BACK) continue
                val map = c[C.SCALER_STREAM_CONFIGURATION_MAP] ?: continue
                val supportsHighSpeed = c[C.REQUEST_AVAILABLE_CAPABILITIES]
                    ?.contains(C.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true
                if (video.highSpeed && supportsHighSpeed) {
                    for (size in map.highSpeedVideoSizes.filter { it.width % 4 == 0 && it.width <= 1920 && it.height <= 1080 }
                        .sortedBy(::distance)) {
                        val fps = map.getHighSpeedVideoFpsRangesFor(size)
                            .filter { it.upper == 60 || it.upper == 120 }
                            .minWithOrNull(compareBy<Range<Int>> { it.upper }.thenByDescending { it.lower })
                        if (fps != null) return AprilTagCamera(id,size,c,fps,true)
                    }
                }
                val format = ImageFormat.YUV_420_888
                val size = map.getOutputSizes(format).orEmpty().minByOrNull(::distance) ?: continue
                val minNs = map.getOutputMinFrameDuration(format,size)
                val fps = c[C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
                    .filter { Request.CONTROL_AE_TARGET_FPS_RANGE in c.availableCaptureRequestKeys &&
                        it.upper <= 60 && it.upper*minNs <= 1_010_000_000L }
                    .maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })
                return AprilTagCamera(id,size,c,fps,false)
            }
            error("Нет задней камеры с YUV_420_888")
        }
    }
}
