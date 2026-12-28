package org.evensteven.phone.labcontrol

import android.content.Context
import org.evensteven.phone.EvenStevenApp
import java.io.File

/**
 * Switch-off variant of the neutral lab-control seam (see the switch-on
 * variant in src/remoteControlOn and docs/REMOTE-CONTROL.md). Switch-off
 * artifacts carry no
 * remote-control server, session manager, key store/loader, switch or
 * banner: every entry point is a no-op, and a provisioning marker left
 * on an upgraded phone is never even read, so it has no effect here.
 */
object LabControl {

    fun init(app: EvenStevenApp) = Unit

    fun startServer(context: Context): Boolean = false

    fun startIfMarked(context: Context) = Unit

    fun stopServer() = Unit

    fun isEnabled(filesDir: File): Boolean = false

    fun isLabDispatch(): Boolean = false

    fun labEmergencyMessage(context: Context): String = ""

    /** Switch-off: no paired-device note (release users never see it). */
    fun captionConsentNote(context: Context): String? = null
}
