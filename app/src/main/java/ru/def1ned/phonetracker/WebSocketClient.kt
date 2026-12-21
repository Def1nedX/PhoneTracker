package ru.def1ned.phonetracker

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import android.os.SystemClock
import org.json.JSONException
import kotlin.math.roundToInt

class WebSocketClient(private val status: (String) -> Unit) : AutoCloseable {
    private val main = Handler(Looper.getMainLooper())
    private val worker = ScheduledThreadPoolExecutor(
        1, java.util.concurrent.ThreadPoolExecutor.DiscardPolicy()
    ).apply {
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        removeOnCancelPolicy = true
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .pingInterval(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    @Volatile private var generation = 0L
    private var closed = false
    @Volatile private var ready: Attempt? = null

    // Only the worker changes the socket, retry timer and backoff.
    private var current: Attempt? = null
    private var retry: java.util.concurrent.ScheduledFuture<*>? = null
    private var delaySeconds = 1L

    @Synchronized
    fun connect(host: String, port: Int) {
        if (closed) return
        val request = Request.Builder().url("ws://$host:$port/").build()
        val id = ++generation
        worker.execute {
            stop()
            delaySeconds = 1L
            open(id, request)
        }
    }

    @Synchronized
    fun disconnect() {
        if (closed) return
        val id = ++generation
        worker.execute {
            stop()
            report(id, "Отключено")
        }
    }

    // A single latest-pose slot per connection keeps JSON and socket work off the GL thread.
    fun send(pose: PoseData) {
        val attempt = ready ?: return
        if (attempt.id != generation) return
        attempt.offer(pose)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        generation++
        worker.execute {
            stop()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            worker.shutdown()
        }
    }

    private fun stop() {
        ready = null
        retry?.cancel(false)
        retry = null
        current?.socket?.cancel()
        current = null
    }

    private fun report(id: Long, message: String) {
        main.post { if (id == generation) status(message) }
    }

    private fun open(id: Long, request: Request) {
        if (id != generation) return
        report(id, "Подключение…")
        val attempt = Attempt(id, request)
        current = attempt
        attempt.socket = client.newWebSocket(request, attempt)
    }

    private data class Sample(val pose: PoseData, val seq: Long, val queuedNs: Long)

    private inner class Attempt(val id: Long, val request: Request) : WebSocketListener() {
        lateinit var socket: WebSocket
        private var sequence = 0L
        private var barrier: Sample? = null
        private var latest: Sample? = null
        private var scheduled = false
        private var windowNs = 0L
        private var lastNs = 0L
        private var sent = 0
        private var rate: Int? = null

        // A pause invalidates older poses and must precede any resumed pose.
        @Synchronized
        fun offer(pose: PoseData) {
            val sample = Sample(pose, ++sequence, SystemClock.elapsedRealtimeNanos())
            if (pose.state == Tracking.TRACKING) latest = sample else {
                barrier = sample
                latest = null
            }
            if (!scheduled) {
                scheduled = true
                worker.execute { flush() }
            }
        }

        @Synchronized
        private fun poll(): Sample? {
            barrier?.let { barrier = null; return it }
            return latest.also {
                latest = null
                if (it == null) scheduled = false
            }
        }

        private fun active() = id == generation && current === this

        override fun onOpen(webSocket: WebSocket, response: Response) {
            worker.execute {
                if (!active()) return@execute
                ready = this
                delaySeconds = 1L
                report(id, "Подключено")
            }
        }

        private fun flush() {
            if (!active()) return
            if (socket.queueSize() > 0L) {
                worker.schedule({ flush() }, 2, TimeUnit.MILLISECONDS)
                return
            }
            val sample = poll() ?: return
            val now = SystemClock.elapsedRealtimeNanos()
            val live = sample.pose.state == Tracking.TRACKING
            if (!live || lastNs == 0L || now - lastNs >= 1_000_000_000L) {
                windowNs = now
                sent = 0
                rate = null
            } else if (now - windowNs >= 1_000_000_000L) {
                rate = (sent * 1e9 / (now - windowNs)).roundToInt()
                windowNs = now
                sent = 0
            }
            if (!live || now - sample.queuedNs < 250_000_000L) {
                val text = try { PoseSerializer.encode(sample.pose, sample.seq, now, rate) }
                    catch (_: JSONException) { null }
                if (text != null) {
                    if (!socket.send(text)) return reconnect()
                    lastNs = if (live) now else 0L
                    sent++
                }
            }
            synchronized(this) {
                if (latest == null && barrier == null) scheduled = false
                else worker.execute { flush() }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            worker.execute { reconnect() }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            worker.execute { reconnect() }
        }

        private fun reconnect() {
            if (!active()) return
            stop()
            val wait = delaySeconds
            delaySeconds = (wait * 2).coerceAtMost(30L)
            report(id, "Нет соединения. Повтор через $wait с")
            retry = worker.schedule({ open(id, request) }, wait, TimeUnit.SECONDS)
        }
    }
}
