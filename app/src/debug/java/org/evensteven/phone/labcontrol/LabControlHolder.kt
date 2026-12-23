package org.evensteven.phone.labcontrol

import org.evensteven.phone.remote.RemoteControlKeyStore
import org.evensteven.phone.remote.RemoteControlPermission
import org.evensteven.phone.remote.RemoteControlSessionManager

/**
 * Debug-only owner of the remote-control session manager and paired-key
 * store. Created by [LabControl.init] (debug variant) from
 * `EvenStevenApp.onCreate`; the release variant has no holder at all, so
 * a leftover provisioning marker on an upgraded phone can never arm
 * anything in a release build.
 */
internal object LabControlHolder {
    @Volatile
    var manager: RemoteControlSessionManager? = null

    @Volatile
    var permission: RemoteControlPermission? = null

    @Volatile
    var keyStore: RemoteControlKeyStore? = null
}
