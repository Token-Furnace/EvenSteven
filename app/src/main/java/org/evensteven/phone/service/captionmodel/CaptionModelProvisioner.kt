package org.evensteven.phone.service.captionmodel

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.service.CaptionModelPack

/**
 * The one caption model download of this process (#834). It outlives the
 * settings screen, so leaving settings does not stop it; if Android ends the
 * process, the next tap on "Download model" continues where it stopped.
 *
 * Pack-aware: [start] and [delete] take the [CaptionModelPack] to work on,
 * and [state] says which pack it belongs to. Only one download runs at a
 * time, whichever pack it is for. [CaptionModelPack.NONE] never downloads.
 */
object CaptionModelProvisioner {

    sealed interface State {
        data object Idle : State
        data class Running(val pack: CaptionModelPack, val doneBytes: Long, val totalBytes: Long) : State
        data class Failed(val pack: CaptionModelPack, val reason: CaptionModelDownloader.Reason) : State
        data class Ready(val pack: CaptionModelPack) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val running = AtomicBoolean(false)

    @Volatile
    private var cancelled = false

    @Volatile
    private var connection: HttpURLConnection? = null

    fun modelDir(context: Context, pack: CaptionModelPack): File {
        val spec = CaptionModelPacks.spec(pack)
        return if (spec != null) {
            File(context.filesDir, spec.dirRelativePath)
        } else {
            File(context.filesDir, "models")
        }
    }

    /** True when [pack]'s directory holds a verified staging (sentinel + recorded sizes). */
    fun isStaged(context: Context, pack: CaptionModelPack): Boolean {
        val spec = CaptionModelPacks.spec(pack) ?: return false
        return CaptionModelStager(spec.sha256).isStaged(modelDir(context, pack))
    }

    fun start(context: Context, pack: CaptionModelPack) {
        val spec = CaptionModelPacks.spec(pack) ?: return
        if (!running.compareAndSet(false, true)) return
        cancelled = false
        val dir = modelDir(context.applicationContext, pack)
        val downloader = CaptionModelDownloader(
            open = { name, offset -> openHttp(spec.baseUrl, name, offset) },
            hashes = spec.sha256,
            sizes = spec.sizes,
        )
        _state.value = State.Running(pack, 0L, downloader.totalBytes)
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
                            _state.value = State.Running(pack, done, downloader.totalBytes)
                        }
                    },
                )
            } catch (_: IOException) {
                CaptionModelDownloader.Outcome.Failed(CaptionModelDownloader.Reason.STORAGE)
            }
            _state.value = when (outcome) {
                CaptionModelDownloader.Outcome.Ready -> State.Ready(pack)
                CaptionModelDownloader.Outcome.Cancelled -> State.Idle
                is CaptionModelDownloader.Outcome.Failed -> State.Failed(pack, outcome.reason)
            }
            connection = null
            running.set(false)
        }, "caption-model-download").apply { isDaemon = true }.start()
    }

    fun cancel() {
        cancelled = true
        // A stalled read would otherwise hold the download for up to TIMEOUT_MS.
        // Closing a TLS socket can write to it, so not on the caller's UI thread.
        val open = connection ?: return
        Thread({ open.disconnect() }, "caption-model-cancel").start()
    }

    /** True when settings may offer deleting [pack]: no download, no live lease. */
    fun canDelete(pack: CaptionModelPack): Boolean =
        !running.get() && !CaptionModelInUse.isInUse(pack)

    /**
     * Frees the storage of [pack]. Refused while a download runs or a call
     * (or the speed check) leases the model: the loaders memory-map the
     * ONNX files, so unlinking them mid-call can crash native decoding.
     * The check and the unlink are atomic against a new lease
     * ([CaptionModelInUse.guardedDelete]). Returns whether it deleted.
     */
    fun delete(context: Context, pack: CaptionModelPack): Boolean {
        if (running.get()) return false
        val appContext = context.applicationContext
        val deleted = CaptionModelInUse.guardedDelete(pack) {
            modelDir(appContext, pack).deleteRecursively()
            // The pre-3.5 English pack lived here; freeing Nemotron space
            // frees that lab directory too, never a live model's files.
            if (pack == CaptionModelPack.NEMOTRON) {
                File(appContext.filesDir, "models/$LEGACY_NEMOTRON_DIR_NAME").deleteRecursively()
            }
        }
        if (!deleted) return false
        val current = _state.value
        val currentPack = when (current) {
            is State.Running -> current.pack
            is State.Failed -> current.pack
            is State.Ready -> current.pack
            else -> null
        }
        if (currentPack == pack) _state.value = State.Idle
        return true
    }

    private fun openHttp(baseUrl: String, name: String, offset: Long): CaptionModelDownloader.Body {
        val connection =
            URL("$baseUrl/$name").openConnection() as HttpURLConnection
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
        return CaptionModelDownloader.Body(
            stream = connection.inputStream,
            resumed = offset > 0 && code == HttpURLConnection.HTTP_PARTIAL,
        )
    }

    private const val TIMEOUT_MS = 30_000

    /** The English-only pack's directory before the 3.5 switch (#834). */
    private const val LEGACY_NEMOTRON_DIR_NAME = "nemotron-streaming-en-0.6b-int8"
}
