package org.evensteven.asrbench

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val UNPROVEN = "hardware not proven (the engine does not say where it runs)"
private const val FLUSH_MS = 10_000L

/** Feeds a clip into the write end of a pipe; a reader that hangs up ends the feed early. */
private fun feedPipe(clip: Clip, cap: Capture, write: ParcelFileDescriptor) {
    ParcelFileDescriptor.AutoCloseOutputStream(write).use { out ->
        try { clip.feed(cap) { from, n -> out.write(clip.bytes(from, n)) } }
        catch (e: IOException) { cap.error("reader closed the pipe: $e") }
    }
}

/** ML Kit GenAI speech recognition through AudioSource.fromPfd(STREAMING). */
class MlKitEngine(private val advanced: Boolean, private val download: Boolean) : Engine {
    override val hardware = UNPROVEN
    override val finalMeans = "last FinalTextResponse"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = SpeechRecognition.getClient(speechRecognizerOptions {
        locale = Locale.US
        preferredMode = if (advanced) SpeechRecognizerOptions.Mode.MODE_ADVANCED else SpeechRecognizerOptions.Mode.MODE_BASIC
    })

    override fun load(info: JSONObject) {
        // FeatureStatus: 0 UNAVAILABLE, 1 DOWNLOADABLE, 2 DOWNLOADING, 3 AVAILABLE
        fun status() = runBlocking { withTimeout(15_000) { client.checkStatus() } }
        var s = status(); info.put("checkStatus", s)
        if (s == 1 && download) {
            val log = JSONArray(); info.put("download", log)
            runBlocking { withTimeoutOrNull(300_000) { client.download().collect {
                when (it) {
                    is DownloadStatus.DownloadStarted -> log.put("started bytes=${it.bytesToDownload}")
                    is DownloadStatus.DownloadCompleted -> log.put("completed")
                    is DownloadStatus.DownloadFailed -> log.put("failed: ${it.e}")
                    else -> Unit
                }
            } } ?: log.put("stopped waiting after 300 s") }
            s = status(); info.put("checkStatusAfterDownload", s)
        }
        check(s == 3) { "checkStatus=$s, not AVAILABLE(3)" }
    }

    override fun run(clip: Clip, cap: Capture) {
        val (rd, wr) = ParcelFileDescriptor.createPipe()
        val source = AudioSource.fromPfd(rd, AudioSource.Mode.STREAMING)
        val job = scope.launch {
            try {
                client.startRecognition(speechRecognizerRequest { audioSource = source }).collect { r ->
                    when (r) {
                        is SpeechRecognizerResponse.PartialTextResponse -> cap.onPartial(r.text)
                        is SpeechRecognizerResponse.FinalTextResponse -> cap.onFinal(r.text)
                        is SpeechRecognizerResponse.ErrorResponse -> cap.error("ErrorResponse code=${r.e.errorCode} ${r.e}")
                        else -> Unit
                    }
                }
            } catch (e: GenAiException) { cap.error("flow code=${e.errorCode} $e") }
        }
        feedPipe(clip, cap, wr)
        runBlocking {
            if (withTimeoutOrNull(FLUSH_MS) { job.join() } == null) {
                cap.notes.put("flush", "no completion within $FLUSH_MS ms after end of audio; stopRecognition called")
                runCatching { withTimeout(3_000) { client.stopRecognition() } }.onFailure { cap.error("stopRecognition $it") }
                withTimeoutOrNull(2_000) { job.join() }
                job.cancel()
            }
        }
        runCatching { source.close() }
    }

    override fun close() = client.close()
}

/** Android's SpeechRecognizer fed from a pipe. [component] null = the system's on-device recognizer. */
class SystemEngine(private val ctx: Context, private val component: ComponentName?, private val download: Boolean) : Engine {
    override val hardware = UNPROVEN
    override val finalMeans = "last onSegmentResults/onResults"
    private val main = Handler(Looper.getMainLooper())
    private lateinit var sr: SpeechRecognizer

    private fun <T> onMain(f: () -> T): T {
        var r: Result<T>? = null; val l = CountDownLatch(1)
        main.post { r = runCatching(f); l.countDown() }
        check(l.await(10, TimeUnit.SECONDS)) { "main thread did not answer" }
        return r!!.getOrThrow()
    }

    private fun intent(pfd: ParcelFileDescriptor?) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        if (pfd != null) {
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pfd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, RATE)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
    }

    override fun load(info: JSONObject) {
        val available = SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)
        info.put("isOnDeviceRecognitionAvailable", available)
        info.put("component", component?.flattenToString() ?: "system on-device recognizer")
        check(component != null || available) { "isOnDeviceRecognitionAvailable=false" }
        sr = onMain {
            if (component == null) SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
            else SpeechRecognizer.createSpeechRecognizer(ctx, component)
        }
        val l = CountDownLatch(1); var missing = false
        onMain { sr.checkRecognitionSupport(intent(null), { it.run() }, object : RecognitionSupportCallback {
            override fun onSupportResult(s: RecognitionSupport) {
                fun en(x: List<String>) = JSONArray(x.filter { it.startsWith("en") })
                info.put("checkRecognitionSupport", JSONObject().put("installedOnDevice_en", en(s.installedOnDeviceLanguages))
                    .put("supportedOnDevice_en", en(s.supportedOnDeviceLanguages)).put("pendingOnDevice_en", en(s.pendingOnDeviceLanguages))
                    .put("online_count", s.onlineLanguages.size))
                missing = "en-US" !in s.installedOnDeviceLanguages && "en-US" in s.supportedOnDeviceLanguages
                l.countDown()
            }
            override fun onError(error: Int) { info.put("checkRecognitionSupport", "onError($error)"); l.countDown() }
        }) }
        if (!l.await(10, TimeUnit.SECONDS)) info.put("checkRecognitionSupport", "no answer within 10 s")
        if (missing && download) { onMain { sr.triggerModelDownload(intent(null)) }; info.put("triggerModelDownload", "asked; rerun later") }
    }

    override fun run(clip: Clip, cap: Capture) {
        val (rd, wr) = ParcelFileDescriptor.createPipe()
        val done = CountDownLatch(1)
        fun best(b: Bundle?) = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        onMain {
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onPartialResults(p: Bundle?) = cap.onPartial(best(p))
                override fun onSegmentResults(b: Bundle) = cap.onFinal(best(b))
                override fun onResults(b: Bundle?) { cap.onFinal(best(b)); done.countDown() }
                override fun onEndOfSegmentedSession() = done.countDown()
                override fun onError(error: Int) { cap.error("onError($error)"); done.countDown() }
                override fun onReadyForSpeech(p: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(v: Float) = Unit
                override fun onBufferReceived(b: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(t: Int, p: Bundle?) = Unit
            })
            sr.startListening(intent(rd))
        }
        feedPipe(clip, cap, wr)
        rd.close()
        if (!done.await(FLUSH_MS, TimeUnit.MILLISECONDS)) {
            cap.notes.put("flush", "no end within $FLUSH_MS ms after end of audio; cancelled")
            onMain { sr.cancel() }
        }
    }

    override fun close() { onMain { sr.destroy() } }
}
