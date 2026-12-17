package org.evensteven.phone.model

enum class SipMediaEncryption(val shortLabel: String) {
    NONE(""),
    SRTP("SRTP"),
    DTLS("DTLS"),
    ZRTP("ZRTP")
}

enum class SipTransport(val label: String, val defaultPort: Int) {
    UDP("UDP", 5060),
    TCP("TCP", 5060),
    TLS("TLS", 5061)
}

enum class RegistrationState {
    UNREGISTERED,
    REGISTERING,
    REGISTERED,
    ERROR
}
