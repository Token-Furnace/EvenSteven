package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * #831: did the Bluetooth the user chose ever carry the call?
 *
 * Android 13 Telecom reports Bluetooth as soon as it is asked for, before a link to
 * the headset exists. Without a link it goes back to another route after 5 s and does
 * not say why. That fallback then becomes the call's requested route, so the user's own
 * choice has to be remembered here, or its failure stays silent.
 *
 * Normal path: [State.Idle] -> tap Bluetooth -> [State.Waiting] -> the engine confirms
 * -> Idle. Failure: Waiting -> Telecom reports another route -> [State.Failed], until
 * the next choice, a confirmation, or [SHOW_MS]. A Telecom report of Bluetooth is never
 * a confirmation. A headset lost after the confirmation is a normal change, no failure.
 *
 * Known limit: another route picked in the system's own picker while Bluetooth is still
 * connecting looks the same as the fallback.
 *
 * Times are elapsed-realtime milliseconds. Not thread safe: main thread only.
 */
class BluetoothChoiceWatch {

    sealed interface State {
        data object Idle : State

        /** [answered]: Telecom has reported Bluetooth since the request. */
        data class Waiting(val callId: String, val atMs: Long, val answered: Boolean = false) : State

        data class Failed(val callId: String) : State
    }

    sealed interface Event {
        /** The user (or the app on its own account) chose [route] in the app. */
        data class Chosen(val callId: String, val route: AudioRoute, val atMs: Long) : Event

        /** The app refused the request; that has its own message. */
        data object Refused : Event

        /** The engine confirmed [playback] as the route the call plays on. */
        data class Confirmed(val callId: String, val playback: AudioRoute?) : Event

        /** Telecom reported [route]. [repeating]: the app asks again, see [BluetoothQuickReturn]. */
        data class Reported(
            val callId: String,
            val route: AudioRoute,
            val repeating: Boolean,
            val atMs: Long
        ) : Event

        /** The planned repeat was dropped (call held or ended). */
        data object RepeatDropped : Event

        /** [SHOW_MS] are over. */
        data object Shown : Event
    }

    var state: State = State.Idle
        private set

    fun on(event: Event): State {
        state = next(state, event)
        return state
    }

    companion object {
        /** How long the failure stays on screen. */
        const val SHOW_MS = 10_000L

        /**
         * Before Telecom has answered with Bluetooth, another route within this time is
         * the late echo of an earlier tap (S20: up to 2.2 s). Telecom gives up at 5 s.
         */
        const val ECHO_WINDOW_MS = 4_000L

        /**
         * A route change later than this is no longer Telecom's 5 s limit, even if the
         * engine never confirmed: rather a headset that was switched off.
         */
        const val GIVE_UP_MS = 10_000L

        /** The whole machine: no side effects, every state and event covered. */
        fun next(state: State, event: Event): State = when (event) {
            is Event.Chosen ->
                if (event.route == AudioRoute.BLUETOOTH) State.Waiting(event.callId, event.atMs) else State.Idle
            Event.Refused, Event.Shown -> State.Idle
            Event.RepeatDropped -> if (state is State.Waiting) State.Idle else state
            is Event.Confirmed -> {
                val callId = (state as? State.Waiting)?.callId ?: (state as? State.Failed)?.callId
                if (event.playback == AudioRoute.BLUETOOTH && event.callId == callId) State.Idle else state
            }
            is Event.Reported -> if (state is State.Waiting) reported(state, event) else state
        }

        private fun reported(waiting: State.Waiting, event: Event.Reported): State = when {
            event.callId != waiting.callId -> waiting
            event.route == AudioRoute.BLUETOOTH -> waiting.copy(answered = true)
            // The same choice gets a second try, with its own time and answer.
            event.repeating -> State.Waiting(waiting.callId, event.atMs)
            !waiting.answered && event.atMs - waiting.atMs <= ECHO_WINDOW_MS -> waiting
            event.atMs - waiting.atMs > GIVE_UP_MS -> State.Idle
            else -> State.Failed(waiting.callId)
        }
    }
}
