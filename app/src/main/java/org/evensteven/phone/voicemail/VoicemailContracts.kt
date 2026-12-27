package org.evensteven.phone.voicemail

/** Where a message is played. Private by default: a headset when connected, else the earpiece. */
enum class AudioRoute { EARPIECE, SPEAKER, BLUETOOTH, WIRED }

/** What the player is doing. [uid] is null when nothing is loaded. */
data class PlaybackState(
    val uid: Long? = null,
    val playing: Boolean = false,
    val positionMs: Int = 0,
    val durationMs: Int = 0,
    val route: AudioRoute = AudioRoute.EARPIECE,
    val routes: List<AudioRoute> = listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
    val failed: Boolean = false,
)

/** Who left a message. [name] is the saved contact's name; [number] is null for a hidden number. */
data class VoicemailCaller(val number: String?, val name: String? = null, val photoUri: String? = null)

/** Machine-made text of a message (#1476). No entry for a message means: show only the player. */
data class VoicemailTranscript(val status: Status, val text: String = "") {
    enum class Status { WAITING, DONE, NO_SPEECH, FAILED }
}
