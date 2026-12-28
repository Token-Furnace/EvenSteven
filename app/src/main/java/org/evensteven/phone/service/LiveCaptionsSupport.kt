package org.evensteven.phone.service

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.service.npucaption.CpuCaptions
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * Whether this phone can run live captions (#834): phones with a supported
 * NPU, a chip made for speech and AI work, and - experimental, see
 * [CpuCaptions] - capable phones on their CPU. A CPU phone stays supported
 * only if its self-test, run once the model is there, keeps up with speech.
 *
 * [supported] is cheap, main-thread safe and never loads native code
 * itself: it only reads the current [State]. The state starts
 * [State.UNKNOWN] in a build with the NPU engine (false until the
 * hardware check finishes) and [State.UNSUPPORTED] at once in a build
 * without one - such a build can never become supported. [startCheck],
 * called at app start, confirms the cheap gates
 * (arm64, chip in the table) and only then runs the `:npu` driver
 * probe on a background thread; the cached verdict is keyed by
 * `Build.FINGERPRINT` + versionCode inside the probe (see
 * `DeviceNpuCaptionsCheck`). The model files are NOT part of this
 * state - a supported phone without the model shows the normal
 * switch and offers the download.
 *
 * [state] is exposed so an open settings page and the settings
 * repository follow the verdict when it lands.
 */
object LiveCaptionsSupport {

    enum class State { UNKNOWN, SUPPORTED, UNSUPPORTED }

    private val holder = Holder(initialState(npuEngineBundled()))

    /** The hardware verdict, followed by settings and the repository. */
    val state: StateFlow<State> = holder.state

    fun supported(): Boolean = holder.supported()

    /**
     * The speed test was just run and this phone did not pass (#1543): the
     * captions settings say so by themselves, until the user has closed it.
     */
    val benchmarkNotPassed: StateFlow<Boolean> = holder.benchmarkNotPassed

    fun reportBenchmarkNotPassed() = holder.reportBenchmarkNotPassed()

    fun benchmarkNoticeSeen() = holder.benchmarkNoticeSeen()

    private val noticeKept = AtomicBoolean(false)
    private val rechecks = AtomicInteger()

    /** The speed test could not run now. A few tries per app start, so a busy phone is not kept busy. */
    fun recheckLater(context: Context) {
        if (rechecks.incrementAndGet() > MAX_RECHECKS) return
        val appContext = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({ recheck(appContext) }, RECHECK_AFTER_MS)
    }

    /**
     * Starts the hardware check at app start. Cheap gates first: a
     * build without the NPU engine, a non-arm64 device or a chip
     * outside the pack table is known unsupported at once and no
     * probe thread (and no native code) is started. Otherwise the
     * probe runs off the main thread and publishes its verdict.
     */
    fun startCheck(context: Context) {
        val appContext = context.applicationContext
        // The message outlives an app restart until the user has closed it.
        if (noticeKept.compareAndSet(false, true)) {
            val store = appContext.getSharedPreferences(NOTICE_PREFS, Context.MODE_PRIVATE)
            holder.keepNotice(store.getBoolean(NOTICE_KEY, false)) { store.edit().putBoolean(NOTICE_KEY, it).apply() }
        }
        holder.startCheck(
            engineBundled = npuEngineBundled(),
            arm64 = "arm64-v8a" in Build.SUPPORTED_ABIS.orEmpty(),
            // A compiled NPU model for the chip, or a phone the CPU route takes.
            chipInTable = socModelInTable() || CpuCaptions.deviceRoute(appContext),
            starter = { work -> Thread(work, "npu-hardware-check").apply { isDaemon = true }.start() },
            check = { runNpuHardwareCheck(appContext) },
        )
    }

    /** Asks again: the CPU route's self-test needs the model, which has just arrived. */
    fun recheck(context: Context) {
        holder.allowRecheck()
        startCheck(context)
    }

    private const val NOTICE_PREFS = "captions_notice"
    private const val NOTICE_KEY = "benchmark_not_passed"
    private const val MAX_RECHECKS = 3
    private const val RECHECK_AFTER_MS = 5 * 60_000L

    private fun socModelInTable(): Boolean {
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        return soc != null && NpuModelPacks.forChip(soc) != null
    }

    /** A build without the NPU engine is known unsupported at once; the rest start unknown. */
    internal fun initialState(engineBundled: Boolean): State =
        if (engineBundled) State.UNKNOWN else State.UNSUPPORTED

    /**
     * The pure state machine behind [LiveCaptionsSupport], JVM-testable
     * without Android facts: transitions, double-start guard and the
     * cheap-gate short circuits live here.
     */
    class Holder(initial: State) {
        private val _state = MutableStateFlow(initial)
        val state: StateFlow<State> = _state.asStateFlow()
        private val started = AtomicBoolean(false)
        private val _benchmarkNotPassed = MutableStateFlow(false)
        val benchmarkNotPassed: StateFlow<Boolean> = _benchmarkNotPassed.asStateFlow()

        @Volatile
        private var saveNotice: (Boolean) -> Unit = {}

        /** [pending] is what an earlier run of the app left unseen; [save] stores each change. */
        fun keepNotice(pending: Boolean, save: (Boolean) -> Unit) {
            saveNotice = save
            if (pending) _benchmarkNotPassed.value = true
        }

        fun reportBenchmarkNotPassed() = setNotice(true)

        fun benchmarkNoticeSeen() = setNotice(false)

        private fun setNotice(pending: Boolean) {
            if (_benchmarkNotPassed.value == pending) return
            _benchmarkNotPassed.value = pending
            saveNotice(pending)
        }

        fun supported(): Boolean = _state.value == State.SUPPORTED

        /** The next [startCheck] runs its check again; the state stays until then. */
        fun allowRecheck() = started.set(false)

        fun publish(next: State) {
            _state.value = next
            if (next == State.SUPPORTED) benchmarkNoticeSeen()
        }

        /**
         * Known-unsupported facts publish [State.UNSUPPORTED] at once
         * and never invoke [check] (no probe thread, no native load).
         * Otherwise [check] runs via [starter] exactly once and its
         * verdict is published; the state stays as it was (unknown)
         * until then.
         */
        fun startCheck(
            engineBundled: Boolean,
            arm64: Boolean,
            chipInTable: Boolean,
            starter: (() -> Unit) -> Unit,
            check: () -> State,
        ) {
            if (!engineBundled || !arm64 || !chipInTable) {
                publish(State.UNSUPPORTED)
                return
            }
            if (!started.compareAndSet(false, true)) return
            // A check that broke proves nothing: stay unknown, so the stored choice is kept.
            starter { publish(runCatching { check() }.getOrDefault(State.UNKNOWN)) }
        }
    }
}
