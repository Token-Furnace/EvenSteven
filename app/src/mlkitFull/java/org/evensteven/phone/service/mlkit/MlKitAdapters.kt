package org.evensteven.phone.service.mlkit

import android.content.Context
import android.os.Looper
import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val TAG = "MlKitAsr"

/**
 * ML Kit adapter for one mode (#834, DESIGN-D 2-4): builds the SDK client,
 * hands `AudioSource.fromPfd(readFd, STREAMING)` the pipe read end and collects
 * the recognition flow into neutral [RecognitionEvent]s.
 *
 * Every direct Google type use in the recognition path lives here (and in
 * [MlKitStatusProbe]/[MlKitResponses]); the state machine stays in the core.
 */
class MlKitRecognitionSessionFactory(
    private val mode: MlKitMode,
    private val locale: Locale = Locale.US,
    private val scope: CoroutineScope,
) : RecognitionSessionFactory {

    override fun start(
        readEnd: LegPipeReadEnd,
        onEvent: (RecognitionEvent) -> Unit,
        onFlowEnded: () -> Unit,
    ): RecognitionSession {
        val pfd = (readEnd as? PfdReadEnd)?.pfd
            ?: throw IllegalArgumentException("ML Kit needs a PfdReadEnd, got ${readEnd.javaClass.simpleName}")
        val recognizer: SpeechRecognizer = SpeechRecognition.getClient(mode.options(locale))
        val audioSource = AudioSource.fromPfd(pfd, AudioSource.Mode.STREAMING)
        val request = speechRecognizerRequest { this.audioSource = audioSource }
        val closed = AtomicBoolean(false)
        val job = scope.launch(Dispatchers.IO) {
            try {
                recognizer.startRecognition(request).collect { response ->
                    onEvent(response.toRecognitionEvent())
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // A flow that threw instead of emitting ErrorResponse: keep the
                // category, never the transcript-adjacent payload.
                onEvent(
                    RecognitionEvent.Error(
                        category = "FLOW_FAILURE",
                        message = failure.message ?: failure.javaClass.simpleName,
                    ),
                )
            } finally {
                onFlowEnded()
            }
        }
        return object : RecognitionSession {
            override fun stop() {
                // stopRecognition() is suspending in the SDK: run it off-thread.
                scope.launch { runCatching { recognizer.stopRecognition() } }
            }

            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                job.cancel()
                // AudioSource owns the read end: closing it is closing the PFD.
                runCatching { audioSource.close() }
                    .onFailure { Log.w(TAG, "audioSource close category=${it.javaClass.simpleName}") }
                runCatching { recognizer.close() }
                    .onFailure { Log.w(TAG, "recognizer close category=${it.javaClass.simpleName}") }
            }
        }
    }
}

/** Blocking bridge for the SDK's suspending `checkStatus()` (#834). */
class MlKitStatusProbe(
    private val mode: MlKitMode,
    private val locale: Locale = Locale.US,
    private val timeoutMs: Long = 2_000L,
) {
    fun checkBlocking(): MlKitFeatureStatus {
        val recognizer = SpeechRecognition.getClient(mode.options(locale))
        return try {
            val status = runBlocking { withTimeout(timeoutMs) { recognizer.checkStatus() } }
            MlKitFeatureStatus.fromSdk(status)
        } catch (failure: Throwable) {
            Log.w(TAG, "checkStatus failed category=${failure.javaClass.simpleName}")
            MlKitFeatureStatus.UNKNOWN
        } finally {
            runCatching { recognizer.close() }
        }
    }
}

/** Explicit provisioning action (settings only): maps SDK DownloadStatus to neutral ones. */
class MlKitDownloader(
    private val mode: MlKitMode,
    private val locale: Locale = Locale.US,
) : MlKitModelDownloader {
    override fun download(): Flow<MlKitDownloadStatus> {
        val recognizer = SpeechRecognition.getClient(mode.options(locale))
        return recognizer.download().map { status ->
            when (status) {
                is DownloadStatus.DownloadStarted -> MlKitDownloadStatus.Started(status.bytesToDownload)
                is DownloadStatus.DownloadProgress -> MlKitDownloadStatus.Progress(status.totalBytesDownloaded)
                is DownloadStatus.DownloadCompleted -> MlKitDownloadStatus.Completed
                is DownloadStatus.DownloadFailed ->
                    MlKitDownloadStatus.Failed(status.e.message ?: "DownloadFailed")
                else -> MlKitDownloadStatus.Failed("unknown DownloadStatus")
            }
        }
    }
}

/** Mode -> SDK option mapping; keeps the enum comparison in one place. */
internal fun MlKitMode.options(locale: Locale): SpeechRecognizerOptions = speechRecognizerOptions {
    this.locale = locale
    preferredMode = when (this@options) {
        MlKitMode.BASIC -> SpeechRecognizerOptions.Mode.MODE_BASIC
        MlKitMode.ADVANCED -> SpeechRecognizerOptions.Mode.MODE_ADVANCED
    }
}

/** Device/package evidence for the structured error records (DESIGN-D 3). */
class MlKitDeviceInfo(private val context: Context) {
    fun speechServicesVersion(): String? = packageVersion("com.google.android.tts")

    fun aicoreVersion(): String? = packageVersion("com.google.android.aicore")

    /** Not obtainable from this artifact: the Nano model name API is not bundled here. */
    fun geminiNanoVersion(): String? = null

    private fun packageVersion(packageName: String): String? = runCatching {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull()
}

/** Debug sink: one JSON line per ML Kit error in an app-private file (no transcript text). */
class FileMlKitErrorSink(
    private val dir: java.io.File,
    private val deviceInfo: MlKitDeviceInfo? = null,
) : MlKitErrorSink {
    override fun record(record: MlKitErrorRecord) {
        val enriched = record.copy(
            aicoreVersion = record.aicoreVersion ?: deviceInfo?.aicoreVersion(),
            speechServicesVersion = record.speechServicesVersion ?: deviceInfo?.speechServicesVersion(),
            geminiNanoVersion = record.geminiNanoVersion ?: deviceInfo?.geminiNanoVersion(),
        )
        runCatching {
            dir.mkdirs()
            java.io.File(dir, "mlkit-errors.jsonl").appendText(enriched.toJsonLine() + "\n")
        }.onFailure { Log.w(TAG, "error record write category=${it.javaClass.simpleName}") }
    }
}

/** True when the current thread is the Android main thread. */
fun onAndroidMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

/** True only when the SDK can actually be used on this device (runtime, not build). */
fun mlKitRuntimeStatus(mode: MlKitMode): MlKitFeatureStatus =
    MlKitStatusProbe(mode).checkBlocking()
