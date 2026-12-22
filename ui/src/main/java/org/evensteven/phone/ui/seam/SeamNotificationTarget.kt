package org.evensteven.phone.ui.seam

import org.evensteven.phone.model.CallTransportType
import org.evensteven.phone.telecom.cellularActionUri

data class NotificationTarget(val id: String, val transport: CallTransportType)

// The app-side sipActionUri stays app-side (#20); the SIP data-URI scheme it
// derives is mirrored here so this pure matcher stays self-contained in :ui.
private fun sipActionUri(id: String): String = "evensteven:sip/$id"

fun notificationTarget(id: String?, transport: String?, data: String?): NotificationTarget? {
    if (id.isNullOrBlank()) return null
    return when (transport) {
        CallTransportType.CELLULAR.name -> {
            if (data != cellularActionUri(id)) return null
            NotificationTarget(id, CallTransportType.CELLULAR)
        }
        CallTransportType.SIP.name -> {
            if (data != sipActionUri(id)) return null
            NotificationTarget(id, CallTransportType.SIP)
        }
        else -> null
    }
}
