package org.evensteven.phone.service

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.evensteven.phone.data.CaptionsEngineStatus
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.mlkit.FileMlKitErrorSink
import org.evensteven.phone.service.mlkit.MlKitDeviceInfo
import org.evensteven.phone.service.mlkit.MlKitMode
import org.evensteven.phone.service.mlkit.MlKitRecognitionSessionFactory
import org.evensteven.phone.service.mlkit.MlKitStatusProbe
import org.evensteven.phone.service.mlkit.mlKitRuntimeStatus
import org.evensteven.phone.service.mlkit.MlKitTranscriberCore
import org.evensteven.phone.service.mlkit.PfdLegPipeFactory
import org.evensteven.phone.service.mlkit.onAndroidMainThread
import org.evensteven.phone.sip.CaptionSink
import org.evensteven.phone.sip.Transcriber
import org.evensteven.phone.sip.TranscriptionListener

/**
 * ML Kit backend catalog for `-PmlkitEngine` builds (#834): one
 * [MlKitTranscriberCore] per mode (BASIC, ADVANCED), each on the foundation
 * PULL contract. This file and its stub twin expose the same functions;
 * exactly one of them is on a build's source path, so a build without the
 * ML Kit artifact never references a Google type.
 */
fun mlKitBackends(
    context: Context,
    sink: CaptionSink,
    listener: TranscriptionListener,
    generation: () -> Long,
    /** #834 NPU gate: live captions only on phones with a supported NPU. */
    supported: () -> Boolean = LiveCaptionsSupport::supported,
): List<Transcriber> {
    if (!supported()) return emptyList()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val deviceInfo = MlKitDeviceInfo(context)
    val errorSink = FileMlKitErrorSink(File(context.filesDir, "captions-debug"), deviceInfo)
    return MlKitMode.entries.map { mode ->
        MlKitTranscriberCore(
            mode = mode,
            sink = sink,
            listener = listener,
            generation = generation,
            pipeFactory = PfdLegPipeFactory,
            sessionFactory = MlKitRecognitionSessionFactory(mode, Locale.US, scope),
            statusCheck = { MlKitStatusProbe(mode).checkBlocking() },
            onMainThread = ::onAndroidMainThread,
            probeScope = scope,
            deviceEvidence = {
                "speechServices=${deviceInfo.speechServicesVersion() ?: "unknown"}; " +
                    "aicore=${deviceInfo.aicoreVersion() ?: "unknown"}"
            },
            errorSink = errorSink,
            // The transcript counts call time on this clock, for every engine.
            nowMs = SystemClock::elapsedRealtime,
        )
    }
}

/** Whether this build carries the ML Kit ASR engine (honest settings availability). */
fun mlKitEngineBundled(): Boolean = true

/**
 * Runtime ML Kit availability per mode (#834): the blocking `checkStatus`
 * probe, so callers must run it off the main thread (settings opens it on
 * Dispatchers.IO only while the engine picker is visible).
 */
fun mlKitModeAvailability(): MlKitModeAvailability = MlKitModeAvailability(
    basic = CaptionsEngineStatus.fromCheckStatus(mlKitRuntimeStatus(MlKitMode.BASIC).sdkValue),
    advanced = CaptionsEngineStatus.fromCheckStatus(mlKitRuntimeStatus(MlKitMode.ADVANCED).sdkValue),
)
