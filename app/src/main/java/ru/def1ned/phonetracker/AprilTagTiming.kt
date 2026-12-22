package ru.def1ned.phonetracker

import java.util.Locale

internal data class TagTiming(
    val delivery: Long?,
    val transfer: Long,
    val metadata: Long,
    val queue: Long,
    val detection: Long,
    val publication: Long,
    val total: Long?
)

/** Report p50/p95 over a rolling window, keeping timestamps in the elapsed realtime domain. */
internal class TagTimings {
    private val samples = ArrayDeque<TagTiming>()
    private var lastReport = 0L
    private var report = ""

    fun record(now: Long, timing: TagTiming): String {
        samples.addLast(timing)
        if (samples.size > 120) samples.removeFirst()
        if (now - lastReport < 1_000_000_000L || samples.size < 10) return report
        lastReport = now
        fun pair(select: (TagTiming) -> Long?): String {
            val values = samples.mapNotNull(select).sorted()
            if (values.isEmpty()) return "—"
            fun at(percent: Int) = values[((values.size * percent + 99) / 100) - 1] / 1e6
            return "%.1f/%.1f".format(Locale.US, at(50), at(95))
        }
        report = "Задержка p50/p95, мс · до визуальной опоры ${pair { it.total }}\n" +
            "Камера ${pair { it.delivery }} · чтение ${pair { it.transfer }} · метаданные ${pair { it.metadata }}\n" +
            "Очередь ${pair { it.queue }} · трекинг сцены ${pair { it.detection }} · передача в IMU ${pair { it.publication }}"
        return report
    }
}
