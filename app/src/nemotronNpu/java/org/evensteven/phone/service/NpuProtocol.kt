package org.evensteven.phone.service

/**
 * Wire protocol between the EvenSteven client (main process) and the lab
 * NPU captions service (the `:npu` process of the same app, #834).
 * Messenger over a bound service, not AIDL: the traffic is a stream of
 * one-way audio and text messages, so async messages fit, no generated
 * stub is needed, and no call can block on a reply. This is the one copy
 * of these constants; client and service are compiled from the same
 * source set (`src/nemotronNpu`), so they cannot drift apart.
 *
 * Handshake: VERSION (the service answers with its version), CAN_RUN (the
 * service answers whether this device and its model files can run), then
 * OPEN (the service loads the model and answers OPENED). After that the
 * client pushes AUDIO (16 kHz mono PCM16, little-endian, per side) and the
 * service answers TEXT per decode pass: the side's whole recognized text so
 * far, growing only - the same meaning as NemotronStream.text() - plus the
 * pass count (KEY_PASSES) and the side's stream epoch (KEY_SEQ), which
 * changes whenever that stream is restarted or its text forgotten. LOAD
 * carries the busy load of the last window, both sides together. ERROR
 * carries a category only (an exception class name), never text or audio.
 * FLUSH asks for the tail silence pass and FINISHED answers it. RESET_SIDE
 * restarts one side's stream (mode 0) or forgets its text (mode 1). CLOSE
 * ends the session; the recognizer is kept for a following session and
 * destroyed after 60 s without one (see NpuEngine).
 *
 * Every message carries the session id in [KEY_SESSION] (unique per
 * session object, so a late message of a dead session can never be
 * mistaken for the live one); sides are [SIDE_NEAR] and [SIDE_FAR].
 * Nothing here is logged by value: audio and text stay inside the
 * two processes.
 */
object NpuProtocol {
    const val VERSION = 1

    const val MSG_VERSION = 1
    const val MSG_CAN_RUN = 2
    const val MSG_OPEN = 3
    const val MSG_OPENED = 4
    const val MSG_AUDIO = 5
    const val MSG_TEXT = 6
    const val MSG_LOAD = 7
    const val MSG_ERROR = 8
    const val MSG_CLOSE = 9
    const val MSG_CLOSED = 10
    const val MSG_FLUSH = 11
    const val MSG_FINISHED = 12
    const val MSG_RESET_SIDE = 13

    /** Hardware-only probe (#834): the service loads the QNN driver in the
     * `:npu` process and answers without touching the model files, so a
     * phone without the downloaded model can still be "supported". */
    const val MSG_HARDWARE_PROBE = 14
    const val MSG_HARDWARE_RESULT = 15

    /**
     * A recorded file of this app ([KEY_PATH]) into text: one request, one
     * answer with FILE_* in [KEY_REASON], the words in [KEY_TEXT] and the
     * engine's word pieces with their times in [KEY_TOKENS] and [KEY_TIMES].
     * No session is opened, so a call's OPEN takes the engine at once.
     */
    const val MSG_FILE = 18
    const val MSG_FILE_RESULT = 19

    const val FILE_TEXT = 0
    const val FILE_BUSY = 1
    const val FILE_NOT_ALLOWED = 2
    const val FILE_FAILED = 3

    const val SIDE_NEAR = 0
    const val SIDE_FAR = 1

    const val RESET_NEW_STREAM = 0
    const val RESET_FORGET_TEXT = 1

    /** canRun reply reasons. */
    const val REASON_OK = 0
    const val REASON_DEVICE = 1
    const val REASON_MODEL_FILES = 2

    /** The in-app service of the `:npu` process; bound by explicit component. */
    const val SERVICE_CLASS = "org.evensteven.phone.service.npu.NpuCaptionsService"

    /** The in-app service of the `:speech` process (#1471, CPU voicemail transcription). */
    const val SPEECH_SERVICE_CLASS = "org.evensteven.phone.service.SpeechTranscriptionService"

    const val KEY_VERSION = "v"
    const val KEY_SESSION = "session"
    const val KEY_SIDE = "side"
    const val KEY_TEXT = "text"
    const val KEY_PASSES = "passes"
    const val KEY_LOAD = "load"
    const val KEY_BUSY_MS = "busyMs"
    const val KEY_DROPPED = "dropped"
    const val KEY_CAN_RUN = "canRun"
    const val KEY_REASON = "reason"
    const val KEY_OK = "ok"
    const val KEY_ERROR = "error"
    const val KEY_PCM = "pcm"
    const val KEY_RATE = "rate"
    const val KEY_SEQ = "seq"
    const val KEY_MODE = "mode"
    const val KEY_PATH = "path"
    const val KEY_TOKENS = "tokens"
    const val KEY_TIMES = "times"

    /** Milliseconds spent on the file itself, without loading the model. */
    const val KEY_WORK_MS = "work_ms"
}
