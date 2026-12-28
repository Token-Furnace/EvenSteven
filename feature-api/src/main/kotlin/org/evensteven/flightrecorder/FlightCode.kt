package org.evensteven.flightrecorder

/**
 * One event code (issue #744 slice 1, spec B.2).
 *
 * `code` is a fixed list per source, never free text: every code is an entry of
 * the per-source enum that belongs to [source]. The wire name is the enum
 * entry's name (`DELIVER_INTENT`, `EXIT_ROLE_LOST`, ...).
 *
 * Sources owned by later slices carry an empty enum here ("marked future");
 * their codes are added by those slices and stay free of this slice.
 */
sealed interface FlightCode {
    /** The source this code belongs to; must equal the event's [FlightEvent.src]. */
    val source: FlightSource
}

// ---------------------------------------------------------------------------
// slice 1 sources
// ---------------------------------------------------------------------------

/** `sms.rx` codes: every step and every exit of the receive path (spec B.5). */
enum class SmsRxCode(override val source: FlightSource = FlightSource.SMS_RX) : FlightCode {
    DELIVER_INTENT,
    EXIT_NOT_SMS_ACTION,
    ROLE_HELD,
    EXIT_ROLE_LOST,
    EXIT_GATE_EXCEPTION,
    QUEUED,
    EXIT_EXECUTOR_REJECTED,
    WORKER_START,
    DECODED,
    EXIT_DECODE_FAILED,
    EXIT_BAD_SUBSCRIPTION,
    EXIT_PART_MISMATCH,
    EXIT_NO_WIRE_IDENTITY,
    EXIT_REPLAY_DUPLICATE,
    EXIT_PART_CONFLICT,
    EXIT_PART_ABORTED,
    EXIT_ROLE_LOST_MIDWAY,
    ASSEMBLED,
    PART_PENDING,
    JOURNAL_RESERVED,
    EXIT_JOURNAL_DUPLICATE,
    APP_STORE_SAVED,
    PROVIDER_INSERTED,
    EXIT_PROVIDER_ROW_EXISTS,
    EXIT_ATTEMPT_REFUSED,
    EXIT_PROVIDER_INSERT_FAILED,
    EXIT_SECURITY_EXCEPTION,
    EXIT_PROVIDER_IDENTITY,
    STORED,
    EXIT_ACK_DUPLICATE,
    EXIT_HELD_UNCERTAIN,
    ALERT_POSTED,
    ALERT_SUPPRESSED,
    EXIT_EXCEPTION,
    FINISHED,
    REJECTED,
    SIM_FULL,
    /** Delivery-runtime screening blocked the message before provider insert (spec B.5 early-return rule). */
    EXIT_SCREENING_BLOCKED,
    /** Class-0 flash text shown and deliberately not stored (terminal, PR #1098). */
    FLASH_DISPLAYED,
    ;
}

/** `mms.rx` codes: the WAP-push receive path of slice 1 (spec B.5 last paragraph). */
enum class MmsRxCode(override val source: FlightSource = FlightSource.MMS_RX) : FlightCode {
    WAP_PUSH_INTENT,
    EXIT_NOT_WAP_PUSH,
    EXIT_ROLE_LOST,
    EXIT_GATE_EXCEPTION,
    QUEUED,
    EXIT_EXECUTOR_REJECTED,
    WORKER_START,
    EXIT_EXCEPTION,
    FINISHED,
    EXIT_ROLE_LOST_MIDWAY,
    EXIT_NO_DATA,
    EXIT_UNPARSED,
    EXIT_KNOWN_RETRY,
    EXIT_FETCH_IN_FLIGHT,
    EXIT_FETCH_NO_MANAGER,
    EXIT_FETCH_FAILED,
    FETCH_STARTED,
    /** Consent-gated drop before Agree: nothing stored, no-content notice only. */
    EXIT_CONSENT_GATED,
    ;
}

/** `radio.service` codes: ServiceState listener records (slice 1 hooks). */
enum class RadioServiceCode(override val source: FlightSource = FlightSource.RADIO_SERVICE) : FlightCode {
    STATE_CHANGED,
    REG_INFO_CHANGED,
    ;
}

/** `radio.display` codes: DisplayInfo listener records (slice 1 hooks). */
enum class RadioDisplayCode(override val source: FlightSource = FlightSource.RADIO_DISPLAY) : FlightCode {
    DISPLAY_INFO_CHANGED,
    ;
}

/** `ims.net` codes: the IMS network callback (spec A.2 substitute 2). */
enum class ImsNetCode(override val source: FlightSource = FlightSource.IMS_NET) : FlightCode {
    NET_IMS_UP,
    NET_IMS_LOST,
    ;
}

/** `sub` codes: subscription listener records (slice 1 hooks). */
enum class SubCode(override val source: FlightSource = FlightSource.SUB) : FlightCode {
    SUBSCRIPTIONS_CHANGED,
    DEFAULT_SMS_SUB_CHANGED,
    ACTIVE_DATA_SUB_CHANGED,
    ;
}

/** `role` codes: role-holder records (slice 1 hooks). */
enum class RoleCode(override val source: FlightSource = FlightSource.ROLE) : FlightCode {
    ROLE_HELD,
    ROLE_LOST,
    DEFAULT_SMS_PACKAGE_CHANGED,
    ;
}

/** `proc` codes: process records; slice 1 owns [EXIT] (spec B.3 exit history). */
enum class ProcCode(override val source: FlightSource = FlightSource.PROC) : FlightCode {
    EXIT,
    ;
}

/** `heartbeat` codes (spec B.7). */
enum class HeartbeatCode(override val source: FlightSource = FlightSource.HEARTBEAT) : FlightCode {
    BEAT,
    QUIET,
    ;
}

/** `recorder` codes: recorder-internal records (spec B.3/B.4). */
enum class RecorderCode(override val source: FlightSource = FlightSource.RECORDER) : FlightCode {
    DROPPED,
    PROCESS_START,
    MARK,
    ;
}

// ---------------------------------------------------------------------------
// sources owned by later slices: empty here, their codes are "marked future"
// ---------------------------------------------------------------------------

enum class SmsTxCode(override val source: FlightSource = FlightSource.SMS_TX) : FlightCode {
    ;
}

enum class MmsTxCode(override val source: FlightSource = FlightSource.MMS_TX) : FlightCode {
    ;
}

enum class RadioSignalCode(override val source: FlightSource = FlightSource.RADIO_SIGNAL) : FlightCode {
    ;
}

enum class RadioDataCode(override val source: FlightSource = FlightSource.RADIO_DATA) : FlightCode {
    ;
}

enum class CarrierConfigCode(override val source: FlightSource = FlightSource.CARRIER_CONFIG) : FlightCode {
    ;
}

enum class CallCellCode(override val source: FlightSource = FlightSource.CALL_CELL) : FlightCode {
    ;
}

enum class CallSipCode(override val source: FlightSource = FlightSource.CALL_SIP) : FlightCode {
    ;
}

enum class ScreeningCode(override val source: FlightSource = FlightSource.SCREENING) : FlightCode {
    ;
}

enum class PowerCode(override val source: FlightSource = FlightSource.POWER) : FlightCode {
    ;
}

enum class NetCode(override val source: FlightSource = FlightSource.NET) : FlightCode {
    ;
}
