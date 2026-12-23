package org.evensteven.phone.ui.seam

import kotlinx.coroutines.flow.StateFlow

/**
 * #489 W4 session seam: observable indicator state plus the two settings
 * kill-switch members the screen calls (enable / stopAll). The state type is
 * feature-api's pure data model; referenced fully-qualified without an import
 * so :ui stays inside the module-boundary allowlist today (guard extension
 * part owns the allowlist).
 */
interface RemoteControlSessionSeam {
    val indicatorState: StateFlow<org.evensteven.remotecontrol.RemoteControlSessionIndicatorState>
    fun enable()
    fun stopAll()
}
