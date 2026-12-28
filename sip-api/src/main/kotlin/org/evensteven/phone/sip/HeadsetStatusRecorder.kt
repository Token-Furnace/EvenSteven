package org.evensteven.phone.sip

/**
 * #1477 Shri GO (8134588359): the More-info status line shows exactly what
 * Android returned, never derived from isAudioConnected. The small extra
 * receiver only reads and records the last status per broadcast; no route
 * change. A value shows only if Android delivered one for this call.
 *
 * Platform constants pinned from android-35 (javap): BluetoothHeadset audio
 * STATE_AUDIO_DISCONNECTED=10 CONNECTING=11 CONNECTED=12;
 * BluetoothProfile connection STATE_DISCONNECTED=0 CONNECTING=1 CONNECTED=2
 * DISCONNECTING=3; AudioManager SCO SCO_AUDIO_STATE_DISCONNECTED=0 CONNECTED=1
 * CONNECTING=2 ERROR=-1.
 */
object HeadsetStatusRecorder {

    data class Snapshot(
        val audioState: Int? = null,
        val audioPrevious: Int? = null,
        val connectionState: Int? = null,
        val scoState: Int? = null,
        /** Elapsed realtime of the newest delivery that set a field. */
        val deliveredAtMs: Long? = null
    ) {
        val any: Boolean get() = audioState != null || connectionState != null || scoState != null
    }

    @Volatile private var snapshot = Snapshot()

    fun reset() {
        snapshot = Snapshot()
    }

    fun recordAudio(state: Int?, previous: Int?, nowMs: Long) {
        snapshot = snapshot.copy(audioState = state, audioPrevious = previous, deliveredAtMs = nowMs)
    }

    fun recordConnection(state: Int?, nowMs: Long) {
        snapshot = snapshot.copy(connectionState = state, deliveredAtMs = nowMs)
    }

    fun recordSco(state: Int?, nowMs: Long) {
        snapshot = snapshot.copy(scoState = state, deliveredAtMs = nowMs)
    }

    fun snapshot(): Snapshot = snapshot

    fun audioName(value: Int?): String? = when (value) {
        10 -> "STATE_AUDIO_DISCONNECTED"
        11 -> "STATE_AUDIO_CONNECTING"
        12 -> "STATE_AUDIO_CONNECTED"
        else -> null
    }

    fun connectionName(value: Int?): String? = when (value) {
        0 -> "STATE_DISCONNECTED"
        1 -> "STATE_CONNECTING"
        2 -> "STATE_CONNECTED"
        3 -> "STATE_DISCONNECTING"
        else -> null
    }

    fun scoName(value: Int?): String? = when (value) {
        0 -> "SCO_AUDIO_STATE_DISCONNECTED"
        1 -> "SCO_AUDIO_STATE_CONNECTED"
        2 -> "SCO_AUDIO_STATE_CONNECTING"
        -1 -> "SCO_AUDIO_STATE_ERROR"
        else -> null
    }

    /**
     * More-info line exactly as Android returned, only fields delivered for
     * this call (deliveredAtMs at/after [sinceMs]); unknown values are never
     * guessed. Empty when Android delivered nothing this call.
     */
    fun statusLine(sinceMs: Long): String {
        val s = snapshot
        if (s.deliveredAtMs == null || s.deliveredAtMs < sinceMs) return ""
        val parts = mutableListOf<String>()
        s.audioState?.let { v -> audioName(v)?.let { n -> parts.add("$n ($v)") } }
        s.connectionState?.let { v -> connectionName(v)?.let { n -> parts.add("$n ($v)") } }
        s.scoState?.let { v -> scoName(v)?.let { n -> parts.add("$n ($v)") } }
        return parts.joinToString(", ")
    }
}
