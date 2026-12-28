package org.evensteven.phone.sms

import android.content.Context
import android.provider.Telephony

/** The current texting app's package, or null when Android names none. */
fun defaultSmsPackage(context: Context): String? =
    runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
