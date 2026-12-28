package org.evensteven.phone.service.npu

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.security.MessageDigest
import java.util.UUID
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.NpuProtocol
import org.evensteven.phone.service.NpuSession
import org.evensteven.phone.service.PhoneHeat
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.service.npucaption.CaptionBackend
import org.evensteven.phone.service.npucaption.CpuCaptions
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * The device implementation of [NpuCaptionsCheck] (#834). The primary
 * constructor takes every platform fact as a provider so the gate order and
 * the fingerprint+versionCode caching are JVM-testable; the secondary
 * constructor wires the real Android facts.
 *
 * Gate order for [result]: arm64, chip table ([Build.SOC_MODEL] only
 * selects the row), model files at pinned sizes, then the remembered
 * `:npu` probe verdict, then a fresh binder probe that opens and closes
 * a throwaway session in the `:npu` process (a following real session
 * inside the 60 s idle window reuses the recognizer it loaded).
 * [hardwareResult] runs the same gates minus the model files, with the
 * driver-only hardware probe instead of the recognizer-opening one.
 * If the `:npu` process dies loading the driver, this process only sees
 * a dead binder: the outcome is [BackendProbeOutcome.DRIVER_DIED],
 * and remembered as unsupported if it happens again after a later app start.
 * The app itself never crashes from probing.
 */
class DeviceNpuCaptionsCheck(
    private val supportedAbis: () -> Collection<String>,
    private val socModel: () -> String?,
    private val fingerprint: () -> String,
    private val versionCode: () -> Int,
    private val modelPresent: (NpuChipModels.CompiledModel) -> Boolean,
    private val backendProbe: () -> BackendProbeOutcome,
    private val cache: NpuSupportCache,
    private val log: (String) -> Unit = {},
    private val hardwareProbe: () -> BackendProbeOutcome = backendProbe,
    /** Differs after every start of the app process. */
    private val appStart: () -> String = { APP_START },
    /** Experimental CPU route (#834): a capable phone without an NPU model. */
    private val cpuRoute: () -> Boolean = { false },
    private val selfTest: () -> SelfTestAnswer = { SelfTestAnswer(backendProbe()) },
    /** A hot phone is throttled: its self-test would say nothing about it. */
    private val tooHot: () -> Boolean = { false },
    /** Which installed build, model and test a remembered answer belongs to; a change asks again (#1543). */
    private val subject: () -> String = { "" },
    /** The speed test was run just now and gave a "no": the user is told, never left to guess. */
    private val onNotPassed: () -> Unit = {},
    /** The speed test could not be run now (heat, a call): it is due again later. */
    private val onNotMeasured: () -> Unit = {},
    private val nowMs: () -> Long = System::currentTimeMillis,
) : NpuCaptionsCheck {

    /** [load] is what the speed test measured, null when it measured nothing. */
    data class SelfTestAnswer(val outcome: BackendProbeOutcome, val load: Double? = null)

    /** Outcome of one `:npu` binder probe, before it becomes a [NpuCaptionsCheck.Result]. */
    enum class BackendProbeOutcome {
        OPENED,
        DRIVER_DIED,
        BIND_FAILED,
        OPEN_FAILED,
        TIMED_OUT,
        TOO_SLOW,
    }

    constructor(
        context: Context,
        log: (String) -> Unit = { Log.i(TAG, it) },
    ) : this(
        supportedAbis = { Build.SUPPORTED_ABIS?.toList().orEmpty() },
        // SOC_MODEL exists from API 31; below it there is no row to select.
        socModel = {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null
        },
        fingerprint = { Build.FINGERPRINT.orEmpty() },
        versionCode = { androidVersionCode(context.applicationContext) },
        modelPresent = { compiled ->
            NpuModelFiles(context.applicationContext.filesDir)
                .presentFor(compiled.dirName, compiled.modelFiles)
        },
        backendProbe = { probeNpuBackend(context.applicationContext, log) },
        cache = SharedPreferencesNpuSupportCache(context.applicationContext),
        hardwareProbe = { probeNpuHardware(context.applicationContext, log) },
        log = log,
        cpuRoute = { CpuCaptions.deviceRoute(context.applicationContext) },
        selfTest = { probeSelfTest(context.applicationContext, log) },
        tooHot = { PhoneHeat(context.applicationContext).hot() },
        // The install time, because lab builds share one version code.
        subject = { "${installedAt(context.applicationContext)}|" + SpeechSpeedTest.subject(NpuModelPacks.selected()) },
        onNotPassed = LiveCaptionsSupport::reportBenchmarkNotPassed,
        onNotMeasured = { LiveCaptionsSupport.recheckLater(context.applicationContext) },
    )

    override fun result(): NpuCaptionsCheck.Result {
        cheapGateFailure()?.let { return it }
        // CPU route: only a phone that passed its self-test. The test itself is
        // never run from here, which is on the way into a call.
        if (onCpu()) {
            val tested = remembered(SELF_TEST)
                ?: return unsupported(NpuCaptionsCheck.Reason.NOT_TESTED).copy(confirmed = false)
            if (tested is NpuCaptionsCheck.Result.Unsupported) return tested
        }
        val compiled = compiled()
            ?: return unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP)
        if (!runCatching { modelPresent(compiled) }.getOrElse { false }) {
            return unsupported(NpuCaptionsCheck.Reason.MODEL_FILES_MISSING)
        }
        return probedVerdict(MODEL, backendProbe)
    }

    override fun hardwareResult(): NpuCaptionsCheck.Result {
        cheapGateFailure()?.let { return it }
        if (!onCpu()) return probedVerdict(HARDWARE, hardwareProbe)
        remembered(SELF_TEST)?.let { return it }
        // Without the model there is nothing to measure yet: offer the download.
        val present = runCatching { modelPresent(NpuChipModels.CPU) }.getOrElse { false }
        if (!present) return NpuCaptionsCheck.Result.Supported
        if (runCatching { tooHot() }.getOrDefault(true)) {
            onNotMeasured()
            return NpuCaptionsCheck.Result.Supported
        }
        val measured = probedVerdict(SELF_TEST) {
            val answer = selfTest()
            answer.load?.let { cache.putSpeed(keyOf(SELF_TEST), SpeedRecord(it, SpeechSpeedTest.MAX_LOAD, nowMs())) }
            if (answer.outcome == BackendProbeOutcome.TOO_SLOW && firstNarrowMiss(answer.load)) {
                BackendProbeOutcome.TIMED_OUT
            } else {
                if (answer.outcome in NOT_PASSED) onNotPassed()
                answer.outcome
            }
        }
        // Not measured (a call came first, no answer in time, one narrow miss) is no reason to
        // take the switch away: nothing is remembered and it is asked again.
        val notMeasured = measured is NpuCaptionsCheck.Result.Unsupported &&
            measured.reason == NpuCaptionsCheck.Reason.PROBE_TIMEOUT
        if (!notMeasured) return measured
        onNotMeasured()
        return NpuCaptionsCheck.Result.Supported
    }

    /** Other work on the phone may explain a narrow miss: it is no result the first time, and tested again. */
    private fun firstNarrowMiss(load: Double?): Boolean {
        if (load == null || SpeechSpeedTest.clearlyTooSlow(load)) return false
        val key = keyOf(SELF_TEST)
        if (cache.firstFailure(key) != null) return false
        cache.putFirstFailure(key, appStart())
        return true
    }

    private fun onCpu(): Boolean = NpuChipModels.forSocModel(socModel()) == null && cpuRoute()

    private fun compiled(): NpuChipModels.CompiledModel? =
        NpuChipModels.forSocModel(socModel()) ?: NpuChipModels.CPU.takeIf { cpuRoute() }

    private fun remembered(question: String): NpuCaptionsCheck.Result? =
        cache.get(keyOf(question))

    /** The stored result of the speed test for this phone, app version and model. */
    fun measuredSpeed(): SpeedRecord? = cache.speed(keyOf(SELF_TEST))

    /** The driver question is about the phone alone; the other two are also about the model. */
    private fun keyOf(question: String): String =
        cacheKey(question, fingerprint(), versionCode(), if (question == HARDWARE) "" else subject())

    /** The cheap gates both questions share; null when they pass. */
    private fun cheapGateFailure(): NpuCaptionsCheck.Result.Unsupported? = when {
        "arm64-v8a" !in supportedAbis() ->
            unsupported(NpuCaptionsCheck.Reason.NOT_ARM64)
        compiled() == null ->
            unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP)
        else -> null
    }

    /** The remembered or fresh answer to one [question]. */
    private fun probedVerdict(question: String, probe: () -> BackendProbeOutcome): NpuCaptionsCheck.Result {
        val key = keyOf(question)
        cache.get(key)?.let { cached ->
            log("npu support cached=${cachedCategory(cached)}")
            return cached
        }
        val outcome = runCatching { probe() }.getOrElse { error ->
            // A probe that throws in this process is a failed probe, never a
            // crash of the caller. The category is the exception class only.
            log("npu probe failed category=${error.javaClass.simpleName}")
            BackendProbeOutcome.OPEN_FAILED
        }
        val verdict = when (outcome) {
            BackendProbeOutcome.OPENED -> NpuCaptionsCheck.Result.Supported
            BackendProbeOutcome.DRIVER_DIED ->
                unsupported(NpuCaptionsCheck.Reason.DRIVER_UNAVAILABLE)
            BackendProbeOutcome.TIMED_OUT, BackendProbeOutcome.BIND_FAILED ->
                unsupported(NpuCaptionsCheck.Reason.PROBE_TIMEOUT)
            BackendProbeOutcome.OPEN_FAILED ->
                unsupported(NpuCaptionsCheck.Reason.BACKEND_OPEN_FAILED)
            BackendProbeOutcome.TOO_SLOW -> unsupported(NpuCaptionsCheck.Reason.TOO_SLOW)
        }
        // Remembered per question, fingerprint and versionCode. No answer (a
        // busy phone) proves nothing and is asked again next time.
        val answered = outcome != BackendProbeOutcome.TIMED_OUT && outcome != BackendProbeOutcome.BIND_FAILED
        // A measured time is proof at once; the other failures may have been bad luck.
        val proof = outcome == BackendProbeOutcome.TOO_SLOW
        if (answered && !proof && verdict is NpuCaptionsCheck.Result.Unsupported && !failedAtAnEarlierStart(key)) {
            log("npu support probed=${cachedCategory(verdict)} unconfirmed")
            return verdict.copy(confirmed = false)
        }
        if (answered) runCatching { cache.put(key, verdict) }
        log("npu support probed=${cachedCategory(verdict)}")
        return verdict
    }

    /** True when the probe also failed after an earlier start of the app; the first failure is only noted. */
    private fun failedAtAnEarlierStart(key: String): Boolean = runCatching {
        val now = appStart()
        val first = cache.firstFailure(key)
        if (first == null) cache.putFirstFailure(key, now)
        first != null && first != now
    }.getOrDefault(false)

    private fun unsupported(reason: NpuCaptionsCheck.Reason): NpuCaptionsCheck.Result.Unsupported =
        NpuCaptionsCheck.Result.Unsupported(reason)

    private fun cachedCategory(result: NpuCaptionsCheck.Result): String = when (result) {
        NpuCaptionsCheck.Result.Supported -> "supported"
        is NpuCaptionsCheck.Result.Unsupported -> result.reason.token
    }

    companion object {
        private const val TAG = "NpuCaptionsCheck"

        /** Loading the model plus [SpeechSpeedTest.ROUNDS] rounds of the clip; a slow phone gives up in the first. */
        private const val SELF_TEST_TIMEOUT_MS = 100_000L

        /** The two questions and their separate memories: can the chip do it, does the model open. */
        const val HARDWARE = "hardware"
        const val MODEL = "model"
        const val SELF_TEST = "cpu_self_test"

        /** Too slow, or the engine did not work. Being cut off is neither: that is asked again. */
        private val NOT_PASSED = setOf(BackendProbeOutcome.TOO_SLOW, BackendProbeOutcome.OPEN_FAILED)

        private val APP_START: String = UUID.randomUUID().toString()

        /** Memory key of one question: fingerprint + versionCode (+ build, model and test), hashed for prefs. */
        fun cacheKey(question: String, fingerprint: String, versionCode: Int, subject: String = ""): String {
            val raw = "$fingerprint|$versionCode" + if (subject.isEmpty()) "" else "|$subject"
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return "npu_${question}_" + digest.joinToString("") { "%02x".format(it) }
        }

        private fun installedAt(context: Context): Long = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(0L)

        private fun androidVersionCode(context: Context): Int = runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                info.versionCode
            }
        }.getOrDefault(0)

        /**
         * One throwaway binder session against the `:npu` service: VERSION,
         * CAN_RUN and OPEN inside the probe budget. Runs on the caller's
         * (background) thread; the session's own sender/callback threads do
         * the binder work. A dead `:npu` process surfaces only as
         * [NpuSession.binderDead].
         */
        private fun probeNpuBackend(context: Context, log: (String) -> Unit): BackendProbeOutcome =
            runBinderProbe(context, log) { session, deadline -> session.handshake(deadline) }

        /**
         * The hardware-only probe: VERSION plus the driver-load probe in
         * the `:npu` process, no CAN_RUN/OPEN, so no model files are
         * needed for a "supported" verdict.
         */
        private fun probeNpuHardware(context: Context, log: (String) -> Unit): BackendProbeOutcome =
            runBinderProbe(context, log) { session, deadline -> session.handshakeHardware(deadline) }

        /** CPU route: the service times itself on the speech clip and says whether it keeps up. */
        private fun probeSelfTest(context: Context, log: (String) -> Unit): SelfTestAnswer {
            val policy = NpuRetryPolicy(SystemClock::elapsedRealtime, SELF_TEST_TIMEOUT_MS)
            val session = NpuSession(context, policy, log)
            val deadlineMs = SystemClock.elapsedRealtime() + SELF_TEST_TIMEOUT_MS
            val verdict = try {
                if (session.bind()) session.selfTest(deadlineMs) else null
            } catch (e: Exception) {
                log("npu self test failed category=${e.javaClass.simpleName}")
                null
            }
            val outcome = when {
                session.binderDead -> BackendProbeOutcome.DRIVER_DIED
                verdict == NpuProtocol.SELF_TEST_PASSED -> BackendProbeOutcome.OPENED
                verdict == NpuProtocol.SELF_TEST_TOO_SLOW -> BackendProbeOutcome.TOO_SLOW
                verdict == NpuProtocol.SELF_TEST_FAILED -> BackendProbeOutcome.OPEN_FAILED
                // Not run (a call came first) or no answer in time: asked again later.
                else -> BackendProbeOutcome.TIMED_OUT
            }
            runCatching { session.close() }
            return SelfTestAnswer(outcome, session.selfTestLoad)
        }

        private fun runBinderProbe(
            context: Context,
            log: (String) -> Unit,
            handshake: (NpuSession, Long) -> Boolean,
        ): BackendProbeOutcome {
            val loadTimeoutMs =
                if (NpuModelPacks.selected().backend == CaptionBackend.CPU) CpuCaptions.LOAD_TIMEOUT_MS
                else NpuRetryPolicy.PROBE_LOAD_TIMEOUT_MS
            val policy = NpuRetryPolicy(SystemClock::elapsedRealtime, loadTimeoutMs)
            policy.beginProbe()
            val session = NpuSession(context, policy, log)
            val startedMs = SystemClock.elapsedRealtime()
            val deadlineMs = startedMs + loadTimeoutMs
            var bound = false
            val opened = try {
                bound = session.bind()
                bound && handshake(session, deadlineMs)
            } catch (e: Exception) {
                log("npu probe failed category=${e.javaClass.simpleName}")
                false
            }
            val outcome = when {
                opened -> {
                    policy.markReady()
                    BackendProbeOutcome.OPENED
                }
                session.binderDead -> BackendProbeOutcome.DRIVER_DIED
                !bound -> BackendProbeOutcome.BIND_FAILED
                SystemClock.elapsedRealtime() - startedMs >= loadTimeoutMs ->
                    BackendProbeOutcome.TIMED_OUT
                else -> BackendProbeOutcome.OPEN_FAILED
            }
            // CLOSE (when opened) frees the service's one active session; the
            // recognizer itself stays for the 60 s idle window.
            runCatching { session.close() }
            return outcome
        }
    }
}

/** [NpuSupportCache] over preferences: `S` supported, `U:<reason>` unsupported. */
class SharedPreferencesNpuSupportCache(context: Context) : NpuSupportCache {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun get(key: String): NpuCaptionsCheck.Result? = when (val raw = prefs.getString(key, null)) {
        null -> null
        "S" -> NpuCaptionsCheck.Result.Supported
        else -> raw.removePrefix("U:")
            .let { token -> NpuCaptionsCheck.Reason.entries.firstOrNull { it.token == token } }
            ?.let { NpuCaptionsCheck.Result.Unsupported(it) }
    }

    override fun put(key: String, result: NpuCaptionsCheck.Result) {
        val raw = when (result) {
            NpuCaptionsCheck.Result.Supported -> "S"
            is NpuCaptionsCheck.Result.Unsupported -> "U:" + result.reason.token
        }
        prefs.edit().putString(key, raw).remove(key + FIRST_FAILURE).apply()
    }

    override fun firstFailure(key: String): String? = prefs.getString(key + FIRST_FAILURE, null)

    override fun putFirstFailure(key: String, appStart: String) {
        prefs.edit().putString(key + FIRST_FAILURE, appStart).apply()
    }

    override fun speed(key: String): SpeedRecord? = SpeedRecord.decode(prefs.getString(key + SPEED, null))

    override fun putSpeed(key: String, record: SpeedRecord) {
        prefs.edit().putString(key + SPEED, record.encode()).apply()
    }

    private companion object {
        const val PREFS_NAME = "npu_captions_support"
        const val FIRST_FAILURE = "_first_failure"
        const val SPEED = "_speed"
    }
}
