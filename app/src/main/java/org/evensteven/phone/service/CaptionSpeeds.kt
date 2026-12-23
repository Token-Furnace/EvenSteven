package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.evensteven.phone.model.CaptionSpeed

/**
 * Whether this phone captions both sides live (#834): the stored result of the
 * speed check, corrected when captions fall behind in a real call.
 */
class CaptionSpeeds(
    /** Null in a build without a caption engine that can be checked. */
    private val check: CaptionSpeedCheck?,
    private val stored: (engineKey: String) -> CaptionSpeed,
    private val store: (CaptionSpeed, engineKey: String) -> Unit,
    /** Also true while a call only rings. */
    private val inCall: () -> Boolean,
    private val background: (() -> Unit) -> Unit,
) {
    // Loads the native library: only for users of captions.
    private val engineKey: String? by lazy { check?.cacheKey }

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    val canCheck: Boolean get() = check != null

    fun speed(): CaptionSpeed = engineKey?.let(stored) ?: CaptionSpeed.UNKNOWN

    /** Both sides at once were too slow in a real call: worth more than any check. */
    fun fellBehind() {
        engineKey?.let { store(CaptionSpeed.SLOW, it) }
    }

    /** Captions were switched on: find out before the first call. */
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
                    if (result != CaptionSpeed.UNKNOWN) store(result, key)
                }
            } finally {
                _checking.value = false
            }
        }
    }
}
