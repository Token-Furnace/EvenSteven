package org.evensteven.phone.lab

import org.evensteven.phone.model.AudioRoute
import org.evensteven.phone.model.CallPhase
import org.json.JSONArray
import org.json.JSONObject

/** Pure decisions behind [HeadsetSwitchReceiver] (#831 lab tool); no Android types, so they are unit tested. */
internal object HeadsetSwitch {
    /** [route] is what the matching in-call button asks for. The loudspeaker is deliberately not reachable. */
    enum class Command(val word: String, val route: AudioRoute?) {
        TAKE("take", AudioRoute.BLUETOOTH),
        RELEASE("release", AudioRoute.EARPIECE),
        STATUS("status", null);

        companion object {
            fun parse(word: String?): Command? = entries.firstOrNull { it.word == word }
        }
    }

    sealed interface Pick {
        data class Device(val address: String) : Pick
        data class Refused(val error: String) : Pick
    }

    /** The named headset, or the only connected one. With several connected we refuse to guess. */
    fun pick(connected: List<String>, mac: String?): Pick {
        val wanted = mac?.trim().orEmpty()
        if (connected.isEmpty()) return Pick.Refused("no headset connected")
        if (wanted.isNotEmpty()) {
            return connected.firstOrNull { it.equals(wanted, ignoreCase = true) }?.let { Pick.Device(it) }
                ?: Pick.Refused("headset $wanted is not connected; connected: $connected")
        }
        return connected.singleOrNull()?.let { Pick.Device(it) }
            ?: Pick.Refused("several headsets connected, pass --es mac; connected: $connected")
    }

    /** Null when the call in [phase] has audio to move; a held call keeps its route, so it counts. */
    fun callRefusal(phase: CallPhase?): String? = when (phase) {
        CallPhase.DIALING, CallPhase.RINGING, CallPhase.CONNECTING, CallPhase.ACTIVE, CallPhase.ON_HOLD -> null
        null, CallPhase.IDLE, CallPhase.INCOMING, CallPhase.DISCONNECTING, CallPhase.ENDED ->
            "no live call (phase=${phase ?: "none"})"
    }

    /** Milliseconds with one decimal between two elapsedRealtimeNanos readings. */
    fun millis(fromNanos: Long, toNanos: Long): Double = (toNanos - fromNanos) / 100_000 / 10.0

    private val MAC = Regex("(?:[0-9A-Fa-f]{2}:){4}([0-9A-Fa-f]{2}:[0-9A-Fa-f]{2})")

    /** Log form of [text]: of a Bluetooth address only the last two bytes stay readable. */
    fun maskMacs(text: String): String = MAC.replace(text, "xx:xx:xx:xx:$1")

    /** The entries of [now] that are new or different, nulls included. */
    fun changes(before: Map<String, Any?>, now: Map<String, Any?>): Map<String, Any?> =
        now.filter { (name, value) -> name !in before || before[name] != value }

    fun eventJson(event: String, command: String, nanos: Long, wallMs: Long, fields: Map<String, Any?>): String =
        maskMacs(
            JSONObject().apply {
                put("event", event)
                put("command", command)
                put("elapsed_ns", nanos)
                put("wall_ms", wallMs)
                fields.forEach { (name, value) ->
                    put(name, if (value is Collection<*>) JSONArray(value) else value ?: JSONObject.NULL)
                }
            }.toString()
        )
}

/** One answer. Times count from the arrival of the broadcast in onReceive; absent means "did not happen". */
internal data class HeadsetSwitchReply(
    val command: String?,
    val device: String? = null,
    val callPhase: String? = null,
    /** SCO state on arrival, reported by `status` only. */
    val sco: Boolean? = null,
    /** SCO was already in the requested state, so the measured time says nothing about a switch. */
    val already: Boolean? = null,
    val requestedMs: Double? = null,
    val changedMs: Double? = null,
    val totalMs: Double = 0.0,
    val error: String? = null,
) {
    val ok: Boolean get() = error == null

    fun toJson(): String = JSONObject().apply {
        put("ok", ok)
        put("command", command ?: JSONObject.NULL)
        putOpt("device", device)
        putOpt("call_phase", callPhase)
        putOpt("sco", sco)
        putOpt("already", already)
        putOpt("requested_ms", requestedMs)
        val released = command == HeadsetSwitch.Command.RELEASE.word
        putOpt(if (released) "audio_released_ms" else "audio_connected_ms", changedMs)
        put("total_ms", totalMs)
        put("error", error ?: JSONObject.NULL)
    }.toString()
}
