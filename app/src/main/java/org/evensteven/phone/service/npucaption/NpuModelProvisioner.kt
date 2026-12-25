package org.evensteven.phone.service.npucaption

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The one NPU caption model download of this process (#834). [start] refuses to
 * unpack while a call leases the model, and refuses to download a pack whose
 * licence needs acceptance before the record exists - the screen owns asking,
 * the downloader double-checks. Leaving settings does not stop it; the next tap
 * resumes where it stopped.
 */
object NpuModelProvisioner {

    sealed interface State {
        data object Idle : State
        data class Running(val packId: String, val doneBytes: Long, val totalBytes: Long) : State
        data class Failed(val packId: String, val reason: NpuModelDownloader.Reason) : State
        data object Ready : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    private val _removals = MutableStateFlow(0)

    /**
     * Goes up after each removal. [state] alone does not tell: a model that was
     * already installed when the app started is removed from Idle to Idle.
     */
    val removals: StateFlow<Int> = _removals

    private val running = AtomicBoolean(false)

    @Volatile
    private var cancelled = false

    @Volatile
    private var connection: HttpURLConnection? = null

    fun start(context: Context, packId: String = NpuCaptionModel.selected().id) {
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return
        if (!running.compareAndSet(false, true)) return
        if (pack.licence.needsAcceptance && !NpuCaptionModel.acceptanceRecorded(context, pack)) {
            running.set(false)
            _state.value = State.Failed(pack.id, NpuModelDownloader.Reason.ACCEPTANCE)
            return
        }
        if (NpuCaptionModel.selectablePack(context, pack) == null) {
            running.set(false)
            _state.value = State.Failed(pack.id, NpuModelDownloader.Reason.ACCEPTANCE)
            return
        }
        cancelled = false
        val appContext = context.applicationContext
        val dir = NpuCaptionModel.modelDir(appContext, pack)
        val archive = NpuCaptionModel.archiveFile(appContext, pack)
        val downloader = NpuModelDownloader(
            open = { offset -> openHttp(pack.url, offset) },
            pack = pack,
            accepted = NpuCaptionModel.acceptanceRecorded(context, pack),
        )
        _state.value = State.Running(pack.id, 0L, pack.archiveBytes)
        Thread({
            val outcome = try {
                downloader.download(
                    archive = archive,
                    dir = dir,
                    isCancelled = { cancelled },
                    onProgress = { done -> _state.value = State.Running(pack.id, done, pack.archiveBytes) },
                )
            } catch (_: IOException) {
                NpuModelDownloader.Outcome.Failed(NpuModelDownloader.Reason.STORAGE)
            }
            _state.value = when (outcome) {
                NpuModelDownloader.Outcome.Ready -> State.Ready
                NpuModelDownloader.Outcome.Cancelled -> State.Idle
                is NpuModelDownloader.Outcome.Failed -> State.Failed(pack.id, outcome.reason)
            }
            connection = null
            running.set(false)
        }, "npu-caption-download").apply { isDaemon = true }.start()
    }

    fun cancel() {
        cancelled = true
        val open = connection ?: return
        Thread({ open.disconnect() }, "npu-caption-cancel").start()
    }

    /** True when settings may offer deleting the pack: no download, no live lease. */
    fun canDelete(packId: String): Boolean = !running.get() && !NpuCaptionInUse.isInUse(packId)

    /**
     * Deletes the pack's files. Refused while a download runs or a call leases
     * the model ([NpuCaptionInUse.guardedDelete]). The acceptance record stays,
     * stamped with the removal date.
     */
    fun delete(context: Context, packId: String = NpuCaptionModel.selected().id): Boolean {
        if (running.get()) return false
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return false
        val appContext = context.applicationContext
        val dir = NpuCaptionModel.modelDir(appContext, pack)
        val deleted = NpuCaptionInUse.guardedDelete(pack.id) {
            dir.deleteRecursively()
            NpuCaptionModel.archiveFile(appContext, pack).delete()
            File(appContext.filesDir, "models/.npu-stage-${pack.id}").deleteRecursively()
        }
        if (!deleted) return false
        NpuCaptionModel.markRemoved(appContext, pack)
        val current = _state.value
        if (current is State.Running && current.packId == pack.id) _state.value = State.Idle
        if (current is State.Failed && current.packId == pack.id) _state.value = State.Idle
        if (current is State.Ready) _state.value = State.Idle
        _removals.update { it + 1 }
        return true
    }

    private fun openHttp(url: String, offset: Long): NpuModelDownloader.Body {
        val connection = URL(url).openConnection() as HttpURLConnection
        this.connection = connection
        connection.connectTimeout = TIMEOUT_MS
        connection.readTimeout = TIMEOUT_MS
        if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
        val code = connection.responseCode
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            connection.disconnect()
            throw IOException("http $code")
        }
        return NpuModelDownloader.Body(
            stream = connection.inputStream,
            resumed = offset > 0 && code == HttpURLConnection.HTTP_PARTIAL,
        )
    }

    private const val TIMEOUT_MS = 30_000
}
