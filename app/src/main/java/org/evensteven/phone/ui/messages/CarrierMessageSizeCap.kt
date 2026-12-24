package org.evensteven.phone.ui.messages

import android.content.Context
import java.util.ServiceLoader

/**
 * Carrier message-size cap seam (#1150), same pattern as
 * [org.evensteven.phone.flightrecorder.FlightSmsStateReader]: the only
 * implementation lives in the smsRoleProof source set, which is the only
 * build allowed to read carrier config. Other builds find no
 * implementation and the caller falls back to the default cap.
 */
interface CarrierMessageSizeCap {
    /** The carrier-configured maximum carrier message size in bytes, or null when it cannot be read. */
    fun capBytes(context: Context, subscriptionId: Int): Int?

    companion object {
        fun load(loader: ClassLoader?): CarrierMessageSizeCap? =
            runCatching { ServiceLoader.load(CarrierMessageSizeCap::class.java, loader).firstOrNull() }.getOrNull()
    }
}
