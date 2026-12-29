package org.evensteven.phone.service

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.File
import org.evensteven.phone.service.filetranscription.FileTranscript
import org.evensteven.phone.service.npucaption.NpuCpuAbility
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * Voicemail transcription on the phone's own processor, in its own process (:speech), not
 * exported (#1471). It answers one WAV file at a time over Messenger (same FILE protocol as the
 * NPU service). Android destroys the service after each file, when the app unbinds; the model
 * stays in the process, which ends itself 5 s after the last file and so gives the memory back. A native crash here kills only this process, never the
 * app.
 */
class SpeechTranscriptionService : Service() {

    private val handlerThread = HandlerThread("speech-service-main")
    private lateinit var handler: Handler
    private val messenger: Messenger by lazy { Messenger(handler) }

    override fun onCreate() {
        super.onCreate()
        handlerThread.start()
        handler = Handler(handlerThread.looper, ::onMessage)
        Log.i(TAG, "speech service created")
    }

    // Binding and the end of the process both run on the main thread: no file is cut off.
    override fun onBind(intent: Intent?): IBinder {
        main.removeCallbacks(end)
        return messenger.binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        main.removeCallbacks(end)
        main.postDelayed(end, STOP_AFTER_MS)
        return false
    }

    override fun onDestroy() {
        handlerThread.quitSafely()
        super.onDestroy()
    }

    private fun onMessage(msg: Message): Boolean {
        val data: Bundle = msg.data ?: Bundle.EMPTY
        val sessionId = data.getInt(NpuProtocol.KEY_SESSION, -1)
        when (msg.what) {
            NpuProtocol.MSG_FILE -> {
                val path = data.getString(NpuProtocol.KEY_PATH)
                if (path == null) {
                    reply(msg.replyTo, sessionId, NpuProtocol.FILE_FAILED)
                } else {
                    val answer = runCatching { transcribe(File(path)) }
                        .getOrElse { e ->
                            Log.w(TAG, "speech transcribe failed ${e.javaClass.simpleName}")
                            CpuPieceResult.Failed(FileTranscript.Reason.ENGINE)
                        }
                    replyResult(msg.replyTo, sessionId, answer)
                }
            }
        }
        return true
    }

    /** One WAV file/piece -> result. */
    private fun transcribe(wav: File): CpuPieceResult = synchronized(Companion) {
        val app = applicationContext
        val pack = NpuModelPacks.parakeetCpu()
            ?: return@synchronized CpuPieceResult.Failed(FileTranscript.Reason.ENGINE)
        // The service is a plain engine; the client owns ability/cheap-facts decisions.
        if (!NpuCpuAbility.modelReady(app, pack)) {
            return@synchronized CpuPieceResult.Failed(FileTranscript.Reason.MODEL_MISSING)
        }
        val eng = engine ?: CpuTranscriber(app).also { engine = it }
        if (!eng.isLoaded() && !eng.load()) {
            return@synchronized CpuPieceResult.Failed(FileTranscript.Reason.ENGINE)
        }
        val started = SystemClock.elapsedRealtime()
        eng.transcribe(wav).also { workMs = SystemClock.elapsedRealtime() - started }
    }

    private fun replyResult(target: Messenger?, sessionId: Int, answer: CpuPieceResult) {
        when (answer) {
            is CpuPieceResult.Ok -> reply(target, sessionId, NpuProtocol.FILE_TEXT) {
                putString(NpuProtocol.KEY_TEXT, answer.piece.text)
                putStringArray(NpuProtocol.KEY_TOKENS, answer.piece.tokens.toTypedArray())
                putFloatArray(NpuProtocol.KEY_TIMES, answer.piece.timestamps.toFloatArray())
            }
            CpuPieceResult.NoSpeech -> reply(target, sessionId, NpuProtocol.FILE_TEXT) {
                putString(NpuProtocol.KEY_TEXT, "")
                putStringArray(NpuProtocol.KEY_TOKENS, emptyArray())
                putFloatArray(NpuProtocol.KEY_TIMES, FloatArray(0))
            }
            is CpuPieceResult.Failed -> {
                val code = when (answer.reason) {
                    FileTranscript.Reason.BUSY -> NpuProtocol.FILE_BUSY
                    FileTranscript.Reason.MODEL_MISSING, FileTranscript.Reason.UNSUPPORTED ->
                        NpuProtocol.FILE_NOT_ALLOWED
                    FileTranscript.Reason.BAD_AUDIO, FileTranscript.Reason.ENGINE ->
                        NpuProtocol.FILE_FAILED
                }
                reply(target, sessionId, code)
            }
        }
    }

    private var workMs = 0L

    private fun reply(target: Messenger?, sessionId: Int, result: Int, fill: Bundle.() -> Unit = {}) {
        val replyTo = target ?: return
        val message = Message.obtain().apply {
            what = NpuProtocol.MSG_FILE_RESULT
            data = Bundle().apply {
                putInt(NpuProtocol.KEY_SESSION, sessionId)
                putInt(NpuProtocol.KEY_REASON, result)
                putLong(NpuProtocol.KEY_WORK_MS, workMs)
                fill()
            }
        }
        runCatching { replyTo.send(message) }
    }

    private companion object {
        const val TAG = "SpeechTranscriptionService"
        /** Shorter than the 10 s after which Android freezes an unused process, timers included. */
        const val STOP_AFTER_MS = 5_000L

        /** The loaded model, kept for the next file. */
        var engine: CpuTranscriber? = null
        val main = Handler(Looper.getMainLooper())
        val end = Runnable {
            Log.i(TAG, "speech process ends")
            Process.killProcess(Process.myPid())
        }
    }
}
