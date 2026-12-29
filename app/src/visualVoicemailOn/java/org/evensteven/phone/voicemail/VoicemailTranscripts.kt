package org.evensteven.phone.voicemail

import android.content.Context
import android.media.AudioManager
import android.util.Log
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.evensteven.phone.service.LiveCaptionsSupport
import org.evensteven.phone.service.filetranscription.FileTranscript
import org.evensteven.phone.service.filetranscription.TimedWord
import org.evensteven.phone.service.npucaption.NpuCaptionModel
import org.evensteven.phone.service.transcribeFile
import org.json.JSONArray
import org.json.JSONObject

enum class TranscriptStatus { MAKING, TEXT, NO_SPEECH, FAILED }

/** The text of one message, made on this phone. [words] are in order; [TimedWord.atMs] is -1 when unknown. */
data class VoicemailTranscript(
    val status: TranscriptStatus,
    val words: List<TimedWord> = emptyList(),
    val attempts: Int = 0,
) {
    val text: String get() = words.joinToString(" ") { it.text }
}

/**
 * Turns saved recordings into text with the live-caption engine (#1476), one at a time, newest
 * first, while no call is on. The text lies beside the recording in the same private, never
 * backed-up folder and is deleted with it. Neither text nor audio is logged.
 */
class VoicemailTranscripts internal constructor(
    private val store: VoicemailStore,
    private val engineReady: () -> Boolean,
    private val transcribe: (File) -> FileTranscript,
) {
    constructor(app: Context, store: VoicemailStore) : this(
        store,
        engineReady = { LiveCaptionsSupport.supported() && NpuCaptionModel.mayLoad(app) },
        transcribe = { wav -> transcribeFile(app, wav) { callActive(app) } },
    )

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "voicemail-text") }
    private val mutable = MutableStateFlow<Map<String, VoicemailTranscript>>(emptyMap())

    /** By the name of the message's audio file, which no two messages share. */
    val state: StateFlow<Map<String, VoicemailTranscript>> = mutable.asStateFlow()

    private var retry: ScheduledFuture<*>? = null

    /** Follows the message list and the engine; every new recording gets its text without the screen being open. */
    fun start(scope: CoroutineScope) {
        scope.launch {
            combine(
                store.state.map { s -> s.messages.mapNotNull { it.audioFile } }.distinctUntilChanged(),
                LiveCaptionsSupport.state,
            ) { files, engine -> files to engine }.collect { check() }
        }
    }

    /** Looks for recordings without text. Also call when the speech model was just downloaded. */
    fun check() = worker.execute { run() }

    private fun run() {
        load()
        while (engineReady()) {
            val file = store.state.value.messages.firstNotNullOfOrNull { m ->
                m.audioFile?.takeIf { needsText(it) && store.audio(m) != null }
            } ?: return
            val before = mutable.value[file]
            show(file, VoicemailTranscript(TranscriptStatus.MAKING, attempts = before?.attempts ?: 0))
            val started = System.nanoTime()
            val answer = make(file)
            val ms = (System.nanoTime() - started) / 1_000_000
            Log.i(TAG, "transcript: ${describe(answer)} in $ms ms")
            when (answer) {
                is FileTranscript.Text -> save(file, VoicemailTranscript(TranscriptStatus.TEXT, words(answer)))
                FileTranscript.NoSpeech -> save(file, VoicemailTranscript(TranscriptStatus.NO_SPEECH))
                is FileTranscript.Failed -> when (answer.reason) {
                    // A call or a hot phone: this message waits, and so do the ones after it.
                    FileTranscript.Reason.BUSY -> return later()
                    FileTranscript.Reason.UNSUPPORTED, FileTranscript.Reason.MODEL_MISSING -> {
                        mutable.update { it - file }
                        return
                    }
                    FileTranscript.Reason.BAD_AUDIO ->
                        save(file, VoicemailTranscript(TranscriptStatus.FAILED, attempts = MAX_ATTEMPTS))
                    FileTranscript.Reason.ENGINE ->
                        save(file, VoicemailTranscript(TranscriptStatus.FAILED, attempts = (before?.attempts ?: 0) + 1))
                }
            }
        }
        // Without an engine nothing may go on claiming that text is being made.
        mutable.update { all -> all.filterValues { it.status != TranscriptStatus.MAKING } }
    }

    private fun needsText(file: String): Boolean = when (val t = mutable.value[file]) {
        null -> true
        else -> t.status == TranscriptStatus.MAKING ||
            (t.status == TranscriptStatus.FAILED && t.attempts < MAX_ATTEMPTS)
    }

    private fun later() {
        retry?.cancel(false)
        retry = worker.schedule({ run() }, RETRY_S, TimeUnit.SECONDS)
    }

    private fun make(file: String): FileTranscript {
        val source = store.audioNamed(file) ?: return FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)
        val wav = store.scratch("making.wav")
        return try {
            VoicemailAudio.toWav(source, wav)
            transcribe(wav)
        } catch (e: IOException) {
            Log.w(TAG, "recording ${e.message}")
            FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)
        } finally {
            wav.delete()
        }
    }

    private fun words(answer: FileTranscript.Text): List<TimedWord> =
        answer.words.ifEmpty { answer.text.split(Regex("\\s+")).filter(String::isNotEmpty).map { TimedWord(it, -1) } }

    private fun show(file: String, transcript: VoicemailTranscript) = mutable.update { it + (file to transcript) }

    private fun save(file: String, transcript: VoicemailTranscript) {
        // Deleted while its text was being made: nothing of it may stay.
        if (!store.writeTranscript(file, encode(transcript))) {
            mutable.update { it - file }
            return
        }
        show(file, transcript)
    }

    /** Reads the saved texts of the messages now listed and forgets those of messages that are gone. */
    private fun load() {
        val files = store.state.value.messages.mapNotNullTo(mutableSetOf()) { it.audioFile }
        mutable.update { all ->
            val kept = all.filterKeys { it in files }
            kept + (files - kept.keys).mapNotNull { f -> store.readTranscript(f)?.let(::decode)?.let { f to it } }
        }
    }

    internal companion object {
        private const val TAG = "EsVoicemail"
        private const val RETRY_S = 60L
        const val MAX_ATTEMPTS = 3

        private fun callActive(app: Context): Boolean =
            app.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL

        private fun describe(answer: FileTranscript) = when (answer) {
            is FileTranscript.Text -> "text, ${answer.words.size} timed words"
            FileTranscript.NoSpeech -> "no speech"
            is FileTranscript.Failed -> "failed ${answer.reason}"
        }

        fun encode(t: VoicemailTranscript): String = JSONObject()
            .put("status", t.status.name).put("attempts", t.attempts)
            .put("words", JSONArray(t.words.map { it.text })).put("at", JSONArray(t.words.map { it.atMs }))
            .toString()

        fun decode(json: String): VoicemailTranscript? = runCatching {
            JSONObject(json).run {
                val words = getJSONArray("words")
                val at = getJSONArray("at")
                VoicemailTranscript(
                    TranscriptStatus.valueOf(getString("status")),
                    (0 until words.length()).map { TimedWord(words.getString(it), at.getInt(it)) },
                    getInt("attempts"),
                )
            }
        }.getOrNull()
    }
}
