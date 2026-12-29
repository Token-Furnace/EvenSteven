package org.evensteven.phone.service.filetranscription

import java.io.File

/**
 * What came of turning a recorded file, such as a voicemail, into text on this
 * phone (#834). The entry point is `transcribeFile(context, wav, callActive)`;
 * it blocks, so call it off the main thread. Nothing is stored here: what to do
 * with the text is the caller's decision.
 */
sealed interface FileTranscript {
    /** [words] carry the place in the recording where each was heard; empty when the engine gave none. */
    data class Text(val text: String, val words: List<TimedWord> = emptyList()) : FileTranscript

    /** Silence, or nothing that the model took for words. */
    data object NoSpeech : FileTranscript

    data class Failed(val reason: Reason) : FileTranscript

    enum class Reason {
        /** This phone or this build cannot run the speech model. */
        UNSUPPORTED,

        /** The model is not downloaded, or its terms are not accepted. */
        MODEL_MISSING,

        /** A call is on or the phone is hot: try again later. */
        BUSY,

        /** Not a 16-bit PCM WAV file, or longer than [MAX_SECONDS]. */
        BAD_AUDIO,

        /** The engine failed or did not answer in time. */
        ENGINE,
    }

    companion object {
        const val MAX_SECONDS = 600
    }
}

/** One word with its punctuation, and when it was recognized, in ms from the start of the recording. */
data class TimedWord(val text: String, val atMs: Int)

/**
 * Joins the engine's word pieces into words. A piece that begins a word starts with a space
 * (or the SentencePiece mark U+2581), which may also come as a piece of its own; punctuation and
 * word endings follow without one.
 */
internal fun timedWords(tokens: List<String>, seconds: List<Float>): List<TimedWord> {
    if (tokens.isEmpty() || tokens.size != seconds.size) return emptyList()
    val words = mutableListOf<TimedWord>()
    var newWord = true
    tokens.forEachIndexed { i, raw ->
        val piece = raw.replace('\u2581', ' ')
        val text = piece.trim()
        if (piece.startsWith(' ')) newWord = true
        if (text.isEmpty()) return@forEachIndexed
        if (newWord) {
            words += TimedWord(text, (seconds[i] * 1000).toInt())
        } else {
            words[words.lastIndex] = words.last().let { it.copy(text = it.text + text) }
        }
        newWord = piece.endsWith(' ')
    }
    return words
}

/**
 * The checks that need no model, in order. Null when the engine must be asked;
 * silence is answered here so that it never costs a model load.
 */
internal fun precheckFile(
    wav: File,
    supported: Boolean,
    modelReady: Boolean,
    callActive: Boolean,
    hot: Boolean,
): FileTranscript? {
    if (!supported) return FileTranscript.Failed(FileTranscript.Reason.UNSUPPORTED)
    if (!modelReady) return FileTranscript.Failed(FileTranscript.Reason.MODEL_MISSING)
    if (callActive || hot) return FileTranscript.Failed(FileTranscript.Reason.BUSY)
    val audio = WavAudio.read(wav) ?: return FileTranscript.Failed(FileTranscript.Reason.BAD_AUDIO)
    return if (audio.hasSound()) null else FileTranscript.NoSpeech
}
