package ru.def1ned.phonetracker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PoseSerializerTest {
    private val visual = 9_007_199_254_740_993L

    @Test fun pausePreservesTimestampAndOmitsCoordinates() {
        val pose = PoseData(visual, Tracking.PAUSED, null, epoch = 5, reason = "CAMERA_PAUSED")
        val json = JSONObject(PoseSerializer.encode(pose, 2, visual + 9, null))
        assertEquals(visual.toString(), json.get("timestamp_ns"))
        assertEquals((visual + 9).toString(), json.get("send_ns"))
        assertEquals("PAUSED", json.getString("tracking_state"))
        assertEquals(2, json.getInt("seq"))
        assertEquals(5, json.getInt("epoch"))
        assertSame(JSONObject.NULL, json.get("position"))
        assertSame(JSONObject.NULL, json.get("orientation"))
        assertFalse(json.has("predicted"))
    }

    @Test fun predictionPreservesBothClockDomains() {
        val pose = PoseData(visual + 5, Tracking.TRACKING, Transform(Vec3(1f, 0f, 0f), Quaternion(0f, 0f, 0f, 1f)),
            arTimestampNs = visual, sourceNs = visual + 15, visualNs = visual + 10)
        val json = JSONObject(PoseSerializer.encode(pose, 3, visual + 20, 200))
        assertTrue(json.getBoolean("predicted"))
        assertEquals((visual + 5).toString(), json.get("timestamp_ns"))
        assertEquals(visual.toString(), json.get("ar_timestamp_ns"))
        assertEquals((visual + 15).toString(), json.get("source_ns"))
        assertEquals((visual + 10).toString(), json.get("visual_ns"))
        assertEquals(200, json.getInt("send_hz"))
        assertEquals(1.0, json.getJSONObject("position").getDouble("x"), 0.0)
    }
}
