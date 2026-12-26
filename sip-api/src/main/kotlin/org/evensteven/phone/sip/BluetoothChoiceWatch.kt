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
 * Normal path: [State.Idle] -> tap Bluetooth -> [State.Waiting] -> the headset's voice
 * link opens -> Idle. Failure: Waiting -> Telecom reports another route ->
 * [State.Failed], until the next choice, an open link, or [SHOW_MS]. A headset lost
 * after its link was open is a normal change, no failure.
 *
 * Only the link itself counts. Neither Telecom's report of Bluetooth nor the engine's
 * "CONFIRMED" proves it: the engine reads Android's communication device, and the S20
 * names the headset there 2.5 s after the request although the link never opens.
 *
 * Known limits: another route picked in the system's own picker while Bluetooth is
 * still connecting looks the same as the fallback. A headset without this link signal
 * (LE Audio) that is lost within [GIVE_UP_MS] of the choice counts as a failure.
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

        /** Android reported that a headset's voice link is open. */
        data object LinkOpened : Event

        /** Android reported that a voice link that was open has closed. */
        data class LinkLost(val atMs: Long) : Event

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
         * A route change later than this is no longer Telecom's 5 s limit, even if no
         * open link was reported: rather a headset that was switched off.
         */
        const val GIVE_UP_MS = 10_000L

        /** The whole machine: no side effects, every state and event covered. */
        fun next(state: State, event: Event): State = when (event) {
            is Event.Chosen -> chosen(state, event)
            Event.Refused, Event.Shown, Event.LinkOpened -> State.Idle
            // The link was open before the choice, so no opening was reported. Right after
            // the choice it is the old link closing, and the new one is still awaited.
            is Event.LinkLost ->
                if (state is State.Waiting && event.atMs - state.atMs > BluetoothQuickReturn.OLD_LINK_WINDOW_MS) {
                    State.Idle
                } else {
                    state
                }
            Event.RepeatDropped -> if (state is State.Waiting) State.Idle else state
            is Event.Reported -> if (state is State.Waiting) reported(state, event) else state
        }

        private fun chosen(state: State, event: Event.Chosen): State = when {
            event.route != AudioRoute.BLUETOOTH -> State.Idle
            // Tapped twice: Telecom may keep the first request, its answer and its 5 s.
            state is State.Waiting && state.callId == event.callId && event.atMs - state.atMs <= GIVE_UP_MS -> state
            else -> State.Waiting(event.callId, event.atMs)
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
