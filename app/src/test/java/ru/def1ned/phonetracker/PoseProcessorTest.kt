package ru.def1ned.phonetracker

import org.junit.Assert.*
import org.junit.Test

class PoseProcessorTest {
    private val processor = PoseProcessor()
    private val s = 0.70710677f
    private val yaw = Quaternion(0f,s,0f,s)
    private val origin = Transform(Vec3(1f,2f,3f),yaw)

    @Test fun resetAndLocalTranslation() {
        val zero = processor.relative(origin,origin)
        assertEquals(Vec3(0f,0f,0f),zero.position)
        assertEquals(1f,zero.orientation.w,1e-6f)
        val moved = processor.relative(origin.copy(position=Vec3(1f,2f,2f)),origin)
        assertEquals(1f,moved.position.x,1e-6f)
        assertEquals(0f,moved.position.z,1e-6f)
    }

    @Test fun anglesAndOrder() {
        assertEquals(90f,yaw.angles().y,.001f)
        assertEquals(90f,Quaternion(0f,0f,s,s).angles().z,.001f)
        val combined = Quaternion(.5f,.5f,-.5f,.5f)
        val local = processor.relative(origin.copy(orientation=combined),origin)
        assertEquals(90f,local.orientation.angles().x,.05f)
        assertEquals(0f,local.orientation.y,1e-6f)
    }
}
