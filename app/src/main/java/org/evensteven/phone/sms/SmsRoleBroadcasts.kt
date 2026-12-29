package org.evensteven.phone.sms

import android.provider.Telephony

/**
 * #1509 policy boundary: the default-texting-app broadcast action lives here so
 * the Messages wiring outside the sms package never names Telephony.Sms.
 */
object SmsRoleBroadcasts {
    val defaultSmsPackageChanged: String =
        Telephony.Sms.Intents.ACTION_DEFAULT_SMS_PACKAGE_CHANGED
}
