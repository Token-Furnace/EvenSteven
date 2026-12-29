package org.evensteven.phone.voicemail

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.telephony.VisualVoicemailSmsFilterSettings
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.voicemail.omtp.OmtpConstants

/**
 * Everything visual voicemail asks of the phone line and of the apps beside it. In one place, so
 * that a test can stand in for it: no test may send a text or change a real line.
 */
internal interface VoicemailLine {
    /** The SIMs whose carrier is supported. */
    fun sims(): List<Pair<Int, VoicemailCarrier>>
    fun carrier(subId: Int): VoicemailCarrier?
    /** The provider's name as the SIM gives it, for texts shown to the user. */
    fun providerName(subId: Int): String?
    fun isDefaultDialer(): Boolean
    fun samsungVoicemail(): SamsungVoicemailState
    fun setFilter(subId: Int, carrier: VoicemailCarrier)
    fun clearFilter(subId: Int)
    fun sendText(subId: Int, number: String, text: String, sent: Intent)
}

@SuppressLint("MissingPermission")
internal class AndroidVoicemailLine(private val app: Context) : VoicemailLine {
    private fun phone(subId: Int): TelephonyManager =
        app.getSystemService(TelephonyManager::class.java).createForSubscriptionId(subId)

    override fun sims(): List<Pair<Int, VoicemailCarrier>> = runCatching {
        app.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty()
            .mapNotNull { sim -> carrier(sim.subscriptionId)?.let { sim.subscriptionId to it } }
    }.getOrDefault(emptyList())

    override fun carrier(subId: Int): VoicemailCarrier? = voicemailCarrierFor(phone(subId).simCarrierId)

    override fun providerName(subId: Int): String? =
        runCatching { phone(subId).simCarrierIdName ?: phone(subId).simOperatorName }.getOrNull()
            ?.toString()?.takeIf { it.isNotBlank() }

    override fun isDefaultDialer(): Boolean = DefaultDialerHelper.isDefaultDialer(app)

    override fun samsungVoicemail(): SamsungVoicemailState = samsungVoicemailState { name, flags ->
        app.packageManager.getApplicationInfo(name, flags).flags
    }

    override fun setFilter(subId: Int, carrier: VoicemailCarrier) = phone(subId).setVisualVoicemailSmsFilterSettings(
        VisualVoicemailSmsFilterSettings.Builder()
            .setClientPrefix(OmtpConstants.DEFAULT_CLIENT_PREFIX)
            // Any port: a carrier may also answer with ordinary texts. Only its own number
            // counts, so that nobody else can point the app at another server.
            .setDestinationPort(VisualVoicemailSmsFilterSettings.DESTINATION_PORT_ANY)
            .setOriginatingNumbers(listOf(carrier.activationNumber))
            .build(),
    )

    override fun clearFilter(subId: Int) {
        runCatching { phone(subId).setVisualVoicemailSmsFilterSettings(null) }
    }

    /** Port 0 means an ordinary text, which is what Telus expects. */
    override fun sendText(subId: Int, number: String, text: String, sent: Intent) = phone(subId).sendVisualVoicemailSms(
        number, 0, text, PendingIntent.getBroadcast(app, 0, sent, PendingIntent.FLAG_IMMUTABLE),
    )
}
