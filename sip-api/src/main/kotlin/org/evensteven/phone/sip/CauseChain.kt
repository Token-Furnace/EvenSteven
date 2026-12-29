package org.evensteven.phone.sip

/**
 * Immutable, platform-neutral snapshot of a call-end cause, built at the
 * capture boundary between the Android telecom/framework APIs and the rest of
 * EvenSteven.
 *
 * Capture boundary rule: no Android platform types (android.telecom.DisconnectCause,
 * android.telephony.ImsReasonInfo, ...) may appear inside this object. At the
 * capture boundary the platform objects are mapped to primitives (Int/String
 * fields) and the platform references are dropped. This keeps the chain
 * pure Kotlin (no android.* imports) and host-testable on the JVM.
 *
 * Privacy rule: [telecomLabel], [telecomDescription], [telecomReason] and
 * [imsExtraText] are label/description/reason free text copied as primitives.
 * They are never logged. The failure message shows the label, else the
 * description, else [imsExtraText] (#833); [telecomReason] is never shown as
 * the message. Logcat lines from the capture log cause codes and
 * labels-as-enum-category only.
 *
 * All fields are nullable and defaulted except [telecomCode], which always
 * has a value (0 = UNKNOWN) so a fallback "code N" (the reported constant
 * itself, never an invented sentence) can always be rendered even when
 * nothing else is known.
 */
data class CauseChain(
    /** Telecom DisconnectCause.getCode(); 0 = UNKNOWN when no cause is available. Never null. */
    val telecomCode: Int = 0,
    /** Telecom DisconnectCause label (debug view only, never logged). */
    val telecomLabel: String? = null,
    /** Telecom DisconnectCause description (debug view only, never logged). */
    val telecomDescription: String? = null,
    /** Telecom DisconnectCause reason (debug view only, never logged). */
    val telecomReason: String? = null,
    /** API 34+ DisconnectCause.getTelephonyDisconnectCause() (Int, reflection). */
    val telephonyCause: Int? = null,
    /** API 34+ DisconnectCause.getTelephonyPreciseDisconnectCause() (Int, reflection). */
    val preciseCause: Int? = null,
    /** ImsReasonInfo.getCode() (Int, reflection). */
    val imsCode: Int? = null,
    /** ImsReasonInfo.getExtraCode() (Int, reflection). */
    val imsExtra: Int? = null,
    /** ImsReasonInfo.getExtraMessage() (String; shown only when label and description are empty, never logged). */
    val imsExtraText: String? = null,
    /** SIP final-response status code observed at end, if any. */
    val sipStatus: Int? = null,
    /** SIP reason protocol observed at end, if any. */
    val sipReasonProtocol: String? = null,
    /** SIP reason cause observed at end, if any. */
    val sipReasonCause: Int? = null,
    /** SIP reason text observed at end, if any. */
    val sipReasonText: String? = null,
    /** Whether the end was a provisional-only (non-final) response. */
    val provisionalOnly: Boolean = false,
    /** Wall-clock System.currentTimeMillis() stamp when the call ended; 0L when unknown. */
    val endedAtMs: Long = 0L,
    // #833 svc-e additive defaulted fields (last, positional compatibility).
    /** True when telephonyCause came from the ConnectionService four-arg ctor default, not a real Telephony cause. */
    val telephonyCauseDefaulted: Boolean = false,
    /** True when preciseCause came from the ctor default. */
    val preciseCauseDefaulted: Boolean = false,
    /** True when no ImsReasonInfo was attached. */
    val imsAbsent: Boolean = true,
    /** #833 svc-e timeout class key (e.g. noFinal-100only); null when not a class end. */
    val classKey: String? = null,
    /** Provisional response codes observed app-side (180/183) in order; null when none tracked. */
    val lastProvisionalCodes: List<Int>? = null,
    /** Wait duration INVITE-start to end in ms for the timeout class; 0L when unknown. */
    val waitDurationMs: Long = 0L,
    /** Mapping-row retryAdvice vocabulary string ("retry-later", ...) when class end. */
    val retryAdvice: String? = null,
    /** Mapping-row blame vocabulary string ("network", "far-end", ...) when class end. */
    val blame: String? = null,
    // #833 review B2 additive defaulted fields (last, positional compatibility):
    // producers that know them set them at the capture boundary; legacy/hand-built
    // chains default to outgoing-not-yet-connected-unknown (false/false), which
    // keeps the pre-B2 gate behaviour for chains built without these facts.
    /** True when the call was incoming; incoming ends never surface a failure message. */
    val isIncoming: Boolean = false,
    /** True when the call never connected (no answer/ringing/failed setup); distinguishes a failed outgoing attempt (REMOTE/MISSED/UNKNOWN) from a normal answered hangup (same codes). */
    val neverConnected: Boolean = false,
    // #833 fast-refusal capture: additive defaulted field (last, positional compatibility).
    /** True when 180 Ringing or 183 early media was observed app-side for this attempt. Producers set it only at refusal ends of outgoing never-connected calls; legacy/hand-built chains default false. */
    val farSideRang: Boolean = false,
    // #833 90s no-answer (Shri 27 Dec): additive defaulted field (last, positional compatibility).
    /** True when the app itself ended this unanswered internet (SIP) call at its 90 s ringing limit (KEY_RINGBACK_TIMER_MILLIS_INT = 90000, Android carrier default). Producers set it only for that end; every other end keeps false so the More info line and the failure-class exemption stay scoped to the app-ended unanswered call (Shri: network ends first -> "No answer" with the code received WITHOUT this line). */
    val appEndedRingingLimit: Boolean = false,
)
