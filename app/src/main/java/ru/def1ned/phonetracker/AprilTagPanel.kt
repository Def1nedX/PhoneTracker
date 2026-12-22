package ru.def1ned.phonetracker

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import androidx.core.graphics.createBitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale

/** Thumbnail only. The detector always sees the full Y plane. */
internal fun tagPreview(y: ByteArray, w: Int, h: Int, p: DoubleArray?, accepted: Boolean): Bitmap {
    val step = maxOf(1,(maxOf(w,h)+639)/640)
    val width = w/step
    val height = h/step
    val colors = IntArray(width*height) { index ->
        val v = y[index/width*step*w + index%width*step].toInt() and 255
        0xff000000.toInt() or (v*0x010101)
    }
    val image = createBitmap(width,height)
    image.setPixels(colors,0,width,0,0,width,height)
    if (p != null) {
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (accepted) 0xff57edca.toInt() else 0xffffb44c.toInt()
            strokeWidth = 2f
        }
        fun point(i: Int) = p[i%8].toFloat()/step
        for (i in 0..6 step 2) canvas.drawLine(point(i),point(i+1),point(i+2),point(i+3),paint)
        canvas.drawCircle(point(6),point(7),4f,paint)
    }
    return image
}

@Composable
internal fun TagLiveVideo(rotation: Int, onSurface: (TagPreviewTarget?) -> Unit) {
    AndroidView(
        factory = { context -> TagVideoView(context, onSurface) },
        update = { it.updateRotation(rotation) },
        onRelease = { it.dispose() },
        modifier = Modifier.fillMaxSize()
    )
}

private class TagVideoView(
    context: android.content.Context,
    private val onSurface: (TagPreviewTarget?) -> Unit
) : TextureView(context), TextureView.SurfaceTextureListener {
    private var screenRotation = 0
    private var output: Surface? = null

    init {
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        output = Surface(texture)
        publish(width,height)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = publish(width,height)
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        dispose()
        return true
    }

    fun updateRotation(rotation: Int) {
        if (screenRotation == rotation) return
        screenRotation = rotation
        publish(width,height)
    }

    fun dispose() {
        onSurface(null)
        output?.release()
        output = null
    }

    private fun publish(width: Int, height: Int) {
        if (width > 0 && height > 0) output?.let { onSurface(TagPreviewTarget(it,width,height,screenRotation)) }
    }
}

@Composable
internal fun TagPreview(status: TagStatus, displayRotation: Int) {
    val image = status.preview ?: return
    val rotated = remember(image,displayRotation) {
        val angle = (status.rotation - displayRotation*90 + 360)%360
        val matrix = Matrix().apply { setRotate(angle.toFloat()) }
        Bitmap.createBitmap(image,0,0,image.width,image.height,matrix,false).asImageBitmap()
    }
    Image(rotated,"Задняя камера · AprilTag",Modifier.fillMaxSize())
}

@Composable
internal fun TagPanel(status: TagStatus, settings: TagConfig, apply: (TagConfig) -> Unit, sceneMode: Boolean = false) {
    var edit by remember { mutableStateOf(false) }
    var showTiming by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            if (!sceneMode) Text("Эксперимент · 36h11 #0 · ${settings.sideMm} мм",fontSize = 13.sp,
                color = MaterialTheme.colorScheme.primary)
            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
            Text(status.mode, fontSize = 12.sp, color = secondary)
            val ms = status.processingMs?.let { String.format(Locale.US,"%.1f",it) } ?: "—"
            Text("Камера ${status.cameraHz} FPS · Детектор ${status.detectorHz} FPS · $ms мс",
                fontSize = 12.sp, color = secondary)
            if (status.liveVideo) Text("Видео ${status.videoHz} FPS", fontSize = 12.sp, color = secondary)
            if (status.timing.isNotBlank()) {
                if (showTiming) Text(status.timing, fontSize = 11.sp, color = secondary)
                TextButton(onClick = { showTiming = !showTiming }) {
                    Text(if (showTiming) "Скрыть задержку" else "Задержка", fontSize = 12.sp)
                }
            }
        }
        TextButton(onClick = { edit = true }) { Text(if (sceneMode) "Камера" else "Метка") }
    }
    if (!edit) return
    var mm by remember { mutableStateOf(settings.sideMm.toString()) }
    var params by remember { mutableStateOf(settings.manual) }
    var video by remember { mutableStateOf(settings.video) }
    val next = TagConfig(mm.replace(',','.').toDoubleOrNull() ?: Double.NaN,params.trim(),video)
    AlertDialog(onDismissRequest = { edit = false }, title = { Text(if (sceneMode) "Камера сцены" else "AprilTag 36h11 · ID 0") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!sceneMode) {
                    Text("Измерьте сторону по внешним краям чёрной рамки. Белое поле оставьте вокруг метки.")
                    OutlinedTextField(mm,{ mm = it.take(10) },label = { Text("Сторона, мм") },
                        singleLine = true,keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        isError = next.sideMm !in 10.0..2000.0)
                }
                Text(status.mode)
                for (choice in TagVideo.entries) {
                    FilterChip(selected = video == choice, onClick = { video = choice },
                        label = { Text(choice.label) })
                }
                if (!sceneMode) {
                    Text("Пустое поле берёт калибровку Camera2. Для ручной введите параметры кадра выбранного режима до поворота, в пикселях. Разделитель — пробел, дробная часть через точку.")
                    OutlinedTextField(params,{ params = it.take(250) },label = { Text("W H fx fy cx cy") },
                        supportingText = { Text("Дополнительно k1 k2 k3 p1 p2") },
                        isError = next.manual.isNotBlank() && next.lens == null)
                    if (params.isNotEmpty()) TextButton(onClick = { params = "" }) { Text("Использовать Camera2") }
                }
                Text("Изменения перезапустят камеру и сбросят начало координат.",fontSize = 12.sp)
            }
        },
        confirmButton = { TextButton(enabled = next.valid,onClick = {
            edit = false
            if (next != settings) apply(next)
        }) { Text("Применить") } },
        dismissButton = { TextButton(onClick = { edit = false }) { Text("Отмена") } })
}
