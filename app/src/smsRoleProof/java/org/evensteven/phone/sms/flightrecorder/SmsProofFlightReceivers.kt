package org.evensteven.phone.sms.flightrecorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Telephony
import org.evensteven.flightrecorder.SmsRxCode
import org.evensteven.phone.flightrecorder.FlightRecorderExtraSmsReceivers
import org.evensteven.phone.flightrecorder.FlightRecorderHooks

/**
 * PART C slice 1 (issue #744 spec B.5 last paragraph): the SMS_REJECTED and
 * SIM_FULL receivers, registered by [FlightRecorderHooks.start] only while the
 * mode is on (ServiceLoader seam). The release build finds no implementation,
 * so nothing is registered and nothing records.
 */
class SmsProofFlightReceivers : FlightRecorderExtraSmsReceivers {

    private val rejectedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // One delivery per receiver call: bind a fresh id (which also clears any
            // stale terminal flag on this thread) and clear it afterwards, so a
            // REJECTED/SIM_FULL on main can neither eat the next delivery's terminal
            // nor inherit a stale id (spec B.5 exactly one terminal per intent).
            val rxId = FlightSmsRxRecorder.nextRxId().takeIf { it.isNotEmpty() } ?: "rx-rejected"
            FlightSmsRxRecorder.bindRxId(rxId)
            try {
                val result = runCatching { intent.getIntExtra("result", -1) }.getOrDefault(-1)
                FlightSmsRxRecorder.emit(
                    SmsRxCode.REJECTED,
                    f = mapOf(
                        "result" to result,
                        "result_code" to resultCodeName(result),
                        "sub_id" to subscriptionOf(intent),
                        "extra_names" to runCatching { intent.extras?.keySet()?.toList() }.getOrDefault(emptyList()),
                    ),
                    sub = subscriptionOf(intent),
                    id = rxId,
                )
            } finally {
                FlightSmsRxRecorder.clearRxId()
            }
        }
    }

    private val simFullReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val rxId = FlightSmsRxRecorder.nextRxId().takeIf { it.isNotEmpty() } ?: "rx-simfull"
            FlightSmsRxRecorder.bindRxId(rxId)
            try {
                FlightSmsRxRecorder.emit(
                    SmsRxCode.SIM_FULL,
                    f = mapOf(
                        "extra_names" to runCatching { intent.extras?.keySet()?.toList() }.getOrDefault(emptyList()),
                        "sub_id" to subscriptionOf(intent),
                    ),
                    sub = subscriptionOf(intent),
                    id = rxId,
                )
            } finally {
                FlightSmsRxRecorder.clearRxId()
            }
        }
    }

    override fun register(context: Context?, hooks: FlightRecorderHooks) {
        if (!hooks.recording) return
        val c = context ?: return
        // B.6: listener callbacks run on the recorder executor, never on main.
        val handler = hooks.recorderHandler()
        runCatching {
            c.registerReceiver(rejectedReceiver, IntentFilter(Telephony.Sms.Intents.SMS_REJECTED_ACTION), null, handler)
        }
        runCatching {
            c.registerReceiver(simFullReceiver, IntentFilter(Telephony.Sms.Intents.SIM_FULL_ACTION), null, handler)
        }
    }

    override fun unregister(context: Context?, hooks: FlightRecorderHooks) {
        val c = context ?: return
        runCatching { c.unregisterReceiver(rejectedReceiver) }
        runCatching { c.unregisterReceiver(simFullReceiver) }
    }

    private fun subscriptionOf(intent: Intent): Int? {
        for (key in listOf(
                "android.telephony.extra.SUBSCRIPTION_INDEX",
                android.telephony.TelephonyManager.EXTRA_SUBSCRIPTION_ID,
                "subscription",
            )) {
            val present = runCatching { intent.hasExtra(key) }.getOrDefault(false)
            if (!present) continue
            val v = runCatching { intent.getIntExtra(key, -1) }.getOrDefault(-1)
            if (v >= 0) return v
        }
        return null
    }

    private fun resultCodeName(result: Int): String = when (result) {
        Telephony.Sms.Intents.RESULT_SMS_GENERIC_ERROR -> "RESULT_SMS_GENERIC_ERROR"
        Telephony.Sms.Intents.RESULT_SMS_OUT_OF_MEMORY -> "RESULT_SMS_OUT_OF_MEMORY"
        Telephony.Sms.Intents.RESULT_SMS_UNSUPPORTED -> "RESULT_SMS_UNSUPPORTED"
        Telephony.Sms.Intents.RESULT_SMS_DUPLICATED -> "RESULT_SMS_DUPLICATED"
        Telephony.Sms.Intents.RESULT_SMS_HANDLED -> "RESULT_SMS_HANDLED"
        Telephony.Sms.Intents.RESULT_SMS_DISPATCH_FAILURE -> "RESULT_SMS_DISPATCH_FAILURE"
        Telephony.Sms.Intents.RESULT_SMS_NULL_PDU -> "RESULT_SMS_NULL_PDU"
        Telephony.Sms.Intents.RESULT_SMS_NULL_MESSAGE -> "RESULT_SMS_NULL_MESSAGE"
        Telephony.Sms.Intents.RESULT_SMS_RECEIVED_WHILE_ENCRYPTED -> "RESULT_SMS_RECEIVED_WHILE_ENCRYPTED"
        Telephony.Sms.Intents.RESULT_SMS_DATABASE_ERROR -> "RESULT_SMS_DATABASE_ERROR"
        Telephony.Sms.Intents.RESULT_SMS_INVALID_URI -> "RESULT_SMS_INVALID_URI"
        else -> "RESULT_SMS_$result"
    }
}
