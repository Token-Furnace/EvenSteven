package org.evensteven.phone.labcontrol

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.R
import org.evensteven.phone.remote.RemoteControlAppServer
import org.evensteven.phone.remote.RemoteControlDispatchContext
import org.evensteven.phone.remote.RemoteControlIntegration
import org.evensteven.phone.remote.RemoteControlKeyLoader
import org.evensteven.phone.remote.RemoteControlKeyStore
import org.evensteven.phone.remote.RemoteControlRegistry
import org.evensteven.phone.remote.RemoteControlSessionManager
import org.evensteven.phone.service.SipForegroundService
import java.io.File

/**
 * Debug/lab variant of the neutral lab-control seam (see the release
 * variant in src/release). Main-source callers use only this seam, so
 * release builds compile the no-op variant and carry none of the
 * remote-control server/session/key classes. Behaviour here is the
 * former inline wiring, unchanged: session manager + key store created
 * at app start, session lifecycle wired to the event-stream switch and
 * the transport stop, and the foreground service armed when the
 * provisioning marker is present.
 */
object LabControl {

    fun init(app: EvenStevenApp) {
        val manager = RemoteControlSessionManager()
        LabControlHolder.manager = manager
        // An authenticated session auto-enables the debug event stream and
        // session end auto-offs it, through the same master switch as the
        // person-at-phone toggle.
        manager.onEventStreamAutoEnable = { enable ->
            app.settingsRepository.setDebugEventStreamEnabled(enable)
        }
        // Banner tap / kill switch closes the listener.
        manager.onStopRequested = {
            RemoteControlIntegration.stopServer()
        }
        // SipForegroundService normally only starts when SIP accounts
        // exist; with the provisioning marker present, start it explicitly
        // so the listener comes up. The service's keep-alive honors it too.
        runCatching {
            if (RemoteControlKeyLoader.isEnabled(app.filesDir)) {
                SipForegroundService.start(app)
            }
        }
        // Seen snapshots stamp session-active from the registry; keep synced.
        CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
            manager.state.collect { rc ->
                RemoteControlRegistry.sessionActive =
                    rc.indicatorRequired && rc.activeSessionCount > 0
            }
        }
        LabControlHolder.keyStore = RemoteControlKeyStore(
            File(
                File(app.filesDir, RemoteControlKeyStore.DIR_NAME),
                RemoteControlKeyStore.JSON_FILE_NAME,
            ),
            File(
                File(app.filesDir, RemoteControlKeyStore.DIR_NAME),
                RemoteControlKeyStore.TXT_FILE_NAME,
            ),
        )
    }

    fun startServer(context: Context): Boolean =
        RemoteControlIntegration.startServer(context)

    /** Rebinds after a session stop while the provisioning marker remains. */
    fun startIfMarked(context: Context) {
        if (RemoteControlKeyLoader.isEnabled(context.applicationContext.filesDir)) {
            runCatching {
                RemoteControlIntegration.startServer(context)
            }
        }
    }

    fun stopServer() {
        RemoteControlAppServer.stop()
    }

    /** Server-hooks enablement OR the provisioning marker (keep-alive). */
    fun isEnabled(filesDir: File): Boolean =
        RemoteControlAppServer.isEnabledNow() ||
            RemoteControlKeyLoader.isEnabled(filesDir)

    fun isLabDispatch(): Boolean =
        RemoteControlDispatchContext.isRemoteDispatch()

    fun labEmergencyMessage(context: Context): String =
        context.getString(R.string.route_err_remote_emergency)
}
