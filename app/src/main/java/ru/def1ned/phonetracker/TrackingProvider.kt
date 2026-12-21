package ru.def1ned.phonetracker

/** Lifecycle methods are called on the main thread. A provider owns its input and processing. */
internal interface TrackingProvider<out Sample> : AutoCloseable {
    val latest: Sample?
    fun start(): Boolean
    fun stop()
    fun resetOrigin()
}

internal enum class TrackingMode(val label: String) {
    ARCORE_IMU("ARCore + IMU"),
    ARCORE("Только ARCore"),
    IMU("Только IMU")
}
