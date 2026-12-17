package org.evensteven.phone.model

enum class CallTransportType {
    CELLULAR,
    SIP
}

enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED,
    REJECTED,
    BLOCKED,
    ANSWERED_ELSEWHERE,
    VOICEMAIL,
    UNKNOWN
}

enum class CallerNameSource {
    CONTACT,
    NETWORK,
    SIP_FROM,
    SYSTEM_CACHED,
    NUMBER,
    CONFERENCE,
    UNKNOWN
}
