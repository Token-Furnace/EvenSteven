package org.evensteven.flightrecorder

import kotlinx.coroutines.flow.StateFlow

/**
 * The ONE runtime debug-mode switch (issue #744 slice 1, spec B.0).
 *
 * Until PR #507 lands there is no debug mode on main, so slice 1 defines this
 * one-method port and nothing else: no interim switch, intent or build flag.
 * #507's session manager implements this interface; the recorder hangs on
 * exactly this switch and must not add a second one.
 *
 * Off by default; on only while a person at the phone turned the mode on.
 */
interface DebugModeState {
    /** True while the runtime debug mode is on. */
    val on: StateFlow<Boolean>
}
