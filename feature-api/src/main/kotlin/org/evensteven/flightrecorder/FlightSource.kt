package org.evensteven.flightrecorder

/**
 * Fixed source list of a flight-recorder event (issue #744 slice 1, spec B.2).
 *
 * The wire name is the spec's `src` value (`sms.rx`, `radio.service`, ...) and
 * is never free text: an event's source is always one of these entries.
 */
enum class FlightSource(val wire: String) {
    SMS_RX("sms.rx"),
    SMS_TX("sms.tx"),
    MMS_RX("mms.rx"),
    MMS_TX("mms.tx"),
    RADIO_SERVICE("radio.service"),
    RADIO_SIGNAL("radio.signal"),
    RADIO_DATA("radio.data"),
    RADIO_DISPLAY("radio.display"),
    IMS_NET("ims.net"),
    SUB("sub"),
    CARRIER_CONFIG("carrier.config"),
    CALL_CELL("call.cell"),
    CALL_SIP("call.sip"),
    SCREENING("screening"),
    POWER("power"),
    PROC("proc"),
    ROLE("role"),
    NET("net"),
    HEARTBEAT("heartbeat"),
    RECORDER("recorder"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy { it.wire }

        /** Inverse of [wire]: `sms.rx` -> [SMS_RX]. Throws on unknown names. */
        fun fromWire(wire: String): FlightSource =
            requireNotNull(BY_WIRE[wire]) { "unknown flight source '$wire'" }
    }
}
