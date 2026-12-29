package org.evensteven.phone.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import java.io.Closeable
import java.io.File
import java.io.IOException
import org.evensteven.phone.service.filetranscription.FileTranscript
import org.evensteven.phone.service.filetranscription.TimedWord
import org.evensteven.phone.service.filetranscription.WavAudio
import org.evensteven.phone.service.filetranscription.cutIntoPieces
import org.evensteven.phone.service.filetranscription.precheckFile
import org.evensteven.phone.service.filetranscription.timedWords
import org.evensteven.phone.service.filetranscription.writeWav
import org.evensteven.phone.service.nemotron.NpuRetryPolicy
import org.evensteven.phone.service.npucaption.NpuCaptionLeaseGuard
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.npucaption.NpuCpuAbility
import org.evensteven.phone.service.npucaption.NpuModelPack
import org.evensteven.phone.service.npucaption.CpuAbility
import org.evensteven.phone.service.npucaption.NpuModelPacks

/**
 * Turns a 16-bit PCM WAV file in this app's storage into text on this phone
 * (#834, #1471, for voicemail). Blocking: never on the main thread. [callActive] is
 * asked first, and a call whose captions start meanwhile takes the engine
 * within one chunk ([FileTranscript.Reason.BUSY]). Silence answers
 * [FileTranscript.NoSpeech] without loading the model. Nothing is stored or
 * logged.
 *
 * The engine is chosen per file: NPU when supported and its model is there, else the
 * CPU model when it is there and this phone is able (#1471); otherwise UNSUPPORTED or
 * MODEL_MISSING as today. A message is transcribed once per engine ([VoicemailTranscripts]
 * keys its text by id + RECIPE).
 */
fun transcribeFile(context: Context, wav: File, callActive: () -> Boolean): FileTranscript {
    val app = context.applicationContext
    // 1. NPU when supported and its model is there.
    val npuPack = NpuModelPacks.selected()
    if (LiveCaptionsSupport.supported() && NpuCaptionModel.mayLoad(app, npuPack)) {
        return npuTranscribe(app, wav, callActive, npuPack)
    }
    // 2. The CPU model when it is there and this phone is able; measured, never guessed.
    val cpuPack = NpuModelPacks.parakeetCpu()
        ?: return FileTranscript.Failed(FileTranscript.Reason.MODEL_MISSING)
    if (!NpuCpuAbility.cheapFacts(app)) return FileTranscript.Failed(FileTranscript.Reason.UNSUPPORTED)
    val ability = NpuCpuAbility.load(app, cpuPack)
    if (!ability.able) return FileTranscript.Failed(FileTranscript.Reason.UNSUPPORTED)
    precheckFile(
        wav = wav,
        supported = true,
        modelReady = NpuCpuAbility.modelReady(app, cpuPack),
        callActive = callActive(),
        hot = PhoneHeat(app).hot(),
    )?.let { return it }
    return cpuTranscribe(app, wav, callActive, cpuPack, ability)
}

/**
 * Keeps the speech service that [transcribeFile] uses bound until closed, and with it the loaded
 * model. Without it the service ends after each file, and every message loads the model again.
 */
fun holdSpeechEngine(context: Context): Closeable {
    val app = context.applicationContext
    val npu = LiveCaptionsSupport.supported() && NpuCaptionModel.mayLoad(app, NpuModelPacks.selected())
    val service = if (npu) NpuProtocol.SERVICE_CLASS else NpuProtocol.SPEECH_SERVICE_CLASS
    val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = Unit
        override fun onServiceDisconnected(name: ComponentName?) = Unit
    }
    runCatching {
        app.bindService(Intent().setComponent(ComponentName(app.packageName, service)), connection, Context.BIND_AUTO_CREATE)
    }
    return Closeable { runCatching { app.unbindService(connection) } }
}

/** NPU engine, unchanged (#834). */
private fun npuTranscribe(
    app: Context,
    wav: File,
    callActive: () -> Boolean,
    pack: NpuModelPack,
): FileTranscript {
    // Settings cannot remove the model while this runs.
    val lease = NpuCaptionLeaseGuard(pack.id)
    lease.acquireOnce()
    val session = NpuSession(app, NpuRetryPolicy(SystemClock::elapsedRealtime), { Log.i(TAG, it) }, NpuProtocol.SERVICE_CLASS)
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

/**
 * CPU engine (#1471): binds to the :speech process over Messenger and sends pieces there.
 * Binder death or no answer within the time limit = ENGINE and one strike. A call that becomes
 * active between pieces stops the work with BUSY and is no strike. Audio seconds come from the
 * WAV (samples / rate), not from file length with a fixed rate.
 */
private fun cpuTranscribe(
    app: Context,
    wav: File,
    callActive: () -> Boolean,
    pack: NpuModelPack,
    ability: CpuAbility,
): FileTranscript {
    val audio = WavAudio.read(wav) ?: return FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)
    val audioSeconds = audio.samples.size.toDouble() / audio.rateHz.toDouble()
    if (audioSeconds <= 0.0) return FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)

    val pieces = cutIntoPieces(audio.samples, audio.rateHz, MAX_PIECE_SECONDS)
    val tempDir = File(app.cacheDir, "speech-pieces").apply { mkdirs() }
    var workMs = 0L
    // Turning voicemail off cannot remove the model while this runs.
    val lease = NpuCaptionLeaseGuard(pack.id)
    lease.acquireOnce()
    try {
        val texts = mutableListOf<String>()
        val words = mutableListOf<TimedWord>()
        var offsetMs = 0L
        var pieceIndex = 0
        for (piece in pieces) {
            if (callActive()) {
                // A call stops the work between pieces; not a strike.
                return FileTranscript.Failed(FileTranscript.Reason.BUSY)
            }
            val pieceFile = File(tempDir, "piece-$pieceIndex.wav")
            pieceIndex++
            writeWav(pieceFile, piece, audio.rateHz)
            val pieceSeconds = piece.size.toDouble() / audio.rateHz.toDouble()
            val budgetMs = LOAD_BUDGET_MS + (pieceSeconds * 2000.0).toLong()
            val session = NpuSession(
                app,
                NpuRetryPolicy(SystemClock::elapsedRealtime),
                { Log.i(TAG, it) },
                NpuProtocol.SPEECH_SERVICE_CLASS,
            )
            val answer = try {
                if (session.bind()) {
                    session.transcribe(pieceFile.absolutePath, SystemClock.elapsedRealtime() + budgetMs)
                } else {
                    null
                }
            } finally {
                runCatching { session.close() }
            }
            runCatching { pieceFile.delete() }
            when (answer?.result) {
                NpuProtocol.FILE_TEXT -> {
                    workMs += answer.workMs
                    val text = answer.text.trim()
                    if (text.isNotEmpty()) {
                        texts += text
                        val pieceWords = timedWords(answer.tokens, answer.seconds)
                        for (w in pieceWords) {
                            words += w.copy(atMs = w.atMs + offsetMs.toInt())
                        }
                    }
                    // Empty piece (silence/no speech in that piece) is not a failure.
                }
                NpuProtocol.FILE_BUSY -> return FileTranscript.Failed(FileTranscript.Reason.BUSY)
                NpuProtocol.FILE_NOT_ALLOWED ->
                    return FileTranscript.Failed(FileTranscript.Reason.MODEL_MISSING)
                else -> {
                    // Binder death or no answer within the time limit = ENGINE and one strike.
                    NpuCpuAbility.save(app, ability.withStrike())
                    return FileTranscript.Failed(FileTranscript.Reason.ENGINE)
                }
            }
            offsetMs += (pieceSeconds * 1000.0).toLong()
        }
        // Loading the model is not counted: it would make every short message look slow.
        val msPerSecond = (workMs / audioSeconds).toLong()
        // Record timing; withTiming() turns a slow run (>1000 ms/s audio) into a strike.
        val updated = ability.withTiming(msPerSecond)
        NpuCpuAbility.save(app, updated)
        Log.i(TAG, "cpu transcript ${workMs}ms for ${"%.1f".format(audioSeconds)}s audio (${msPerSecond}ms/s) able=${updated.able}")
        val joined = texts.joinToString(" ").trim()
        return if (joined.isEmpty()) FileTranscript.NoSpeech else FileTranscript.Text(joined, words)
    } catch (e: IOException) {
        // The disk, not the engine: no strike.
        Log.w(TAG, "cpu transcript failed ${e.javaClass.simpleName}")
        return FileTranscript.Failed(FileTranscript.Reason.ENGINE)
    } finally {
        lease.releaseOnce()
        runCatching { tempDir.listFiles()?.forEach { it.delete() } }
    }
}

private const val TAG = "FileTranscription"
private const val LOAD_BUDGET_MS = 60_000L
private const val MAX_PIECE_SECONDS = 30.0
