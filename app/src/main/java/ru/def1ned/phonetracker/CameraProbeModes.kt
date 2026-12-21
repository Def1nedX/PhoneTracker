package ru.def1ned.phonetracker

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.util.Range
import android.util.Size
import kotlin.math.abs

internal data class CameraProbeMode(
    val id: String,
    val size: Size,
    val fps: Range<Int>,
    val highSpeed: Boolean
) {
    val label get() = "$id · ${size.width}×${size.height} · " +
        (if (fps.lower == fps.upper) "${fps.upper} FPS" else "${fps.lower}–${fps.upper} FPS") +
        if (highSpeed) " · OES → GPU → CPU" else " · YUV → CPU"
}

internal fun cameraProbeModes(manager: CameraManager): List<CameraProbeMode> = buildList {
    val preferred = listOf(Size(640, 480), Size(1280, 720), Size(720, 480), Size(1920, 1080))
    for (id in manager.cameraIdList) {
        val camera = manager.getCameraCharacteristics(id)
        if (camera[CameraCharacteristics.LENS_FACING] != CameraCharacteristics.LENS_FACING_BACK) continue
        val map = camera[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: continue
        val capabilities = camera[CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES]
        if (capabilities?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO) == true) {
            for (size in map.highSpeedVideoSizes.sortedBy { it.width * it.height }) {
                for (range in map.getHighSpeedVideoFpsRangesFor(size).filter { it.upper in listOf(60, 120) }
                    .sortedByDescending { it.lower }) {
                    add(CameraProbeMode(id, size, range, true))
                }
            }
        }
        val ranges = camera[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
        val yuv = map.getOutputSizes(ImageFormat.YUV_420_888).orEmpty().toSet()
        val canSetFps = CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE in camera.availableCaptureRequestKeys
        if (!canSetFps || yuv.isEmpty()) continue
        val sizes = preferred.filter { it in yuv }.ifEmpty {
            listOf(yuv.minBy { abs(it.width.toLong() * it.height - 640L * 480) })
        }
        for (size in sizes) {
            val minNs = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            for (fps in listOf(60, 30)) {
                if (minNs > 1_000_000_000.0 / fps * 1.01) continue
                val range = ranges.filter { it.upper == fps }.maxByOrNull { it.lower } ?: continue
                add(CameraProbeMode(id, size, range, false))
            }
        }
    }
}
