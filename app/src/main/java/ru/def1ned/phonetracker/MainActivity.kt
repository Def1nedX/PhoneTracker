package ru.def1ned.phonetracker

import android.Manifest.permission.CAMERA
import android.content.Intent
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.content.edit
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.ar.core.ArCoreApk
import java.util.Locale

private const val LAN = "android.permission.ACCESS_LOCAL_NETWORK"
private val mint = Color(0xff57edca)
private val panel = Color(0xff101923)

class MainActivity : ComponentActivity() {
    private lateinit var arCore: ArCoreProvider
    private lateinit var tag: AprilTagProvider
    private var tagStatus by mutableStateOf(TagStatus())
    private var tagConfig by mutableStateOf(TagConfig())
    private lateinit var imu: ImuOrientationProvider
    private val ui = Handler(Looper.getMainLooper())
    private var provider by mutableStateOf<TrackingProvider<*>?>(null)
    private var bootstrap: ArCoreSceneBootstrap? = null
    private var sceneSeed: SceneSeed? = null
    private var sceneFallback by mutableStateOf(false)
    private var sceneVideo by mutableStateOf(TagVideo.HD)
    private var foreground = false
    private var attemptedCamera = false
    private var permission by mutableStateOf<String?>(null)
    private var permanent by mutableStateOf(false)
    private var notice by mutableStateOf("Проверка ARCore…")
    private var connection by mutableStateOf("Отключено")
    private var streaming by mutableStateOf(false)
    private var host by mutableStateOf("")
    private var port by mutableStateOf("8765")
    private var data by mutableStateOf<PoseData?>(null)
    private var orientation by mutableStateOf<OrientationSample?>(null)
    private var rates by mutableStateOf(FrameRates(), referentialEqualityPolicy())
    private var mode by mutableStateOf<CameraMode?>(null)
    private var settings by mutableStateOf(false)
    private var automatic by mutableStateOf(true)
    private var modeNote by mutableStateOf("")
    private var autoRate = AutoRate()
    private var switching by mutableStateOf(false)
    private var allowStepDown = true
    private val socket = WebSocketClient { connection = it }
    private var trackingMode by mutableStateOf(TrackingMode.ARCORE_IMU)
    fun trackingSnapshot(): PoseData? = if (provider === tag) tag.latest else arCore.latest
    private val refresh = object : Runnable {
        override fun run() {
            when (provider) {
                arCore -> data = trackingSnapshot()
                tag -> {
                    data = tag.latest
                    tagStatus = tag.status
                    notice = when (data?.reason) {
                        "TAG_CALIBRATION" -> "Нужна калибровка YUV · откройте «Метка»"
                        "TAG_LOST" -> "Нужна метка для начала трекинга сцены"
                        "SCENE_LOST" -> "Ищу совпадения с картой комнаты…"
                        "TAG_UNRELIABLE" -> "Неоднозначная поза · подойдите ближе"
                        "BAD_CAMERA_TIME" -> "Некорректное время кадра Camera2"
                        "STALE_FRAME", "TIMEOUT" -> "Нет свежего кадра"
                        null -> "Ожидание кадра Camera2…"
                        else -> when {
                            data?.quality == "INERTIAL_ONLY" -> "Краткий прогноз по IMU"
                            tagStatus.sceneError -> "Карта сцены недоступна на этом устройстве"
                            tagStatus.detected && tagStatus.scenePoints < 14 -> "Сместите телефон вбок, удерживая метку в кадре"
                            else -> ""
                        }
                    }
                }
                imu -> orientation = imu.latest
                else -> return
            }
            ui.postDelayed(this, 33)
        }
    }

    private fun cameraFrame(rate: FrameRates, reason: String) {
        if (trackingMode == TrackingMode.SCENE) {
            notice = when {
                sceneFallback -> "ARCore · скоростная камера потеряла опору"
                reason.isNotBlank() -> reason
                else -> "ARCore · собираю опоры для скоростной камеры"
            }
            return
        }
        notice = reason
        val current = mode ?: return
        if (rates === rate) return
        rates = rate
        if (automatic && allowStepDown && !settings && rate.processed > 0) adaptRate(current, rate)
    }

    private val cameraRequest = registerForActivityResult(RequestPermission()) { granted ->
        if (trackingMode != TrackingMode.IMU) {
            if (granted) startTracking() else {
                notice = "Для трекинга нужна камера"
                denied(CAMERA)
            }
        }
    }
    private val lanRequest = registerForActivityResult(RequestPermission()) { granted ->
        if (granted) connect() else denied(LAN)
    }

    private fun denied(name: String) {
        permanent = !shouldShowRequestPermissionRationale(name)
        permission = name
    }

    private fun ask(name: String) {
        if (shouldShowRequestPermissionRationale(name)) denied(name) else launchRequest(name)
    }

    private fun launchRequest(name: String) {
        if (name == CAMERA) cameraRequest.launch(name) else lanRequest.launch(name)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        imu = ImuOrientationProvider(applicationContext)
        arCore = ArCoreProvider(this, socket::send, ::cameraFrame) { error ->
            stopTracking()
            notice = error
        }
        val prefs = getPreferences(MODE_PRIVATE)
        sceneVideo = TagVideo.entries.firstOrNull { it.name == prefs.getString("sceneVideo", null) } ?: TagVideo.HD
        tag = AprilTagProvider(applicationContext, socket::send) { error ->
            if (trackingMode == TrackingMode.SCENE && provider === tag) {
                sceneSeed = null
                sceneFallback = true
                stopTracking(after = ::startTracking)
            } else {
                stopTracking()
                notice = error
            }
        }
        tagConfig = TagConfig(prefs.getString("tagMm", null)?.toDoubleOrNull() ?: 160.0,
            prefs.getString("tagK", "").orEmpty(),
            TagVideo.entries.firstOrNull { it.name == prefs.getString("tagVideo", null) }
                ?: if (prefs.getString("tagK", "").isNullOrBlank()) TagVideo.FAST else TagVideo.YUV
        ).takeIf { it.valid } ?: TagConfig()
        val savedMode = prefs.getString("trackingMode", null)
        val saved = TrackingMode.entries.firstOrNull { it.name == savedMode }
        val upgradedScene = !prefs.getBoolean("sceneOptionShown", false)
        trackingMode = if (saved == TrackingMode.APRILTAG && upgradedScene) TrackingMode.SCENE else saved
            ?: if (prefs.getBoolean("hybrid", true)) TrackingMode.ARCORE_IMU else TrackingMode.ARCORE
        if (upgradedScene) prefs.edit().putBoolean("sceneOptionShown", true)
            .putString("trackingMode", trackingMode.name).apply()
        arCore.request = CameraMode(prefs.getInt("width", 1920), prefs.getInt("height", 1080), prefs.getInt("fps", 0))
        automatic = arCore.request.fps == 0
        host = prefs.getString("host", "").orEmpty()
        port = prefs.getString("port", "8765") ?: "8765"
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = mint, surface = panel)) {
                Dashboard()
                permission?.let { PermissionDialog(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        foreground = true
        if (streaming && !networkAllowed()) disconnect()
        startTracking()
    }

    private fun startTracking() {
        if (!foreground || provider != null || switching || isDestroyed) return
        if (trackingMode == TrackingMode.IMU) {
            try {
                if (imu.start()) {
                    provider = imu
                    notice = "Локальная диагностика ориентации"
                    ui.post(refresh)
                } else notice = "Датчик ориентации недоступен"
            } catch (e: SecurityException) {
                notice = "Нет доступа к датчику ориентации"
            }
            return
        }
        try {
            if (checkSelfPermission(CAMERA) != PERMISSION_GRANTED) {
                notice = "Требуется доступ к камере"
                if (!attemptedCamera) {
                    attemptedCamera = true
                    ask(CAMERA)
                }
                return
            }
            if (trackingMode == TrackingMode.APRILTAG || (trackingMode == TrackingMode.SCENE && sceneSeed != null)) {
                tag.config = if (trackingMode == TrackingMode.SCENE) TagConfig(video = sceneVideo) else tagConfig
                tag.sceneSeed = sceneSeed.takeIf { trackingMode == TrackingMode.SCENE }
                check(tag.start())
                provider = tag
                notice = "Открытие Camera2…"
                ui.post(refresh)
                return
            }
            val availability = ArCoreApk.getInstance().checkAvailability(this)
            if (availability.isTransient) {
                ui.removeCallbacks(recheck)
                ui.postDelayed(recheck, 300)
                return
            }
            if (!availability.isSupported) {
                notice = "ARCore недоступен: $availability"
                return
            }
            arCore.prediction = trackingMode == TrackingMode.ARCORE_IMU || trackingMode == TrackingMode.SCENE
            if (!arCore.start()) {
                notice = "Установите сервисы Google Play для AR"
                return
            }
            provider = arCore
            if (trackingMode == TrackingMode.SCENE && !sceneFallback) prepareScene()
            val request = arCore.request
            val actual = checkNotNull(arCore.current)
            mode = actual
            if (actual.size != request.size || (request.fps > 0 && request.fps != actual.fps) ||
                (request.fps == 0 && request.rank(arCore.catalog.modes).first() != actual)) {
                modeNote = "Режим недоступен → ${actual.label}. Проверьте калибровку."
                allowStepDown = request.fps == 0
            }
            autoRate = AutoRate()
            notice = "Ожидание кадра…"
            ui.post(refresh)
        } catch (e: Exception) {
            stopTracking()
            notice = "${trackingMode.label} · ${e.javaClass.simpleName}"
        }
    }

    private fun prepareScene() {
        lateinit var attempt: ArCoreSceneBootstrap
        attempt = ArCoreSceneBootstrap(
            ready = { seed -> ui.post {
                if (bootstrap === attempt && provider === arCore && foreground && !switching) {
                    sceneSeed = seed
                    stopTracking(discardAr = true, after = ::startTracking)
                }
            } },
            failed = { reason -> ui.post {
                if (bootstrap === attempt) {
                    clearBootstrap()
                    sceneFallback = true
                    notice = "ARCore · $reason"
                }
            } }
        )
        bootstrap = attempt
        arCore.observeFrames(attempt::accept)
    }

    private fun clearBootstrap() {
        arCore.observeFrames(null)
        bootstrap?.close()
        bootstrap = null
    }

    private fun adaptRate(current: CameraMode, rate: FrameRates) {
        autoRate.lowerIfUnstable(current, arCore.catalog.modes, rate)?.let {
            changeMode(it, true, adaptive = true)
        }
    }

    private fun changeMode(next: CameraMode, auto: Boolean, adaptive: Boolean = false) {
        if (switching) return
        settings = false
        automatic = auto
        autoRate = AutoRate()
        allowStepDown = true
        val request = if (auto && !adaptive) next.copy(fps = 0) else next
        arCore.request = request
        if (!adaptive) getPreferences(MODE_PRIVATE).edit()
            .putInt("width", request.width).putInt("height", request.height)
            .putInt("fps", request.fps).apply()
        if (mode == next) return
        switching = true
        stopTracking()
        mode = null
        notice = "Перезапуск камеры…"
        modeNote = (if (adaptive) "Авто: частота снижена. " else "") + "Новая сессия: повторите калибровку."
        arCore.discardSession {
            switching = false
            startTracking()
        }
    }

    private fun chooseTrackingMode(next: TrackingMode) {
        if (next == trackingMode || switching) return
        trackingMode = next
        sceneSeed = null
        sceneFallback = false
        getPreferences(MODE_PRIVATE).edit().putString("trackingMode", next.name).apply()
        if (provider === arCore && (next == TrackingMode.ARCORE || next == TrackingMode.ARCORE_IMU)) {
            arCore.prediction = next == TrackingMode.ARCORE_IMU
            data = null
            return
        }
        settings = false
        if (permission == CAMERA) permission = null
        stopTracking(discardAr = next == TrackingMode.APRILTAG || next == TrackingMode.SCENE, after = ::startTracking)
    }

    private fun changeTagSettings(next: TagConfig) {
        if (switching) return
        tagConfig = next
        getPreferences(MODE_PRIVATE).edit {
            putString("tagMm", next.sideMm.toString())
            putString("tagK", next.manual)
            putString("tagVideo", next.video.name)
        }
        stopTracking(after = ::startTracking)
    }

    private fun openProbe() {
        stopTracking(discardAr = true) {
            if (foreground && !isDestroyed) startActivity(Intent(this, CameraProbeActivity::class.java))
        }
    }

    private val recheck = Runnable { startTracking() }

    private fun stopTracking(discardAr: Boolean = false, after: () -> Unit = {}) {
        ui.removeCallbacks(recheck)
        ui.removeCallbacks(refresh)
        val previous = provider
        provider = null
        clearBootstrap()
        data = null
        orientation = null
        rates = FrameRates()
        tagStatus = TagStatus()
        // The next camera owner must wait for an in-flight open/close as well as a running session.
        if (previous === tag) {
            switching = true
            tag.release {
                switching = false
                if (!isDestroyed) after()
            }
            return
        }
        previous?.stop()
        if (discardAr && arCore.hasSession) {
            switching = true
            mode = null
            modeNote = ""
            arCore.discardSession {
                switching = false
                if (!isDestroyed) after()
            }
        } else after()
    }

    override fun onPause() {
        foreground = false
        sceneSeed = null
        sceneFallback = false
        stopTracking { if (foreground) startTracking() }
        super.onPause()
    }

    override fun onDestroy() {
        clearBootstrap()
        tag.close()
        arCore.close()
        imu.close()
        socket.close()
        super.onDestroy()
    }

    private fun networkAllowed() = Build.VERSION.SDK_INT < 37 || checkSelfPermission(LAN) == PERMISSION_GRANTED

    private fun connect() {
        if (!validAddress()) return
        if (!networkAllowed()) return ask(LAN)
        getPreferences(MODE_PRIVATE).edit().putString("host",host).putString("port",port).apply()
        streaming = true
        socket.connect(host, port.toInt())
    }

    private fun disconnect() {
        streaming = false
        socket.disconnect()
    }

    private fun validAddress(): Boolean {
        val ip = host.split('.').map { it.toIntOrNull() ?: return false }
        if (ip.size != 4 || ip.any { it !in 0..255 } || ip.joinToString(".") != host) return false
        return (port.toIntOrNull() ?: 0) in 1..65535 && (ip[0] == 10 ||
            ip[0] == 172 && ip[1] in 16..31 || ip[0] == 192 && ip[1] == 168)
    }

    @Composable private fun PermissionDialog(name: String) {
        AlertDialog(onDismissRequest = { permission = null },
            title = { Text(if (name == CAMERA) "Доступ к камере" else "Локальная сеть") },
            text = { Text(if (name == CAMERA) "Трекер использует заднюю камеру для определения движения. Видео не отправляется." else "Для передачи позы на ПК разрешите доступ к локальной сети.") },
            confirmButton = { TextButton(onClick = {
                permission = null
                if (permanent) startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                else launchRequest(name)
            }) { Text(if (permanent) "Настройки" else "Продолжить") } },
            dismissButton = { TextButton(onClick = { permission = null }) { Text("Отмена") } })
    }

    @Composable private fun Dashboard() {
        val imuOnly = trackingMode == TrackingMode.IMU
        val sceneMode = trackingMode == TrackingMode.SCENE
        val tagMode = trackingMode == TrackingMode.APRILTAG || (sceneMode && provider === tag)
        val pose = data
        val value = pose?.transform
        val imuSample = orientation
        var pickingMode by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxSize().background(Color(0xff080f16)).safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (imuOnly) "IMU" else if (sceneMode) "Сцена / ${pose?.poseHz ?: 0} Гц" else if (tagMode)
                    "AprilTag / ${pose?.poseHz ?: 0} Гц" else "VR / ${pose?.poseHz ?: 0} Гц",
                    color = mint, fontFamily = FontFamily.Monospace)
                Text(if (imuOnly) "Ориентация" else pose?.quality ?: if (tagMode) "Camera2" else "ARCore",
                    color = if (value != null || imuSample != null) mint else Color(0xffffcb77))
            }
            if (tagMode) {
                if (sceneMode) TagPanel(tagStatus,TagConfig(video = sceneVideo), { next ->
                    sceneVideo = next.video
                    getPreferences(MODE_PRIVATE).edit().putString("sceneVideo", next.video.name).apply()
                    stopTracking(after = ::startTracking)
                }, sceneMode = true)
                else TagPanel(tagStatus,tagConfig,::changeTagSettings)
            }
            mode?.takeUnless { imuOnly || tagMode || sceneMode }?.let { current ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Цель: ${current.label}" + if (automatic) " · Авто" else "", color = mint, fontSize = 13.sp)
                        Text("Камера ${rates.camera} · Обработка ${rates.processed} FPS", color = Color.White, fontSize = 12.sp)
                    }
                    TextButton(onClick = { settings = true }) { Text("Камера") }
                }
                if (modeNote.isNotEmpty()) Text(modeNote, Modifier.padding(horizontal = 14.dp), color = Color(0xffffcb77), fontSize = 12.sp)
                if (settings) CameraDialog(arCore.catalog.modes, current, automatic, arCore.catalog.diagnostics,
                    dismiss = { settings = false }, apply = { next, auto -> changeMode(next, auto) })
            }
            Box(Modifier.fillMaxWidth().weight(.48f)) {
                AndroidView(factory = { arCore.preview }, modifier = Modifier.fillMaxSize())
                if (tagMode) {
                    Box(Modifier.fillMaxSize().background(panel)) {
                        val rotation = display?.rotation ?: 0
                        if (tagStatus.liveVideo) TagLiveVideo(rotation,tag::preview)
                        else TagPreview(tagStatus,rotation)
                    }
                }
                if (imuOnly) {
                    Box(Modifier.fillMaxSize().background(panel), contentAlignment = Alignment.Center) {
                        if (imuSample != null) ARSceneRenderer(
                            Transform(Vec3(0f, 0f, 0f), imuSample.orientation),
                            Modifier.size(190.dp)
                        )
                    }
                }
                if (value != null) ARSceneRenderer(value, Modifier.align(Alignment.TopEnd).padding(8.dp)
                    .size(142.dp).background(panel.copy(alpha=.86f), MaterialTheme.shapes.medium))
                if (notice.isNotBlank()) Text(notice, Modifier.align(Alignment.BottomStart).background(panel).padding(8.dp),color = Color.White)
            }
            Column(Modifier.weight(.52f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.weight(1f)) {
                        OutlinedButton(onClick = { pickingMode = true }, enabled = !switching) {
                            Text(trackingMode.label)
                        }
                        DropdownMenu(expanded = pickingMode, onDismissRequest = { pickingMode = false }) {
                            TrackingMode.entries.forEach { option ->
                                DropdownMenuItem(text = { Text(option.label) }, onClick = {
                                    pickingMode = false
                                    chooseTrackingMode(option)
                                })
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = ::openProbe,
                        enabled = !switching
                    ) { Text("Тест Camera2") }
                }
                if (imuOnly) Text("Ориентация только на телефоне. Для передачи поз выберите ARCore или AprilTag.", fontSize = 12.sp)
                if (sceneMode && sceneFallback && provider === arCore) {
                    OutlinedButton(onClick = {
                        sceneFallback = false
                        prepareScene()
                    }) { Text("Повторить переход на 60 FPS") }
                }
                if (tagMode) {
                    val source = if (sceneMode || tagConfig.manual.isBlank()) "Camera2" else "вручную"
                    val lens = tagStatus.lens?.let {
                        String.format(Locale.US,"K (%s) %.1f %.1f %.1f %.1f",source,it.fx,it.fy,it.cx,it.cy)
                    } ?: "Нет калибровки для этого кадра"
                    val rms = tagStatus.rms?.let { String.format(Locale.US,"%.2f px",it) } ?: "—"
                    val visibility = if (sceneMode) "Трекинг окружения" else if (tagStatus.detected) "ID 0 виден" else "Нет ID 0"
                    Text("$lens\n$visibility · RMS $rms · Точки сцены ${tagStatus.scenePoints}" +
                        "\nГиро ${pose?.gyroHz ?: 0} · Акс ${pose?.accelHz ?: 0} Гц · Эпоха ${pose?.epoch ?: "—"}",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (pose != null) {
                    val age = if (pose.visualNs > 0) "${(android.os.SystemClock.elapsedRealtimeNanos() - pose.visualNs) / 1_000_000} мс" else "—"
                    Text("Гиро ${pose.gyroHz} · Акс ${pose.accelHz} · Кадры ${pose.cameraHz} Гц\nОпора $age · Δ ${(pose.correctionM * 1000).toInt()} мм · ${pose.reason}\nЭпоха ${pose.epoch}", fontSize = 12.sp)
                }
                val p = value?.position
                val q = imuSample?.orientation ?: value?.orientation
                val a = q?.angles()
                fun line(label: String, vararg numbers: Float?) = label + numbers.joinToString("  ") {
                    if (it == null) "—" else String.format(Locale.US,"%+.3f",it)
                }
                Text(buildList {
                    if (!imuOnly) add(line("XYZ м   ",p?.x,p?.y,p?.z))
                    add(line("P/Y/R ° ",a?.x,a?.y,a?.z))
                    add(line("Q xyzw  ",q?.x,q?.y,q?.z,q?.w))
                    add("t ns    ${imuSample?.timestampNs ?: pose?.timestampNs ?: "—"}")
                }.joinToString("\n"),
                    Modifier.fillMaxWidth().background(panel,MaterialTheme.shapes.medium).padding(10.dp),
                    color=Color.White,fontFamily=FontFamily.Monospace,fontSize=13.sp,lineHeight=22.sp)
                if (imuOnly) {
                    OutlinedButton(onClick = { imu.resetOrigin(); orientation = null }, enabled = imuSample != null) {
                        Text("Сбросить ориентацию")
                    }
                } else if (pose == null) {
                    OutlinedButton(onClick = { attemptedCamera = false; startTracking() },
                        enabled = provider == null && !switching) { Text("Повторить запуск ${trackingMode.label}") }
                } else {
                    OutlinedButton(onClick = { provider?.resetOrigin(); modeNote = "" },
                        enabled = pose.state == Tracking.TRACKING || notice.startsWith("Якорь")) {
                        Text("Сбросить начало и ориентацию")
                    }
                }
                Text("ПК  /  $connection",color=mint)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(host,{ host = it.trim().take(15) },Modifier.weight(2f),enabled=!streaming,
                        label={ Text("IPv4 в локальной сети") },singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Ascii))
                    OutlinedTextField(port,{ port = it.take(5) },Modifier.weight(1f),enabled=!streaming,
                        label={ Text("Порт") },singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
                }
                Button(onClick = { if(streaming) disconnect() else connect() },modifier=Modifier.fillMaxWidth(),enabled=streaming || validAddress()) {
                    Text(if(streaming) "Отключить" else "Подключить ПК")
                }
            }
        }
    }
}
