package org.evensteven.flightrecorder

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Fake [DebugModeState] for slice-1 tests until #507 lands (spec B.0): off by
 * default, flipped by the test. Nothing user-reachable turns the recorder on
 * before #507; this fake exists only so the core can be exercised.
 */
class FakeDebugModeState(on: MutableStateFlow<Boolean> = MutableStateFlow(false)) : DebugModeState {

    private val mutable = on

    override val on: StateFlow<Boolean> get() = mutable

    fun setOn(value: Boolean) {
        mutable.value = value
    }
}
