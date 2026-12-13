package org.evensteven.phone.push

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight, zero-dependency Server-Sent Events (SSE) client for self-hosted or public ntfy servers.
 * Keeps a single low-power HTTP stream open to `<server>/<topic>/sse` and triggers `onWake`
 * whenever an incoming message arrives so SIP can wake up immediately.
 */
class DirectNtfyClient(
    private val sseUrl: String,
    private val authToken: String,
    private val onStateChanged: (connected: Boolean, detail: String) -> Unit,
    private val onWake: (payloadPreview: String) -> Unit,
    private val logSink: (String) -> Unit
) {

    private val running = AtomicBoolean(false)
    private val reconnectNowRequested = AtomicBoolean(false)
    @Volatile
    private var workerThread: Thread? = null
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({ runLoop() }, "EvenSteven-NtfySSE").apply {
            isDaemon = true
            start()
        }
    }

    /** Wakes the reconnect backoff sleep immediately when Android network returns. */
    fun reconnectNow() {
        if (!running.get()) return
        reconnectNowRequested.set(true)
        runCatching { workerThread?.interrupt() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
        runCatching { workerThread?.interrupt() }
        workerThread = null
        onStateChanged(false, "Stopped")
    }

    private fun runLoop() {
        var backoffMs = 3_000L
        while (running.get()) {
            var conn: HttpURLConnection? = null
            try {
                onStateChanged(false, "Connecting…")
                conn = (URL(sseUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 90_000
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", "EvenSteven/1.2")
                    if (authToken.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${authToken.trim()}")
                    }
                }
                activeConnection = conn
                val code = conn.responseCode
                if (code !in 200..299) {
                    val msg = "HTTP $code"
                    logSink("ntfy SSE error: $msg ($sseUrl)")
                    onStateChanged(false, msg)
                } else {
                    backoffMs = 3_000L
                    onStateChanged(true, "Connected")
                    logSink("ntfy SSE connected")
                    BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                        while (running.get()) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("data:")) {
                                val jsonText = line.removePrefix("data:").trim()
                                handleSseData(jsonText)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!running.get()) break
                val msg = t.message?.take(60) ?: t.javaClass.simpleName
                onStateChanged(false, msg)
            } finally {
                runCatching { conn?.disconnect() }
                if (activeConnection === conn) activeConnection = null
            }

            if (!running.get()) break
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                if (!running.get()) break
                if (reconnectNowRequested.compareAndSet(true, false)) {
                    backoffMs = 3_000L
                    continue
                }
                break
            }
            backoffMs = (backoffMs * 2L).coerceAtMost(60_000L)
        }
    }

    private fun handleSseData(jsonText: String) {
        if (jsonText.isEmpty()) return
        val obj = runCatching { JSONObject(jsonText) }.getOrNull()
        if (obj != null) {
            val event = obj.optString("event", "message")
            if (event == "open" || event == "keepalive") return
            val preview = obj.optString("message", "").ifBlank { obj.optString("title", "wake") }
            onWake(preview.take(80))
        } else {
            onWake(jsonText.take(80))
        }
    }
}
