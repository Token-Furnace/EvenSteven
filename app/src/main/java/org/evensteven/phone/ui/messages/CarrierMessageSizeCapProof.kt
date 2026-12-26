package org.evensteven.phone.ui.messages

import android.content.Context
import android.telephony.SmsManager

/**
 * Reads the carrier-configured maximum message size (registered in
 * `META-INF/services/org.evensteven.phone.ui.messages.CarrierMessageSizeCap`);
 * carrier config reads stay confined to this cap reader.
 */
class CarrierMessageSizeCapProof : CarrierMessageSizeCap {
    override fun capBytes(context: Context, subscriptionId: Int): Int? = runCatching {
        SmsManager.getSmsManagerForSubscriptionId(subscriptionId)?.carrierConfigValues
            ?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300_000)
    }.getOrNull()
}
