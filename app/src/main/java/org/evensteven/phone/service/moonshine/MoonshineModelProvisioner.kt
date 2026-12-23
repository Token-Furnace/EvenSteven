package org.evensteven.phone.service.moonshine

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The one model download of this process (#834). It outlives the settings
 * screen, so leaving settings does not stop it; if Android ends the process, the
 * next tap on "Download model" continues where it stopped.
 */
object MoonshineModelProvisioner {

    sealed interface State {
        data object Idle : State
        data class Running(val doneBytes: Long, val totalBytes: Long) : State
        data class Failed(val reason: MoonshineModelDownloader.Reason) : State
        data object Ready : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val running = AtomicBoolean(false)

    @Volatile
    private var cancelled = false

    @Volatile
    private var connection: HttpURLConnection? = null

    fun modelDir(context: Context): File =
        File(context.filesDir, "models/moonshine/${MoonshineModelManifest.MODEL_DIR_NAME}")

    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) return
        cancelled = false
        val dir = modelDir(context.applicationContext)
        val downloader = MoonshineModelDownloader(open = ::openHttp)
        _state.value = State.Running(0L, downloader.totalBytes)
        Thread({
            var shown = -1L
            val outcome = try {
                downloader.download(
                    dir = dir,
                    isCancelled = { cancelled },
                    onProgress = { done ->
                        // One update per percent is enough for the screen.
                        val percent = done * 100 / downloader.totalBytes
                        if (percent != shown) {
                            shown = percent
                            _state.value = State.Running(done, downloader.totalBytes)
                        }
                    },
                )
            } catch (_: IOException) {
                MoonshineModelDownloader.Outcome.Failed(MoonshineModelDownloader.Reason.STORAGE)
            }
            _state.value = when (outcome) {
                MoonshineModelDownloader.Outcome.Ready -> State.Ready
                MoonshineModelDownloader.Outcome.Cancelled -> State.Idle
                is MoonshineModelDownloader.Outcome.Failed -> State.Failed(outcome.reason)
            }
            connection = null
            running.set(false)
        }, "moonshine-model-download").apply { isDaemon = true }.start()
    }

    fun cancel() {
        cancelled = true
        // A stalled read would otherwise hold the download for up to TIMEOUT_MS.
        // Closing a TLS socket can write to it, so not on the caller's UI thread.
        val open = connection ?: return
        Thread({ open.disconnect() }, "moonshine-model-cancel").start()
    }

    /** Frees the storage. A call that is using the model keeps its open files. */
    fun delete(context: Context) {
        if (running.get()) return
        modelDir(context.applicationContext).deleteRecursively()
        _state.value = State.Idle
    }

    private fun openHttp(name: String, offset: Long): MoonshineModelDownloader.Body {
        val connection =
            URL("${MoonshineModelManifest.BASE_URL}/$name").openConnection() as HttpURLConnection
        this.connection = connection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        // RFC 9110 section 14.2: "Range" asks for the rest of the file; a server
        // may ignore it and answer 200 with the whole file, so the status decides.
        if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            connection.disconnect()
            throw IOException("http $code")
        }
        return MoonshineModelDownloader.Body(
            stream = connection.inputStream,
            resumed = offset > 0 && code == HttpURLConnection.HTTP_PARTIAL,
        )
    }

    private const val TIMEOUT_MS = 30_000
}
