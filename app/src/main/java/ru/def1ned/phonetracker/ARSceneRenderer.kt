package ru.def1ned.phonetracker

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import kotlin.math.sqrt

/** External orthographic view: project a solid phone, not a camera-relative billboard. */
@Composable
fun ARSceneRenderer(transform: Transform, modifier: Modifier) {
    Canvas(modifier) {
        val p = transform.position
        val scale = size.minDimension / (.23f + 2.2f * sqrt(p.x*p.x+p.y*p.y+p.z*p.z))
        fun project(v: Vec3) = center + Offset(.866f*v.x-.5f*v.z, .171f*v.x-.94f*v.y+.296f*v.z)*scale
        fun world(x: Float, y: Float, z: Float): Vec3 {
            val v = transform.orientation.rotate(Vec3(x,y,z))
            return Vec3(p.x+v.x, p.y+v.y, p.z+v.z)
        }
        drawLine(Color(0xffff697d),center,project(Vec3(.1f,0f,0f)),3f)
        drawLine(Color(0xff57edab),center,project(Vec3(0f,.1f,0f)),3f)
        drawLine(Color(0xff659fff),center,project(Vec3(0f,0f,.1f)),3f)
        val corners = List(8) { i -> world(if(i and 1 == 0) -.037f else .037f,
            if(i and 2 == 0) -.077f else .077f, if(i and 4 == 0) -.005f else .005f) }
        fun polygon(points: List<Vec3>, color: Color) {
            val path = Path()
            points.map(::project).forEachIndexed { i, v -> if(i==0) path.moveTo(v.x,v.y) else path.lineTo(v.x,v.y) }
            path.close()
            drawPath(path,color)
        }
        val faces = listOf(listOf(0,1,3,2),listOf(4,5,7,6),listOf(0,4,6,2),listOf(1,5,7,3),listOf(0,1,5,4),listOf(2,3,7,6))
        val colors = listOf(0xff506175,0xff112330,0xffa9bdcd,0xff8799aa,0xff627389,0xffd4e7ff)
        faces.indices.sortedBy { i -> faces[i].sumOf { j -> corners[j].run { .47*x+.342*y+.814*z } } }.forEach { i ->
            polygon(faces[i].map(corners::get),Color(colors[i]))
            if(i==1) {
                polygon(listOf(world(-.034f,-.07f,.005f),world(.034f,-.07f,.005f),world(.034f,.07f,.005f),world(-.034f,.07f,.005f)),Color(0xff148aa4))
                drawLine(Color.White,project(world(-.009f,.073f,.005f)),project(world(.009f,.073f,.005f)),scale*.002f)
            }
            if(i==0) drawCircle(Color.Black,.007f*scale,project(world(.023f,.06f,-.005f)))
        }
    }
}
