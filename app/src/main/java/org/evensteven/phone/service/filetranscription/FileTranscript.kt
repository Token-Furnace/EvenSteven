package org.evensteven.phone.service.filetranscription

import java.io.File

/**
 * What came of turning a recorded file, such as a voicemail, into text on this
 * phone (#834). The entry point is `transcribeFile(context, wav, callActive)`;
 * it blocks, so call it off the main thread. Nothing is stored here: what to do
 * with the text is the caller's decision.
 */
sealed interface FileTranscript {
    data class Text(val text: String) : FileTranscript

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
