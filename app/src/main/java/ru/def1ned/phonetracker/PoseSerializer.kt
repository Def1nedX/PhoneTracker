package ru.def1ned.phonetracker

import org.json.JSONObject

internal object PoseSerializer {
    fun encode(pose: PoseData, sequence: Long, sendNs: Long, sendHz: Int?): String = with(pose) {
        val frame = JSONObject()
            .put("timestamp_ns", timestampNs.toString())
            .put("tracking_state", state.name)
            .put("seq", sequence)
            .put("epoch", epoch)
            .put("send_ns", sendNs.toString())
            .put("position", JSONObject.NULL)
            .put("orientation", JSONObject.NULL)
        transform?.let { t ->
            with(t.position) {
                frame.put("position", JSONObject().put("x", x).put("y", y).put("z", z))
            }
            with(t.orientation) {
                frame.put("orientation", JSONObject().put("x", x).put("y", y).put("z", z).put("w", w))
            }
            if (predicted) frame.put("predicted", true).put("ar_timestamp_ns", arTimestampNs.toString())
            if (sourceNs > 0) frame.put("source_ns", sourceNs.toString())
            if (visualNs > 0) frame.put("visual_ns", visualNs.toString())
            if (correctionM.isFinite() && correctionM >= 0) frame.put("correction_m", correctionM)
        }
        if (quality.isNotBlank()) frame.put("quality", quality.take(64))
        if (reason.isNotBlank()) frame.put("reason", reason.take(256))
        if (gyroHz > 0) frame.put("gyro_hz", gyroHz)
        if (accelHz > 0) frame.put("accel_hz", accelHz)
        if (cameraHz > 0) frame.put("camera_hz", cameraHz)
        if (poseHz > 0) frame.put("pose_hz", poseHz)
        if (sendHz != null) frame.put("send_hz", sendHz)
        frame.toString()
    }
}
