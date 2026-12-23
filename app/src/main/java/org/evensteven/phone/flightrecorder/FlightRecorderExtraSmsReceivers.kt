package org.evensteven.phone.flightrecorder

import android.content.Context

/**
 * ServiceLoader seam for the SMS-side receivers of slice 1 (issue #744 spec
 * B.8 slice-1 bullet: "all sms.rx and mms.rx records of B.5").
 *
 * The SMS receive path lives in the smsRoleProof source set, which the default
 * build does not compile; this main-source seam is how that flavor registers
 * its receivers while the mode is on and tears them down in stop. The release
 * build finds no implementation: nothing is registered, nothing records.
 *
 * [FlightRecorderHooks.start] loads every implementation and calls register;
 * [FlightRecorderHooks.stop] calls unregister on the same instances.
 */
interface FlightRecorderExtraSmsReceivers {

    /** Register receivers (and hook the SMS receive path) while mode is on. */
    fun register(context: Context?, hooks: FlightRecorderHooks)

    /** Unregister everything register() created. */
    fun unregister(context: Context?, hooks: FlightRecorderHooks)
}
