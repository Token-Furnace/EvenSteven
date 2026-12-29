package org.evensteven.phone.sms

import android.content.Intent
import android.os.Bundle
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.provider.Telephony

/** Validated identity and body of one carrier data-SMS broadcast. */
internal data class CarrierDataText(val subscriptionId: Int, val sender: String, val body: String)

/**
 * The voicemail port receiver is exported by Android's SMS system. Keep all carrier-SMS decoding
 * and identity checks in the sms package, and reject the entire broadcast before its caller can
 * change voicemail state or schedule mailbox work.
 */
internal object CarrierDataSmsGate {
    const val VOICEMAIL_DATA_PORT = 5499

    fun read(intent: Intent, expectedSubscriptionId: Int): CarrierDataText? {
        if (intent.action != Telephony.Sms.Intents.DATA_SMS_RECEIVED_ACTION) return null
        if (!validSubscription(expectedSubscriptionId)) return null
        val extras = intent.extras ?: return null
        val subscriptionId = receivedSubscription(extras) ?: return null
        if (subscriptionId != expectedSubscriptionId) return null

        val pdus = extras.get("pdus") as? Array<*> ?: return null
        if (pdus.isEmpty()) return null
        val messages = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull()
            ?.filterNotNull() ?: return null
        val sender = messages.firstOrNull()?.originatingAddress?.takeIf(String::isNotBlank) ?: return null
        val senders = messages.map { it.originatingAddress.orEmpty() }
        val port = intent.data?.port ?: return null
        if (!accepted(expectedSubscriptionId, listOf(subscriptionId), senders, port,
                VOICEMAIL_DATA_PORT, pdus.size, messages.size)) return null
        val chunks = messages.map { it.userData ?: return null }
        val body = chunks.fold(ByteArray(0), ByteArray::plus).decodeToString()
        return CarrierDataText(subscriptionId, sender, body)
    }

    internal fun accepted(expectedSubscriptionId: Int, receivedSubscriptionIds: List<Int>,
                          senders: List<String>, receivedPort: Int, expectedPort: Int,
                          pduCount: Int, decodedPartCount: Int): Boolean =
        validSubscription(expectedSubscriptionId) &&
            receivedSubscriptionIds.isNotEmpty() &&
            receivedSubscriptionIds.all { validSubscription(it) && it == expectedSubscriptionId } &&
            senders.isNotEmpty() && senders.first().isNotBlank() && senders.all { it == senders.first() } &&
            receivedPort == expectedPort &&
            pduCount > 0 && pduCount == decodedPartCount

    private fun validSubscription(id: Int): Boolean =
        id >= 0 && id != SubscriptionManager.DEFAULT_SUBSCRIPTION_ID

    @Suppress("DEPRECATION")
    private fun receivedSubscription(extras: Bundle): Int? {
        var matched: Int? = null
        for (key in listOf(TelephonyManager.EXTRA_SUBSCRIPTION_ID,
            SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, "subscription")) {
            if (!extras.containsKey(key)) continue
            val raw = when (val field = extras.get(key)) {
                is Int -> field.toLong()
                is Long -> field
                else -> return null
            }
            if (raw < 0 || raw >= SubscriptionManager.DEFAULT_SUBSCRIPTION_ID.toLong()) return null
            val id = raw.toInt()
            if (matched != null && matched != id) return null
            matched = id
        }
        return matched
    }
}
