package org.evensteven.phone.service

import java.util.Random
import org.evensteven.phone.service.Step.*

/** These are boundary events. In particular, neither Answer nor Hold means it succeeded. */
internal enum class Step {
    SIP_OUT, SIP_IN, SIM_IN, SIM_OUT, SIM_ACTIVE,
    APP, HEADSET, CALL_KEY, TELECOM_HOLD, MUTE, FLIP, MUTE_ECHO,
    HOLD, PAUSED, RESUME, STREAMS, DELAY, END_SIM, END_SIP, REMOTE_END, ENDED,
    LOST, BACK, REGISTERED, RESTART, OLD_END, DRAIN
}

/**
 * #1580 Android 15 history (25.796, .838, 26.158, .178, .418): an app hold
 * can complete between Telecom's hold and the SIM ACTIVE snapshot. #1355:
 * a headset/key answer omits the app dispatch. #1230/#1581: InCallService's
 * true -> false echo can beat the SIM transition. Keep each producer ordered,
 * randomize the merge, including equal-time deliveries and duplicate requests.
 *
 * https://developer.android.com/reference/android/telecom/Call.Callback#onStateChanged(android.telecom.Call,int)
 * https://download.linphone.org/releases/docs/liblinphone/latest/java/org/linphone/core/Call.State.html
 * LinphoneEngine.setHold / onCallStateChanged distinguish Paused from PausedByRemote,
 * StreamsRunning confirms resume, and End can precede Released (hasCall still true).
 */
internal fun scripts(seed: Long): List<List<Step>> {
    val random = Random(seed)
    fun merge(vararg streams: List<Step>): List<Step> = buildList {
        val pending = streams.filter { it.isNotEmpty() }.map { ArrayDeque(it) }.toMutableList()
        while (pending.isNotEmpty()) {
            val index = random.nextInt(pending.size)
            add(pending[index].removeFirst())
            if (pending[index].isEmpty()) pending.removeAt(index)
        }
    }
    fun maybe(step: Step) = if (random.nextBoolean()) listOf(step) else emptyList()
    val start = if (random.nextBoolean()) SIP_OUT else SIP_IN
    return buildList {
        for (answer in listOf(APP, HEADSET, CALL_KEY)) {
            val app = answer == APP
            val mute = random.nextBoolean()
            val echoes = if (mute) listOf(FLIP, MUTE_ECHO) else emptyList()
            val telecom = listOf(TELECOM_HOLD) + maybe(TELECOM_HOLD) + SIM_ACTIVE
            val engine = if (app) listOf(PAUSED) else emptyList()
            add(listOf(start) + (if (mute) listOf(MUTE) else emptyList()) +
                listOf(SIM_IN, answer) + merge(telecom, engine, echoes, maybe(DELAY)) +
                (if (app) emptyList() else listOf(PAUSED)) + maybe(PAUSED) +
                listOf(END_SIM, STREAMS, DRAIN))
        }
        add(listOf(start, SIM_IN, TELECOM_HOLD, END_SIM, DRAIN))
        add(listOf(start, HOLD, PAUSED, SIM_OUT, SIM_ACTIVE, END_SIP, ENDED, END_SIM, DRAIN))
        add(listOf(start, HOLD, PAUSED, RESUME, STREAMS, REMOTE_END, RESTART,
            if (start == SIP_OUT) SIP_IN else SIP_OUT, OLD_END, DRAIN))
        add(listOf(start, LOST) + maybe(DELAY) + listOf(BACK, REGISTERED, REMOTE_END, DRAIN))
        add(listOf(start, LOST, END_SIP, ENDED, BACK, REGISTERED, DRAIN))
        add(listOf(start, END_SIP, ENDED, ENDED, DRAIN))
    }
}

/** A 1-minimal replay: delete one event at a time until no deletion preserves this violation. */
internal fun shrink(script: List<Step>, reproduces: (List<Step>) -> Boolean): List<Step> {
    var current = script
    while (true) {
        val shorter = current.indices.firstNotNullOfOrNull { i ->
            current.filterIndexed { index, _ -> index != i }.takeIf(reproduces)
        } ?: return current
        current = shorter
    }
}
