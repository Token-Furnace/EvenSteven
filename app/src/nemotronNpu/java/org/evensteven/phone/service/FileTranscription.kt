package org.evensteven.phone.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import java.io.File
import org.evensteven.phone.service.filetranscription.FileTranscript
import org.evensteven.phone.service.filetranscription.precheckFile
import org.evensteven.phone.service.filetranscription.timedWords
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.service.npucaption.NpuCaptionLeaseGuard
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * Turns a 16-bit PCM WAV file in this app's storage into text on the phone
 * (#834, for voicemail). Blocking: never on the main thread. [callActive] is
 * asked first, and a call whose captions start meanwhile takes the engine
 * within one chunk ([FileTranscript.Reason.BUSY]). Silence answers
 * [FileTranscript.NoSpeech] without loading the model. Nothing is stored or
 * logged.
 */
fun transcribeFile(context: Context, wav: File, callActive: () -> Boolean): FileTranscript {
    val app = context.applicationContext
    val pack = NpuModelPacks.selected()
    precheckFile(
        wav = wav,
        supported = LiveCaptionsSupport.supported(),
        modelReady = NpuCaptionModel.mayLoad(app, pack),
        callActive = callActive(),
        hot = PhoneHeat(app).hot(),
    )?.let { return it }

    // Settings cannot remove the model while this runs.
    val lease = NpuCaptionLeaseGuard(pack.id)
    lease.acquireOnce()
    val session = NpuSession(app, NpuRetryPolicy(SystemClock::elapsedRealtime)) { Log.i(TAG, it) }
    try {
        // Twice real time on top of the model load is far slower than any phone that passed the gate.
        val budgetMs = LOAD_BUDGET_MS + wav.length() / 16L * 2
        val answer = if (session.bind()) {
            session.transcribe(wav.absolutePath, SystemClock.elapsedRealtime() + budgetMs)
        } else {
            null
        }
        return when (answer?.result) {
            NpuProtocol.FILE_TEXT ->
                answer.text.trim().takeIf { it.isNotEmpty() }
                    ?.let { FileTranscript.Text(it, timedWords(answer.tokens, answer.seconds)) }
                    ?: FileTranscript.NoSpeech
            NpuProtocol.FILE_BUSY -> FileTranscript.Failed(FileTranscript.Reason.BUSY)
            NpuProtocol.FILE_NOT_ALLOWED -> FileTranscript.Failed(FileTranscript.Reason.MODEL_MISSING)
            else -> FileTranscript.Failed(FileTranscript.Reason.ENGINE)
        }
    } finally {
        session.close()
        lease.releaseOnce()
    }
}

private const val TAG = "FileTranscription"
private const val LOAD_BUDGET_MS = 60_000L
