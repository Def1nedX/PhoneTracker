package ru.def1ned.phonetracker

import android.Manifest.permission.CAMERA
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class CameraProbeActivity : ComponentActivity() {
    private var running by mutableStateOf(false)
    private var report by mutableStateOf("")
    private var probe: CameraProbe? = null
    private var leaveWhenClosed = false
    private var foreground = false
    private var pendingMode: CameraProbeMode? = null
    private var duration = 15
    private val cameraPermission = registerForActivityResult(RequestPermission()) { granted ->
        val mode = pendingMode
        pendingMode = null
        if (granted && mode != null) {
            if (foreground) start(mode) else pendingMode = mode
        } else if (!granted) report = "Для замера нужен доступ к камере"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val modes = runCatching { cameraProbeModes(checkNotNull(getSystemService(CameraManager::class.java))) }
            .getOrElse { report = "Не удалось получить список Camera2 · ${it.message.orEmpty()}"; emptyList() }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { Screen(modes) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        pendingMode?.takeIf { checkSelfPermission(CAMERA) == PackageManager.PERMISSION_GRANTED }?.let {
            pendingMode = null
            start(it)
        }
    }

    override fun onPause() {
        foreground = false
        probe?.stop()
        super.onPause()
    }

    private fun start(mode: CameraProbeMode) {
        if (!foreground || probe != null) return
        if (checkSelfPermission(CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingMode = mode
            cameraPermission.launch(CAMERA)
            return
        }
        running = true
        report = "Открытие камеры…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        probe = CameraProbe(applicationContext, mode, duration, { report = it }) {
            probe = null
            running = false
            report = it
            if (!isDestroyed) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (leaveWhenClosed) finish()
            }
        }.also { it.start() }
    }

    private fun goBack() {
        val active = probe
        if (active == null) finish() else {
            leaveWhenClosed = true
            active.stop()
        }
    }

    @Composable
    private fun Screen(modes: List<CameraProbeMode>) {
        var selected by remember { mutableStateOf(modes.firstOrNull { it.highSpeed && it.fps.lower == 120 } ?: modes.firstOrNull()) }
        var expanded by remember { mutableStateOf(false) }
        var longRun by remember { mutableStateOf(false) }
        BackHandler { goBack() }
        Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            TextButton(onClick = ::goBack) { Text("← К трекеру") }
            Text("Тест Camera2", style = MaterialTheme.typography.headlineSmall)
            Text("Выбери режим и направь камеру на освещённую сцену. Во время замера трекинг приостановлен.")
            if (modes.isEmpty()) Text("Подходящие режимы задней камеры не найдены.")
            else {
                Box {
                    OutlinedButton(onClick = { expanded = true }, enabled = !running) {
                        Text(selected?.label.orEmpty())
                    }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = 360.dp)) {
                        modes.forEach { mode ->
                            DropdownMenuItem(text = { Text(mode.label) }, onClick = {
                                selected = mode
                                expanded = false
                            })
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !longRun, onClick = { longRun = false }, enabled = !running, label = { Text("15 секунд") })
                    FilterChip(selected = longRun, onClick = { longRun = true }, enabled = !running, label = { Text("10 минут") })
                }
                Button(onClick = {
                    if (running) probe?.stop() else selected?.let {
                        duration = if (longRun) 600 else 15
                        start(it)
                    }
                }) { Text(if (running) "Остановить" else "Начать замер") }
            }
            if (report.isNotEmpty()) {
                SelectionContainer { Text(report, style = MaterialTheme.typography.bodyMedium) }
                if (!running) TextButton(onClick = {
                    getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Camera2", report))
                }) { Text("Скопировать отчёт") }
            }
        }
    }
}
