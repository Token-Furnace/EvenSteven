package org.evensteven.phone.flightrecorder

import android.content.BroadcastReceiver
import android.content.Context
import android.os.Handler
import java.util.ServiceLoader

/** The platform's answer about the default SMS app; [name] is null when none is set. */
data class FlightSmsPackage(val name: String?)

/**
 * ServiceLoader seam for every read of carrier SMS state (role, default app,
 * raw table), same pattern as [FlightRecorderExtraSmsReceivers]. The only
 * implementation lives in the smsRoleProof source set. Release builds find
 * none and record these fields as [UNAVAILABLE].
 */
interface FlightSmsStateReader {
    /** Null when the platform could not answer. */
    fun roleHeld(context: Context): Boolean?
    fun defaultPackage(context: Context): FlightSmsPackage?
    fun rawTable(context: Context, nowWallMs: Long): FlightRawSnapshot

    /** Registers for default-SMS-app changes and returns the receiver to unregister. */
    fun registerDefaultPackageReceiver(
        context: Context,
        receiver: HooksBroadcastReceiver,
        handler: Handler?,
    ): BroadcastReceiver

    companion object {
        /** Recorded in place of a value this build cannot read. */
        const val UNAVAILABLE = "unavailable"

        /** Key under which the reader passes the platform's "you are the default app" flag. */
        const val KEY_IS_DEFAULT_APP = "is_default_sms_app"

        fun load(loader: ClassLoader?): FlightSmsStateReader? =
            runCatching { ServiceLoader.load(FlightSmsStateReader::class.java, loader).firstOrNull() }.getOrNull()
    }
}
