package org.evensteven.phone.ui.messages

import android.content.Context
import android.telephony.SmsManager

/**
 * Reads the carrier-configured maximum message size. Lives in the
 * smsRoleProof source set only (registered in
 * `META-INF/services/org.evensteven.phone.ui.messages.CarrierMessageSizeCap`);
 * release sources must not touch carrier telephony APIs directly.
 */
class CarrierMessageSizeCapProof : CarrierMessageSizeCap {
    override fun capBytes(context: Context, subscriptionId: Int): Int? = runCatching {
        SmsManager.getSmsManagerForSubscriptionId(subscriptionId)?.carrierConfigValues
            ?.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE, 300_000)
    }.getOrNull()
}
