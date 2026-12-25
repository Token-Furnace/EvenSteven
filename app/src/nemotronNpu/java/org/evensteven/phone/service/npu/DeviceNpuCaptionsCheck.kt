package org.evensteven.phone.service.npu

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.security.MessageDigest
import java.util.UUID
import org.evensteven.phone.service.NpuSession
import org.evensteven.phone.service.nemotron.NpuRetryPolicy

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
) : NpuCaptionsCheck {

    /** Outcome of one `:npu` binder probe, before it becomes a [NpuCaptionsCheck.Result]. */
    enum class BackendProbeOutcome {
        OPENED,
        DRIVER_DIED,
        BIND_FAILED,
        OPEN_FAILED,
        TIMED_OUT,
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
    )

    override fun result(): NpuCaptionsCheck.Result {
        cheapGateFailure()?.let { return it }
        val compiled = NpuChipModels.forSocModel(socModel())
            ?: return unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP)
        if (!runCatching { modelPresent(compiled) }.getOrElse { false }) {
            return unsupported(NpuCaptionsCheck.Reason.MODEL_FILES_MISSING)
        }
        return probedVerdict(MODEL, backendProbe)
    }

    override fun hardwareResult(): NpuCaptionsCheck.Result {
        cheapGateFailure()?.let { return it }
        return probedVerdict(HARDWARE, hardwareProbe)
    }

    /** The cheap gates both questions share; null when they pass. */
    private fun cheapGateFailure(): NpuCaptionsCheck.Result.Unsupported? = when {
        "arm64-v8a" !in supportedAbis() ->
            unsupported(NpuCaptionsCheck.Reason.NOT_ARM64)
        NpuChipModels.forSocModel(socModel()) == null ->
            unsupported(NpuCaptionsCheck.Reason.NO_COMPILED_MODEL_FOR_CHIP)
        else -> null
    }

    /** The remembered or fresh answer to one [question]. */
    private fun probedVerdict(question: String, probe: () -> BackendProbeOutcome): NpuCaptionsCheck.Result {
        val key = cacheKey(question, fingerprint(), versionCode())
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
        }
        // Remembered per question, fingerprint and versionCode. No answer (a
        // busy phone) proves nothing and is asked again next time.
        val answered = outcome != BackendProbeOutcome.TIMED_OUT && outcome != BackendProbeOutcome.BIND_FAILED
        if (answered && verdict is NpuCaptionsCheck.Result.Unsupported && !failedAtAnEarlierStart(key)) {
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

        /** The two questions and their separate memories: can the chip do it, does the model open. */
        const val HARDWARE = "hardware"
        const val MODEL = "model"

        private val APP_START: String = UUID.randomUUID().toString()

        /** Memory key of one question: fingerprint + versionCode, hashed for prefs. */
        fun cacheKey(question: String, fingerprint: String, versionCode: Int): String {
            val raw = "$fingerprint|$versionCode"
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            return "npu_${question}_" + digest.joinToString("") { "%02x".format(it) }
        }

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

        private fun runBinderProbe(
            context: Context,
            log: (String) -> Unit,
            handshake: (NpuSession, Long) -> Boolean,
        ): BackendProbeOutcome {
            val policy = NpuRetryPolicy(SystemClock::elapsedRealtime)
            policy.beginProbe()
            val session = NpuSession(context, policy, log)
            val startedMs = SystemClock.elapsedRealtime()
            val deadlineMs = startedMs + NpuRetryPolicy.PROBE_LOAD_TIMEOUT_MS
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
                SystemClock.elapsedRealtime() - startedMs >= NpuRetryPolicy.PROBE_LOAD_TIMEOUT_MS ->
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

    private companion object {
        const val PREFS_NAME = "npu_captions_support"
        const val FIRST_FAILURE = "_first_failure"
    }
}
