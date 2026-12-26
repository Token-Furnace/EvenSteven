package org.evensteven.phone.service

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import org.evensteven.phone.R

/** Wi-Fi or mobile data, as the user reads it; null when offline or another type (#833 "More info"). */
internal fun internetTypeNow(context: Context): String? = runCatching {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
    val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return null
    when {
        // A VPN also reports the network under it.
        caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> context.getString(R.string.connection_wifi)
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> context.getString(R.string.connection_mobile_data)
        else -> null
    }
}.getOrNull()

/** The network type Android reports for calls on the SIM [subscriptionId]; null when it can't be read. */
@SuppressLint("MissingPermission")
internal fun mobileNetworkTypeNow(context: Context, subscriptionId: Int): String? = runCatching {
    val phone = context.getSystemService(TelephonyManager::class.java) ?: return null
    mobileNetworkTypeName(phone.createForSubscriptionId(subscriptionId).voiceNetworkType)
}.getOrNull()

internal fun mobileNetworkTypeName(type: Int): String? = when (type) {
    TelephonyManager.NETWORK_TYPE_NR -> "5G"
    TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
    TelephonyManager.NETWORK_TYPE_IWLAN -> "Wi-Fi"
    TelephonyManager.NETWORK_TYPE_UMTS, TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_HSUPA,
    TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP -> "3G"
    TelephonyManager.NETWORK_TYPE_GSM, TelephonyManager.NETWORK_TYPE_GPRS, TelephonyManager.NETWORK_TYPE_EDGE -> "2G"
    else -> null
}
