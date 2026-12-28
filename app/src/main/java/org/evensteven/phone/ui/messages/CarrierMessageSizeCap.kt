package org.evensteven.phone.ui.messages

import android.content.Context
import java.util.ServiceLoader

/**
 * Carrier message-size cap seam (#1150), same pattern as
 * [org.evensteven.phone.flightrecorder.FlightSmsStateReader]: the only
 * implementation reads carrier config in every build now; the caller
 * falls back to the default cap when it reports none.
 */
interface CarrierMessageSizeCap {
    /** The carrier-configured maximum carrier message size in bytes, or null when it cannot be read. */
    fun capBytes(context: Context, subscriptionId: Int): Int?

    companion object {
        fun load(loader: ClassLoader?): CarrierMessageSizeCap? =
            runCatching { ServiceLoader.load(CarrierMessageSizeCap::class.java, loader).firstOrNull() }.getOrNull()
    }
}
