package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * #831: Bluetooth tapped shortly after Phone or Speaker, while the old headset
 * link is still closing.
 *
 * Telecom then answers "Bluetooth audio already on", loses that old link a moment
 * later and falls back to the phone. It does not ask for the headset again (S20,
 * Android 13), so the call stays on the phone although the user chose Bluetooth.
 * This state machine decides when the app repeats the user's request: once per tap.
 *
 * Normal path: [State.Idle] -> tap Phone -> [State.Left] -> tap Bluetooth ->
 * [State.Asked] -> Telecom reports the phone -> [State.Planned] -> repeat -> Idle.
 *
 * A report of Bluetooth never ends the request, not even one that names a live
 * headset: on the S20 that was the old link, reported 30 ms before it closed.
 *
 * It only covers that short window. Android does not say why it reports the phone.
 * Known limit: the phone chosen in the system's own picker within
 * [FALLBACK_WINDOW_MS] of the tap looks the same as the fallback and gets one
 * repeat; the second time it is obeyed. Phone, Bluetooth, Phone, Bluetooth within
 * a moment counts as [State.Asked.linkKept] and gets none.
 *
 * Times are elapsed-realtime milliseconds. Not thread safe: main thread only.
 */
class BluetoothQuickReturn {

    sealed interface State {
        data object Idle : State

        /** The user left the headset for [route]; its link may still be closing. */
        data class Left(val callId: String, val route: AudioRoute, val atMs: Long) : State

        /**
         * Bluetooth was chosen after [left].
         * [linkKept]: before the headset was released, so no old link is closing and
         * a report of the phone can only be a choice made elsewhere.
         * [answered]: Telecom has reported another route than the one just left. Until
         * then a report of that route is the late echo of the earlier tap.
         */
        data class Asked(
            val left: Left,
            val atMs: Long,
            val linkKept: Boolean,
            val answered: Boolean = false
        ) : State

        /** Telecom fell back to the phone; the repeat is due after [REPEAT_DELAY_MS]. */
        data class Planned(val asked: Asked) : State
    }

    sealed interface Event {
        /** The user (or the app on its own account) chose [route] in the app. */
        data class Chosen(
            val callId: String,
            val route: AudioRoute,
            val atMs: Long,
            val linkKept: Boolean = false
        ) : Event

        /** The app refused the Bluetooth request and told the user. */
        data object Refused : Event

        /** Telecom reported [route]. */
        data class Reported(
            val callId: String,
            val route: AudioRoute,
            val headsetAvailable: Boolean,
            val atMs: Long
        ) : Event

        /** The delay is over. [callActive]: not held and not ended; it may still be ringing. */
        data class RepeatDue(val callId: String?, val callActive: Boolean) : Event
    }

    /** What the caller must do. [KEEP]: leave a running delay alone. */
    enum class Action { KEEP, START_DELAY, STOP_DELAY, REPEAT }

    var state: State = State.Idle
        private set

    fun on(event: Event): Action {
        val before = state
        val after = next(before, event)
        state = after
        return when {
            event is Event.RepeatDue ->
                if (before is State.Planned && event.callActive && event.callId == before.asked.left.callId) {
                    Action.REPEAT
                } else {
                    Action.STOP_DELAY
                }
            after !is State.Planned -> Action.STOP_DELAY
            before is State.Planned -> Action.KEEP
            else -> Action.START_DELAY
        }
    }

    companion object {
        /** How long after leaving the headset its old link can still be closing. */
        const val OLD_LINK_WINDOW_MS = 2_000L

        /**
         * How long after the request the report of the fallback can be handled. The
         * main thread is busy moving the player; the S20 took 0.8 s and 2.2 s.
         */
        const val FALLBACK_WINDOW_MS = 4_000L

        /** Lets the old link finish closing (S20: 0.1 s after the fallback). */
        const val REPEAT_DELAY_MS = 300L

        /** The whole machine: no side effects, every state and event covered. */
        fun next(state: State, event: Event): State = when (event) {
            is Event.Chosen -> chosen(state, event)
            Event.Refused -> when (state) {
                // The user was told; nothing is asked again on their behalf.
                is State.Asked -> state.left
                is State.Planned -> state.asked.left
                State.Idle, is State.Left -> state
            }
            is Event.Reported -> when (state) {
                is State.Asked -> reported(state, planned = false, event)
                is State.Planned -> reported(state.asked, planned = true, event)
                State.Idle, is State.Left -> state
            }
            is Event.RepeatDue -> if (state is State.Planned) State.Idle else state
        }

        private fun chosen(state: State, event: Event.Chosen): State {
            if (event.route != AudioRoute.BLUETOOTH) return State.Left(event.callId, event.route, event.atMs)
            val left = when (state) {
                State.Idle -> null
                is State.Left -> state
                is State.Asked -> state.left
                is State.Planned -> state.asked.left
            }
            if (left == null || left.callId != event.callId) return State.Idle
            if (event.atMs - left.atMs > OLD_LINK_WINDOW_MS) return State.Idle
            // Bluetooth tapped twice: the first tap's leave was already reported.
            val answered = state is State.Planned || (state is State.Asked && state.answered)
            // Nor does a second tap release a link that the first one kept.
            val linkKept = event.linkKept || (state is State.Asked && state.linkKept)
            return State.Asked(left, event.atMs, linkKept, answered)
        }

        private fun reported(asked: State.Asked, planned: Boolean, event: Event.Reported): State {
            val unchanged = if (planned) State.Planned(asked) else asked
            if (event.callId != asked.left.callId) return unchanged
            if (!event.headsetAvailable) return State.Idle
            // The late report of the first tap: not a choice, and not the fallback either.
            if (!asked.answered && event.route == asked.left.route) return unchanged
            return when (event.route) {
                // Possibly still the old link. An earlier report of the phone was an old one.
                AudioRoute.BLUETOOTH -> asked.copy(answered = true)
                AudioRoute.EARPIECE -> when {
                    planned -> unchanged
                    asked.linkKept || event.atMs - asked.atMs > FALLBACK_WINDOW_MS -> State.Idle
                    else -> State.Planned(asked.copy(answered = true))
                }
                // The fallback goes to the phone. Any other route is somebody's choice.
                else -> State.Idle
            }
        }
    }
}
