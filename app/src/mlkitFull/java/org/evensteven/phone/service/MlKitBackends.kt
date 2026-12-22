package org.evensteven.phone.service

import android.content.Context
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.evensteven.phone.service.mlkit.FileMlKitErrorSink
import org.evensteven.phone.service.mlkit.MlKitDeviceInfo
import org.evensteven.phone.service.mlkit.MlKitMode
import org.evensteven.phone.service.mlkit.MlKitRecognitionSessionFactory
import org.evensteven.phone.service.mlkit.MlKitStatusProbe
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
): List<Transcriber> {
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
        )
    }
}

/** Whether this build carries the ML Kit ASR engine (honest settings availability). */
fun mlKitEngineBundled(): Boolean = true
