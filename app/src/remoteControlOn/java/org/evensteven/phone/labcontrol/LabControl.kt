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
import org.evensteven.phone.remote.RemoteControlPermission
import org.evensteven.phone.remote.RemoteControlRegistry
import org.evensteven.phone.remote.RemoteControlSessionManager
import org.evensteven.phone.service.SipForegroundService
import java.io.File

/**
 * Switch-on variant of the neutral lab-control seam (see the switch-off
 * variant in src/remoteControlOff). Main-source callers use only this
 * seam, so switch-off builds compile the no-op variant and carry none of the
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
        LabControlHolder.permission = RemoteControlPermission(RemoteControlIntegration.enabledMarker(app))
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
            if (isEnabled(app.filesDir)) {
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

    fun startServer(context: Context): Boolean {
        // Off means closed: the listener opens only when the permission
        // marker is present, whatever the caller (startIfMarked already
        // checks; this makes every caller safe, including service start).
        if (!isEnabled(context.applicationContext.filesDir)) return false
        return RemoteControlIntegration.startServer(context)
    }

    /** Rebinds after a session stop while the provisioning marker remains. */
    fun startIfMarked(context: Context) {
        if (isEnabled(context.applicationContext.filesDir)) {
            runCatching {
                RemoteControlIntegration.startServer(context)
            }
        }
    }

    fun stopServer() {
        RemoteControlAppServer.stop()
    }

    /** Settings switch on. */
    fun allow(context: Context) {
        LabControlHolder.permission?.allow()
        startIfMarked(context)
    }

    /**
     * Settings switch off or banner tap. Closes the listener itself: after an
     * idle expiry there is no session left, so stopAll alone would not.
     */
    fun turnOff() {
        LabControlHolder.permission?.revoke()
        LabControlHolder.manager?.stopAll()
        stopServer()
    }

    /** The user's permission (foreground-service keep-alive). */
    fun isEnabled(filesDir: File): Boolean =
        LabControlHolder.permission?.refresh() ?: RemoteControlKeyLoader.isEnabled(filesDir)

    fun isLabDispatch(): Boolean =
        RemoteControlDispatchContext.isRemoteDispatch()

    fun labEmergencyMessage(context: Context): String =
        context.getString(R.string.route_err_remote_emergency)

    /** Switch-on: the paired-device note below the captions consent. */
    fun captionConsentNote(context: Context): String? =
        context.getString(R.string.remote_control_caption_consent_note)
}
