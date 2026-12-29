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
import org.evensteven.phone.service.LiveCaptionsSupport

/**
 * The one NPU caption model download of this process (#834). [start] refuses to
 * unpack while a call leases the model, and refuses to download a pack whose
 * licence needs acceptance before the record exists - the screen owns asking,
 * the downloader double-checks. Without a supported NPU nothing is ever
 * downloaded. Leaving settings does not stop it; the next tap
 * resumes where it stopped.
 */
object NpuModelProvisioner {

    sealed interface State {
        data object Idle : State
        data class Running(
            val packId: String,
            val doneBytes: Long,
            val totalBytes: Long,
            /** True after the archive is fully fetched, while verifying/unpacking. */
            val readying: Boolean = false,
        ) : State
        data class Failed(val packId: String, val reason: NpuModelDownloader.Reason) : State
        data class Ready(val packId: String) : State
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

    /**
     * Packs whose removal [discard] remembered because it could not happen right away: a download
     * runs or the model is in use. Guarded by [pendingLock], never held while files are deleted.
     */
    private val pendingRemovals = mutableSetOf<String>()
    private val pendingLock = Any()

    fun start(context: Context, packId: String = NpuCaptionModel.selected().id) {
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return
        val cpuPack = NpuModelPacks.parakeetCpu()
        val cpuDownload = cpuPack != null && pack.id == cpuPack.id
        // NPU caption packs need a supported NPU; the CPU voicemail pack has its own condition (#1471).
        if (!LiveCaptionsSupport.supported() && !cpuDownload) return
        if (cpuDownload && !NpuCpuAbility.cheapFacts(context)) return
        if (!running.compareAndSet(false, true)) return
        // A fresh start of this pack voids a removal remembered by discard() (voicemail turned on again).
        started(pack.id)
        if (pack.licence.needsAcceptance && !NpuCaptionModel.acceptanceRecorded(context, pack)) {
            running.set(false)
            _state.value = State.Failed(pack.id, NpuModelDownloader.Reason.ACCEPTANCE)
            return
        }
        if (!cpuDownload && NpuCaptionModel.selectablePack(context, pack) == null) {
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
                    onReadying = { _state.value = State.Running(pack.id, pack.archiveBytes, pack.archiveBytes, readying = true) },
                )
            } catch (_: IOException) {
                NpuModelDownloader.Outcome.Failed(NpuModelDownloader.Reason.STORAGE)
            }
            _state.value = when (outcome) {
                NpuModelDownloader.Outcome.Ready -> State.Ready(pack.id)
                NpuModelDownloader.Outcome.Cancelled -> State.Idle
                is NpuModelDownloader.Outcome.Failed -> State.Failed(pack.id, outcome.reason)
            }
            connection = null
            downloadEnded(appContext)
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
     * Removes the pack's files now. Refused while a download runs or a call leases
     * the model ([NpuCaptionInUse.guardedDelete]). The acceptance record stays,
     * stamped with the removal date. Used by [delete] (settings) and [discard] (voicemail off).
     */
    private fun removeNow(appContext: Context, pack: NpuModelPack): Boolean {
        if (running.get()) return false
        val deleted = NpuCaptionInUse.guardedDelete(pack.id) {
            deleteFiles(
                NpuCaptionModel.modelDir(appContext, pack),
                NpuCaptionModel.archiveFile(appContext, pack),
                pack,
            )
        }
        if (!deleted) return false
        NpuCaptionModel.markRemoved(appContext, pack)
        _state.update { afterRemoval(it, pack.id) }
        _removals.update { it + 1 }
        return true
    }

    /**
     * Deletes the pack's files. Refused while a download runs or a call leases
     * the model ([NpuCaptionInUse.guardedDelete]). The acceptance record stays,
     * stamped with the removal date. Behaviour for the settings screen is unchanged.
     */
    fun delete(context: Context, packId: String = NpuCaptionModel.selected().id): Boolean {
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return false
        return removeNow(context.applicationContext, pack)
    }

    /**
     * Forget the pack: remove it now if possible, otherwise remember the removal and remove it as
     * soon as the download of this pack ends or the last lease on it is released. Only this pack's
     * download is cancelled, never another pack's. If [start] of the same pack succeeds meanwhile,
     * the remembered removal is void.
     */
    fun discard(context: Context, packId: String = NpuCaptionModel.selected().id): Boolean {
        val appContext = context.applicationContext
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return false
        if (removeNow(appContext, pack)) return true
        // Remember the removal; it happens when this pack's download ends or its last lease goes.
        synchronized(pendingLock) { pendingRemovals += pack.id }
        NpuCaptionInUse.watchLastRelease(pack.id) { completePendingRemoval(appContext, pack.id) }
        // It may have become removable while we were remembering it.
        if (removeNow(appContext, pack)) {
            synchronized(pendingLock) { pendingRemovals.remove(pack.id) }
            return true
        }
        if (downloading(pack.id)) cancel()
        return true
    }

    /** True while a download of [packId] is the one running. */
    private fun downloading(packId: String): Boolean =
        running.get() && ((_state.value as? State.Running)?.packId == packId)

    /**
     * Removes [packId] if [discard] remembered it. Called when its download thread has ended or
     * when its last lease was released - both run outside the [NpuCaptionInUse] lock, so no
     * deadlock with [guardedDelete]. If removal still fails (a call leased the model in between),
     * it stays remembered for the next release or download end.
     */
    internal fun completePendingRemoval(context: Context, packId: String) {
        val appContext = context.applicationContext
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return
        synchronized(pendingLock) {
            if (!pendingRemovals.contains(packId)) return
        }
        if (removeNow(appContext, pack)) {
            synchronized(pendingLock) { pendingRemovals.remove(packId) }
        }
    }

    /** No download runs any more. Any download holds up every removal, so all remembered ones are due. */
    internal fun downloadEnded(appContext: Context) {
        running.set(false)
        synchronized(pendingLock) { pendingRemovals.toList() }.forEach { completePendingRemoval(appContext, it) }
    }

    /** [start] calls this so a fresh start of [packId] voids a removal remembered by [discard]. */
    internal fun started(packId: String) {
        synchronized(pendingLock) { pendingRemovals.remove(packId) }
    }

    /** Test seam: make the provisioner look as if a download of [packId] is running. */
    internal fun setRunning(packId: String) {
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return
        running.set(true)
        _state.value = State.Running(packId, 0L, pack.archiveBytes)
    }

    /** True while [packId]'s removal is remembered by [discard]. */
    internal fun removalPending(packId: String): Boolean =
        synchronized(pendingLock) { packId in pendingRemovals }

    /** Test seam: drop every remembered download and removal so tests are hermetic. */
    internal fun resetForTest() {
        _state.value = State.Idle
        running.set(false)
        cancelled = false
        connection = null
        synchronized(pendingLock) { pendingRemovals.clear() }
        _removals.update { 0 }
    }

    /** Removes a leftover of [packId] (model folder, archive, .part or stage folder) if any of it
     * is still on disk. Without a leftover does nothing: no licence record change, no `removals`
     * change. The caller runs it on the voicemail worker, not the main thread. */
    fun sweepLeftovers(context: Context, packId: String = NpuCaptionModel.selected().id): Boolean {
        val appContext = context.applicationContext
        val pack = NpuModelPacks.ALL.firstOrNull { it.id == packId } ?: return false
        val dir = NpuCaptionModel.modelDir(appContext, pack)
        val archive = NpuCaptionModel.archiveFile(appContext, pack)
        val leftover = dir.exists() || archive.exists() ||
            NpuModelDownloader.partFile(archive).exists() ||
            NpuModelDownloader.stageDir(dir, pack).exists()
        return leftover && discard(appContext, pack.id)
    }

    /** The model, the archive (whole or partly downloaded) and a half-unpacked copy. */
    internal fun deleteFiles(dir: File, archive: File, pack: NpuModelPack) {
        dir.deleteRecursively()
        archive.delete()
        NpuModelDownloader.partFile(archive).delete()
        NpuModelDownloader.stageDir(dir, pack).deleteRecursively()
    }

    /** Removing one pack says nothing about the other. */
    internal fun afterRemoval(state: State, packId: String): State {
        val shown = when (state) {
            State.Idle -> null
            is State.Running -> state.packId
            is State.Failed -> state.packId
            is State.Ready -> state.packId
        }
        return if (shown == packId) State.Idle else state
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
