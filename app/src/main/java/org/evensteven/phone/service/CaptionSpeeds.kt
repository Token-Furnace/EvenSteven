package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionSpeedRecord

/**
 * Whether this phone captions both sides live (#834): the stored result of the
 * speed check, corrected when captions fall behind in a real call.
 */
class CaptionSpeeds(
    /** Null in a build without a caption engine that can be checked. */
    private val check: CaptionSpeedCheck?,
    private val stored: (engineKey: String) -> CaptionSpeedRecord,
    private val store: (CaptionSpeedRecord, engineKey: String) -> Unit,
    /** Also true while a call only rings. */
    private val inCall: () -> Boolean,
    private val background: (() -> Unit) -> Unit,
) {
    // Loads the native library: only for users of captions.
    private val engineKey: String? by lazy { check?.cacheKey }

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    val canCheck: Boolean get() = check != null

    fun speed(): CaptionSpeed = engineKey?.let(stored)?.speed ?: CaptionSpeed.UNKNOWN

    /**
     * Both sides at once were too slow in a real call; once per call. One slow
     * moment (heat, another app) says little about the phone, so it is only
     * checked again. [CALLS_BEHIND_FOR_SLOW] such calls outweigh the check.
     */
    fun fellBehind() = change {
        val calls = it.callsBehind + 1
        when {
            it.speed == CaptionSpeed.SLOW -> it
            calls >= CALLS_BEHIND_FOR_SLOW -> CaptionSpeedRecord(CaptionSpeed.SLOW, calls)
            else -> CaptionSpeedRecord(CaptionSpeed.UNKNOWN, calls)
        }
    }

    /** A real call had both sides live to its end: earlier slow calls no longer count. */
    fun keptUp() = change { it.copy(callsBehind = 0) }

    @Synchronized
    private fun change(new: (CaptionSpeedRecord) -> CaptionSpeedRecord) {
        val key = engineKey ?: return
        val old = stored(key)
        new(old).let { if (it != old) store(it, key) }
    }

    /** Captions were switched on, or a call ended: find out before the next call. */
    fun checkIfUnknown() = start(onlyIfUnknown = true)

    fun checkAgain() = start(onlyIfUnknown = false)

    private fun start(onlyIfUnknown: Boolean) {
        if (check == null || !_checking.compareAndSet(expect = false, update = true)) return
        background {
            try {
                val key = engineKey
                if (key != null && !inCall() && !(onlyIfUnknown && speed() != CaptionSpeed.UNKNOWN)) {
                    val result = check.run(inCall)
                    // UNKNOWN is no result: a call, heat or an error ended the check.
                    // Only a user's own check forgets the slow calls: a phone that passes
                    // every check but not its calls must end as SLOW.
                    if (result != CaptionSpeed.UNKNOWN) {
                        change {
                            val forget = !onlyIfUnknown && result == CaptionSpeed.FAST
                            CaptionSpeedRecord(result, if (forget) 0 else it.callsBehind)
                        }
                    }
                }
            } finally {
                _checking.value = false
            }
        }
    }

    companion object {
        /**
         * Calls that fell behind, with no good one between them, until the phone
         * itself is taken as slow. Two can be one bad day; more would ask too often.
         */
        const val CALLS_BEHIND_FOR_SLOW = 3
    }
}
