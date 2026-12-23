package org.evensteven.phone.flightrecorder

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.evensteven.flightrecorder.DebugModeState

/**
 * The always-off [DebugModeState] until PR #507 lands (spec B.0): slice 1
 * defines the one-method port and hangs the recorder on it, but nothing
 * user-reachable turns the mode on before #507's session manager implements
 * the port. This fallback keeps the wiring compiling and off by default.
 */
object DebugModeStateOff : DebugModeState {
    override val on: StateFlow<Boolean> = MutableStateFlow(false)
}
