package org.evensteven.phone.appseam

import kotlinx.coroutines.flow.StateFlow
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.remote.RemoteControlSessionManager
import org.evensteven.phone.ui.seam.RemoteControlSessionSeam
import org.evensteven.remotecontrol.RemoteControlSessionIndicatorState

/**
 * App-side impl of the remote-control session seam (#489 W4).
 *
 * Delegates the settings-facing members of [RemoteControlSessionManager]
 * (state/enable/stopAll), reading EvenStevenApp.instance inside the impl
 * (app-side OK; :ui stays free of app couplings).
 */
object AppSeamRemoteControlSession : RemoteControlSessionSeam {

    private val manager: RemoteControlSessionManager
        get() = EvenStevenApp.instance.remoteControlSessionManager

    override val indicatorState: StateFlow<RemoteControlSessionIndicatorState>
        get() = manager.state

    override fun enable() {
        manager.enable()
    }

    override fun stopAll() {
        manager.stopAll()
    }
}
