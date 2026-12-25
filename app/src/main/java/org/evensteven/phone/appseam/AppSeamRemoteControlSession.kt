package org.evensteven.phone.appseam

import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.rcseam.RcSessionManager
import org.evensteven.phone.ui.seam.RemoteControlSessionSeam
import org.evensteven.phone.rcseam.RcIndicatorState

/**
 * App-side impl of the remote-control session seam (#489 W4).
 *
 * Delegates the settings-facing members of [RcSessionManager]
 * (state/enable/stopAll), reading EvenStevenApp.instance inside the impl
 * (app-side OK; :ui stays free of app couplings).
 */
object AppSeamRemoteControlSession : RemoteControlSessionSeam {

    private val manager: RcSessionManager
        get() = EvenStevenApp.instance.remoteControlSessionManager

    override val indicatorState: StateFlow<RcIndicatorState>
        get() = manager.state

    override fun enable() {
        manager.enable()
    }

    override fun stopAll() {
        manager.stopAll()
    }
}
