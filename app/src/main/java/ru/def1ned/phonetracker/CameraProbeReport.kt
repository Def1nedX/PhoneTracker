package ru.def1ned.phonetracker

import android.os.PowerManager
import java.util.Locale

internal class CameraProbeReport(private val mode: CameraProbeMode, private val realtime: Boolean) {
    val capture = CameraProbeCadence()
    val output = CameraProbeCadence()
    val processing = CameraProbeHistogram()
    val arrival = CameraProbeHistogram()
    val ready = CameraProbeHistogram()
    val gyroDelta = CameraProbeHistogram()
    val accelDelta = CameraProbeHistogram()
    var startedNs = 0L
    var startedCpuMs = 0L
    var firstThermal = PowerManager.THERMAL_STATUS_NONE
    var peakThermal = PowerManager.THERMAL_STATUS_NONE
    var renderer = ""
    var requestRanges = ""
    private var lastWindowNs = 0L
    private var lastCount = 0L
    private var windowFps = 0.0
    private var minWindowFps = Double.POSITIVE_INFINITY

    fun snapshot(now: Long, cpuMs: Long, thermal: Int): String {
        val seconds = ((now - startedNs) / 1e9).coerceAtLeast(.001)
        if (lastWindowNs == 0L) lastWindowNs = startedNs
        val window = (now - lastWindowNs) / 1e9
        if (window >= 4.99) {
            windowFps = (output.count - lastCount) / window
            minWindowFps = minOf(minWindowFps, windowFps)
            lastCount = output.count
            lastWindowNs = now
        }
        peakThermal = maxOf(peakThermal, thermal)
        return buildString {
            appendLine(mode.label)
            if (requestRanges.isNotEmpty()) appendLine("Диапазон FPS в запросах сессии · $requestRanges")
            appendLine("Замер %.1f с · CPU процесса %.0f%% одного ядра".format(
                Locale.US, seconds, (cpuMs - startedCpuMs) / (seconds * 10)))
            appendLine("Температурный статус Android ${heat(firstThermal)} → ${heat(thermal)} · пик ${heat(peakThermal)}")
            appendLine("Метаданные Camera2 · ${capture.describe()}")
            appendLine("Кадры для обработки · ${output.describe()}")
            appendLine("Длинный интервал > %.1f мс".format(Locale.US, 1500.0 / mode.fps.upper) +
                if (mode.fps.lower != mode.fps.upper) " · включает снижение FPS автоматикой" else "")
            appendLine("Средняя выдача %.1f кадр/с · окна 5 с, последнее / минимум %s".format(
                Locale.US, output.count / seconds, if (minWindowFps.isFinite())
                    "%.1f / %.1f кадр/с".format(Locale.US, windowFps, minWindowFps) else "—"))
            appendLine("Обработка кадра p50 / p95 / p99 · ${processing.summary()}")
            if (realtime) {
                appendLine("Метка камеры → кадр получен · ${arrival.summary()}")
                appendLine("Метка камеры → данные готовы · ${ready.summary()}")
                appendLine("Ближайший полученный отсчёт IMU, |Δt| · гироскоп ${gyroDelta.summary()} · акселерометр ${accelDelta.summary()}")
            } else appendLine("Часы камеры UNKNOWN · задержка и сравнение с IMU недоступны")
            if (renderer.isNotEmpty()) appendLine("GPU · $renderer")
            append(if (mode.highSpeed) "Чтение с GPU в память CPU · 160×120, яркость в RGBA"
                else "Копирование в память CPU · полный яркостный канал YUV")
        }
    }

    private fun heat(value: Int): String = when (value) {
        0 -> "норма"
        1 -> "лёгкий"
        2 -> "умеренный"
        3 -> "сильный"
        4 -> "критический"
        5 -> "аварийный"
        6 -> "выключение"
        else -> value.toString()
    }
}

internal class CameraProbeCadence {
    private var first = 0L
    var last = 0L
        private set
    var count = 0L
        private set
    private val intervals = CameraProbeHistogram()
    private var gaps = 0L
    private var nonIncreasing = 0L

    fun record(ns: Long, fps: Int) {
        if (ns <= last) {
            nonIncreasing++
            return
        }
        if (last > 0) {
            val interval = ns - last
            intervals.record(interval)
            if (interval > 1.5e9 / fps) gaps++
        } else first = ns
        last = ns
        count++
    }

    fun describe(): String {
        if (count < 2) return "$count кадр."
        val rate = (count - 1) * 1e9 / (last - first)
        return "%.1f FPS · %d кадр. · интервал %s · длинных интервалов %d · повторов/регрессов %d".format(
            Locale.US, rate, count, intervals.summary(), gaps, nonIncreasing)
    }
}

/** Histograms are bounded even during a ten-minute run. Bins are one millisecond wide. */
internal class CameraProbeHistogram {
    private val bins = LongArray(1_001)
    private var samples = 0L

    fun record(ns: Long) {
        if (ns < 0L) return
        bins[(ns / 1_000_000L).coerceAtMost(bins.lastIndex.toLong()).toInt()]++
        samples++
    }

    private fun percentile(percent: Int): String {
        val rank = (samples * percent + 99) / 100
        var seen = 0L
        for (i in bins.indices) {
            seen += bins[i]
            if (seen >= rank) return if (i == bins.lastIndex) "≥$i" else i.toString()
        }
        return "—"
    }

    fun summary(): String = if (samples == 0L) "—" else
        "${percentile(50)} / ${percentile(95)} / ${percentile(99)} мс"
}
