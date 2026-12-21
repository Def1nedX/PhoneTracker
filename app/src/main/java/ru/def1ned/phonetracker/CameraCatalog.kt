package ru.def1ned.phonetracker

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Session

fun CameraConfig.mode() = CameraMode(textureSize.width, textureSize.height, fpsRange.upper)

class CameraCatalog(session: Session, manager: CameraManager) {
    private val configs = session.getSupportedCameraConfigs(
        CameraConfigFilter(session).setFacingDirection(CameraConfig.FacingDirection.BACK)
    ).groupBy { it.mode() }
    val modes = configs.keys.toList()
    fun config(mode: CameraMode) = configs.getValue(mode).maxBy { it.fpsRange.lower }

    // Camera2 high-speed sessions are not AR sessions. Never cross-product AE ranges and sizes.
    val diagnostics = configs.values.flatten().groupBy { it.cameraId }.map { (id, cameras) ->
        runCatching {
            val info = manager.getCameraCharacteristics(id)
            val map = checkNotNull(info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
            val ar = cameras.map { it.mode() }.toSet()
            val entries = map.highSpeedVideoSizes.flatMap { size ->
                map.getHighSpeedVideoFpsRangesFor(size).map { range ->
                    CameraMode(size.width, size.height, range.upper)
                }
            }.distinct().joinToString("\n") {
                "${it.label} · " + if (it in ar) "есть в ARCore" else "без ARCore"
            }
            "ID $id: " + entries.ifEmpty { "нет скоростных режимов" }
        }.getOrElse { "ID $id: нет сведений Camera2" }
    }.joinToString("\n")
}
