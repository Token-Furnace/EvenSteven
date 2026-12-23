package org.evensteven.phone.service

import ai.moonshine.voice.JNI
import ai.moonshine.voice.TranscriptEvent
import ai.moonshine.voice.Transcriber as NativeTranscriber
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.evensteven.phone.service.moonshine.MoonshineEvent
import org.evensteven.phone.service.moonshine.MoonshineModelManifest

/**
 * Owns the one native Moonshine [NativeTranscriber] of a call (#834,
 * DESIGN-B 5): model load lifecycle, the single global line-event listener
 * routed per stream handle, and thread-safe close ordering.
 *
 * Lifecycle: the model is loaded ONCE (257 MiB) on a background loader thread
 * ([startLoad] / [loadBlocking]) and shared by both legs' streams. [close] is
 * requested at call end; the native transcriber is only actually closed after
 * both decoder threads have left ([decoderExited]), so a slow `addAudio` can
 * never race the free. A decoder that never exits leaves the native instance
 * to process end rather than risking a use-after-free - a bounded, documented
 * leak, never a crash.
 */
internal class NativeMoonshineEngine(
    private val modelDir: File,
    private val log: (String) -> Unit = {},
) {

    enum class LoadState { NEW, LOADING, LOADED, FAILED, CLOSING, CLOSED }

    private val lock = Any()
    private var state = LoadState.NEW
    private var transcriber: NativeTranscriber? = null
    private var failureReason: String? = null
    private val loadLatch = CountDownLatch(1)
    private var loadThread: Thread? = null

    private val routes = ConcurrentHashMap<Int, (MoonshineEvent) -> Unit>()
    private val decodersAlive = AtomicInteger(0)

    // ------------------------------------------------------------------
    // Load lifecycle
    // ------------------------------------------------------------------

    /** Starts the background model load once; later calls are no-ops. */
    fun startLoad() {
        startLoadAfter { null }
    }

    /**
     * Starts the background model load once, running [prepare] first on the
     * SAME background thread (model staging is disk I/O and must never run on
     * the caller). [prepare] returns null on success or a failure reason that
     * becomes the load failure.
     */
    fun startLoadAfter(prepare: () -> String?) {
        synchronized(lock) {
            if (state != LoadState.NEW) return
            state = LoadState.LOADING
            val thread = Thread({
                val failure = runCatching { prepare() }.getOrElse {
                    "model staging failed category=" + it.javaClass.simpleName
                }
                if (failure != null) {
                    synchronized(lock) {
                        if (state == LoadState.LOADING) {
                            state = LoadState.FAILED
                            failureReason = failure
                        }
                    }
                    loadLatch.countDown()
                } else {
                    doLoad()
                }
            }, "moonshine-model-load")
            thread.isDaemon = true
            loadThread = thread
            thread.start()
        }
    }

    /**
     * Blocks the calling thread until the load finishes (bounded); the
     * `prepare()` path runs this on a background executor, never the call
     * thread. Returns (loaded, reason).
     */
    fun loadBlocking(timeoutMs: Long = LOAD_TIMEOUT_MS): Pair<Boolean, String?> {
        synchronized(lock) {
            if (state == LoadState.CLOSED || state == LoadState.CLOSING) return false to "closed"
            if (state == LoadState.FAILED) return false to (failureReason ?: "model load failed")
        }
        startLoad()
        loadLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        synchronized(lock) {
            return when (state) {
                LoadState.LOADED -> true to null
                LoadState.FAILED -> false to (failureReason ?: "model load failed")
                LoadState.CLOSING, LoadState.CLOSED -> false to "closed"
                else -> false to "model load timed out"
            }
        }
    }

    private fun doLoad() {
        var loaded: NativeTranscriber? = null
        var reason: String? = null
        val startedNs = System.nanoTime()
        try {
            val t = NativeTranscriber()
            t.setUpdateInterval(UPDATE_INTERVAL_SEC)
            t.addListener { event -> event.accept(visitor) }
            t.loadFromFiles(modelDir.absolutePath, MoonshineModelManifest.ARCH_MEDIUM_STREAMING)
            if (!t.isLoaded) throw IllegalStateException("transcriber reports not loaded")
            loaded = t
        } catch (t: Throwable) {
            reason = "model load failed category=" + t.javaClass.simpleName
        }
        var toClose: NativeTranscriber? = null
        synchronized(lock) {
            when {
                state == LoadState.CLOSING || state == LoadState.CLOSED -> {
                    toClose = loaded
                    state = LoadState.CLOSED
                }
                loaded != null -> {
                    transcriber = loaded
                    state = LoadState.LOADED
                }
                else -> {
                    state = LoadState.FAILED
                    failureReason = reason
                }
            }
        }
        log("model load ok=${loaded != null} ms=${(System.nanoTime() - startedNs) / 1_000_000}")
        toClose?.let { runCatching { it.close() } }
        loadLatch.countDown()
    }

    fun transcriberOrNull(): NativeTranscriber? = synchronized(lock) { transcriber }

    /** True when the model will never load in this instance. */
    fun loadFailed(): Boolean = synchronized(lock) { state == LoadState.FAILED }

    fun awaitLoaded(timeoutMs: Long = LOAD_TIMEOUT_MS): NativeTranscriber? {
        transcriberOrNull()?.let { return it }
        synchronized(lock) {
            if (state == LoadState.CLOSED || state == LoadState.CLOSING || state == LoadState.FAILED) {
                return null
            }
        }
        loadLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return transcriberOrNull()
    }

    // ------------------------------------------------------------------
    // Stream routing (one route per created stream handle)
    // ------------------------------------------------------------------

    fun registerStream(handle: Int, route: (MoonshineEvent) -> Unit) {
        routes[handle] = route
    }

    fun unregisterStream(handle: Int) {
        routes.remove(handle)
    }

    private fun dispatch(handle: Int, event: MoonshineEvent) {
        routes[handle]?.invoke(event)
    }

    private val visitor = object : TranscriptEvent.Visitor {
        override fun onLineStarted(event: TranscriptEvent.LineStarted) {
            dispatch(event.streamHandle, MoonshineEvent.LineStarted(event.line.id, event.line.text.orEmpty()))
        }

        override fun onLineUpdated(event: TranscriptEvent.LineUpdated) {
            dispatch(event.streamHandle, MoonshineEvent.LineTextChanged(event.line.id, event.line.text.orEmpty()))
        }

        override fun onLineTextChanged(event: TranscriptEvent.LineTextChanged) {
            dispatch(event.streamHandle, MoonshineEvent.LineTextChanged(event.line.id, event.line.text.orEmpty()))
        }

        override fun onLineSpeakersChanged(event: TranscriptEvent.LineSpeakersChanged) {
            // No speaker identification in v1 captions.
        }

        override fun onLineCompleted(event: TranscriptEvent.LineCompleted) {
            dispatch(event.streamHandle, MoonshineEvent.LineCompleted(event.line.id, event.line.text.orEmpty()))
        }

        override fun onError(event: TranscriptEvent.Error) {
            val category = event.cause?.javaClass?.simpleName ?: "unknown"
            log("moonshine error category=$category")
            dispatch(event.streamHandle, MoonshineEvent.Error(category))
        }
    }

    // ------------------------------------------------------------------
    // Close ordering
    // ------------------------------------------------------------------

    /** One decoder thread (re)entered; called when the leg's loop starts. */
    fun decoderStarted() {
        decodersAlive.incrementAndGet()
    }

    /** One decoder thread left; the last one completes a requested close. */
    fun decoderExited() {
        if (decodersAlive.decrementAndGet() <= 0) maybeClose()
    }

    /** Requests close; the native instance is freed once no decoder is alive. */
    fun requestClose() {
        synchronized(lock) {
            when (state) {
                LoadState.LOADED -> state = LoadState.CLOSING
                LoadState.NEW, LoadState.FAILED -> state = LoadState.CLOSED
                LoadState.LOADING -> state = LoadState.CLOSING
                LoadState.CLOSING, LoadState.CLOSED -> Unit
            }
        }
        maybeClose()
    }

    private fun maybeClose() {
        val toClose: NativeTranscriber?
        synchronized(lock) {
            toClose = if (state == LoadState.CLOSING && decodersAlive.get() <= 0) {
                val t = transcriber
                transcriber = null
                routes.clear()
                state = LoadState.CLOSED
                t
            } else {
                null
            }
        }
        toClose?.let { runCatching { it.close() } }
    }

    companion object {
        /** DESIGN-B 5: update interval is a floor; record the value used. */
        const val UPDATE_INTERVAL_SEC = 0.2

        /** Upper bound for a 257 MiB model load (measured 2.9-6.8 s on the emulator). */
        const val LOAD_TIMEOUT_MS = 30_000L

        /**
         * Cheap honest probe that the native library loads on this device/ABI:
         * the AAR loads `moonshine-jni` lazily via [ai.moonshine.voice.JNI.ensureLibraryLoaded]
         * (no static initializer), so the probe must run that loader before
         * touching an entry point; a missing or broken library throws (the
         * loader wraps UnsatisfiedLinkError in a RuntimeException), caught here.
         */
        fun libraryProbe(): Boolean = runCatching {
            JNI.ensureLibraryLoaded()
            JNI.moonshineGetVersion()
            true
        }.getOrDefault(false)
    }
}
