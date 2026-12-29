package org.evensteven.phone.voicemail

import android.app.ActivityManager
import android.content.Context
import android.media.AudioManager
import android.util.Log
import java.io.Closeable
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
import org.evensteven.phone.service.npucaption.NpuCpuAbility
import org.evensteven.phone.service.npucaption.NpuModelProvisioner
import org.evensteven.phone.service.holdSpeechEngine
import org.evensteven.phone.service.transcribeFile
import org.json.JSONArray
import org.json.JSONObject

/** WAITING: a call or a hot phone; it is tried again. */
enum class TranscriptStatus { MAKING, WAITING, TEXT, NO_SPEECH, FAILED }

/** The text of one message, made on this phone. [words] are in order; [TimedWord.atMs] is -1 when unknown. */
data class VoicemailTranscript(
    val status: TranscriptStatus,
    val words: List<TimedWord> = emptyList(),
    val attempts: Int = 0,
    /** The speech model that made it. */
    val engine: String = "",
) {
    val text: String get() = words.joinToString(" ") { it.text }
}

/**
 * Turns saved recordings into text with the live-caption engine (#1476), one at a time, newest
 * first, while no call is on, and each recording once per speech model ([TranscriptCache]). The text
 * lies in the same private, never backed-up folder as the recording and is deleted with it. Neither text nor audio is logged.
 */
class VoicemailTranscripts internal constructor(
    private val texts: TranscriptCache,
    private val recordings: () -> List<String>,
    private val engine: () -> String?,
    private val toWav: (File, File) -> Unit,
    private val transcribe: (File) -> FileTranscript,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
    /** Keeps the speech model loaded until closed. */
    private val holdEngine: () -> Closeable = { Closeable {} },
    private val memoryLow: () -> Boolean = { false },
) {
    constructor(app: Context, store: VoicemailStore) : this(
        store.texts,
        recordings = { store.state.value.messages.mapNotNull { it.audioFile } },
        engine = { NpuCpuAbility.chosenEnginePackId(app)?.let { it + RECIPE } },
        toWav = VoicemailAudio::toWav,
        transcribe = { wav -> transcribeFile(app, wav) { callActive(app) } },
        holdEngine = { holdSpeechEngine(app) },
        memoryLow = { memoryLow(app) },
    )

    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "voicemail-text") }
    private val mutable = MutableStateFlow<Map<String, VoicemailTranscript>>(emptyMap())

    /** By the name of the message's audio file, which no two messages share. */
    val state: StateFlow<Map<String, VoicemailTranscript>> = mutable.asStateFlow()

    private var retry: ScheduledFuture<*>? = null

    /** Follows the message list and the engine; every new recording gets its text without the screen being open. */
    fun start(store: VoicemailStore, scope: CoroutineScope) {
        scope.launch {
            combine(
                store.state.map { s -> s.messages.mapNotNull { it.audioFile } }.distinctUntilChanged(),
                LiveCaptionsSupport.state,
                // A download often ends with the screen off or closed.
                NpuModelProvisioner.state.map { it is NpuModelProvisioner.State.Ready }.distinctUntilChanged(),
            ) { files, engine, downloaded -> Triple(files, engine, downloaded) }.collect { check() }
        }
    }

    /** Looks for recordings without text. Also call when the speech model was just downloaded. */
    fun check() = worker.execute { run() }

    internal fun run() {
        // Loaded once for all waiting messages; given back when none is left, a call starts, voicemail
        // is turned off (its recordings are gone) or the phone runs low on memory.
        val held = HeldEngine()
        try {
            run(held)
        } finally {
            held.release()
        }
    }

    private inner class HeldEngine {
        private var hold: Closeable? = null
        private var model: String? = null

        fun keep(engine: String) {
            if (model != engine || memoryLow()) release()
            if (hold == null && !memoryLow()) {
                hold = holdEngine()
                model = engine
            }
        }

        fun release() {
            hold?.close()
            hold = null
        }
    }

    private fun run(held: HeldEngine) {
        while (true) {
            // Every time: while a text is made, a mailbox move can give the recordings new names.
            load()
            val engine = engine() ?: break
            val file = recordings().firstOrNull { needsText(it, engine) && texts.audio(it) != null } ?: return
            val before = mutable.value[file]
            // A better speech model may replace a text; until then the old one stays readable.
            val readable = before?.takeIf { it.status == TranscriptStatus.TEXT }
            if (readable == null) show(file, VoicemailTranscript(TranscriptStatus.MAKING, attempts = before?.attempts ?: 0))
            val started = System.nanoTime()
            val answer = make(file) { held.keep(engine) }
            val ms = (System.nanoTime() - started) / 1_000_000
            log("transcript: ${describe(answer)} in $ms ms")
            when (answer) {
                is FileTranscript.Text -> save(file, VoicemailTranscript(TranscriptStatus.TEXT, words(answer), engine = engine))
                FileTranscript.NoSpeech -> save(file, readable?.copy(engine = engine) ?: VoicemailTranscript(TranscriptStatus.NO_SPEECH, engine = engine))
                is FileTranscript.Failed -> when (answer.reason) {
                    // A call or a hot phone: this message waits, and so do the ones after it.
                    FileTranscript.Reason.BUSY -> {
                        if (readable == null) show(file, VoicemailTranscript(TranscriptStatus.WAITING, attempts = before?.attempts ?: 0))
                        return later()
                    }
                    FileTranscript.Reason.UNSUPPORTED, FileTranscript.Reason.MODEL_MISSING -> {
                        if (readable == null) mutable.update { it - file }
                        return
                    }
                    FileTranscript.Reason.BAD_AUDIO ->
                        save(file, readable?.copy(engine = engine) ?: VoicemailTranscript(TranscriptStatus.FAILED, attempts = MAX_ATTEMPTS, engine = engine))
                    FileTranscript.Reason.ENGINE ->
                        save(
                            file,
                            readable?.copy(engine = engine)
                                ?: VoicemailTranscript(TranscriptStatus.FAILED, attempts = (before?.attempts ?: 0) + 1, engine = engine),
                        )
                }
            }
        }
        // Without an engine nothing may go on claiming that text is being made.
        mutable.update { all -> all.filterValues { it.status != TranscriptStatus.MAKING && it.status != TranscriptStatus.WAITING } }
    }

    private fun needsText(file: String, engine: String): Boolean {
        val t = mutable.value[file] ?: return true
        return t.engine != engine || (t.status == TranscriptStatus.FAILED && t.attempts < MAX_ATTEMPTS)
    }

    private fun later() {
        retry?.cancel(false)
        retry = worker.schedule({ run() }, RETRY_S, TimeUnit.SECONDS)
    }

    private fun make(file: String, loadEngine: () -> Unit): FileTranscript {
        val source = texts.audio(file) ?: return FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)
        val wav = texts.scratch()
        return try {
            loadEngine()
            toWav(source, wav)
            transcribe(wav)
        } catch (e: IOException) {
            log("recording ${e.message}")
            FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)
        } catch (e: RuntimeException) {
            // The decoder and the speech service can both throw: one failed try, never "being made" for ever.
            log("transcript stopped ${e.javaClass.simpleName}")
            FileTranscript.Failed(FileTranscript.Reason.ENGINE)
        } finally {
            wav.delete()
        }
    }

    private fun words(answer: FileTranscript.Text): List<TimedWord> =
        answer.words.map { it.copy(atMs = (it.atMs - VoicemailAudio.LEAD_MS).coerceAtLeast(0)) }.ifEmpty { answer.text.split(Regex("\\s+")).filter(String::isNotEmpty).map { TimedWord(it, -1) } }

    private fun show(file: String, transcript: VoicemailTranscript) = mutable.update { it + (file to transcript) }

    private fun save(file: String, transcript: VoicemailTranscript) {
        // Deleted while its text was being made: nothing of it may stay.
        // A full disk only costs the saved copy; the text is still shown.
        if (!texts.write(file, encode(transcript)) && texts.audio(file) == null) {
            mutable.update { it - file }
            return
        }
        show(file, transcript)
    }

    /** Reads the saved texts of the messages now listed and forgets those of messages that are gone. */
    private fun load() {
        val files = recordings().toSet()
        mutable.update { all ->
            val kept = all.filterKeys { it in files }
            kept + (files - kept.keys).mapNotNull { f -> texts.read(f)?.let(::decode)?.let { f to it } }
        }
    }

    internal companion object {
        private const val TAG = "EsVoicemail"

        /** Raise it when the same model gets better input: every message then gets its text once more. */
        private const val RECIPE = "+3"
        private const val RETRY_S = 60L
        const val MAX_ATTEMPTS = 3

        private fun callActive(app: Context): Boolean =
            app.getSystemService(AudioManager::class.java).mode != AudioManager.MODE_NORMAL

        private fun memoryLow(app: Context): Boolean =
            ActivityManager.MemoryInfo().also { app.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.lowMemory

        private fun describe(answer: FileTranscript) = when (answer) {
            is FileTranscript.Text -> "text, ${answer.words.size} timed words"
            FileTranscript.NoSpeech -> "no speech"
            is FileTranscript.Failed -> "failed ${answer.reason}"
        }

        fun encode(t: VoicemailTranscript): String = JSONObject()
            .put("status", t.status.name).put("attempts", t.attempts).put("engine", t.engine)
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
                    optString("engine"),
                )
            }
        }.getOrNull()
    }
}
