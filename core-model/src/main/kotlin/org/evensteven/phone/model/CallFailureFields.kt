package org.evensteven.phone.model

/**
 * Pure-primitives snapshot of a call-end cause, mirroring svc-e's
 * [org.evensteven.phone.sip.CauseChain] field-for-field at the repository
 * boundary so svc-e and the core-model map 1:1.
 *
 * Intentionally contains NO android.* and NO sip-api types: every field is a
 * primitive (Int / String / Long / Boolean) so :core-model stays host-testable
 * on the JVM and the repository boundary never pulls in the SIP engine or the
 * telecom platform API. Platform objects (DisconnectCause, ImsReasonInfo,
 * Reason header) are mapped to these primitives at the capture boundary.
 *
 * All fields are defaulted; [telecomCode] always has a value (0 = UNKNOWN) so
 * a fallback "code N" (the reported constant itself, never an invented
 * sentence) can always be rendered even when nothing else is known.
 */
data class CallFailureFields(
    /** Telecom DisconnectCause.getCode(); 0 = UNKNOWN when no cause is available. Never null. */
    val telecomCode: Int = 0,
    /** Telecom DisconnectCause label, OS-localized as supplied (debug/raw view only). */
    val telecomLabel: String? = null,
    /** Telecom DisconnectCause description, OS-localized as supplied (debug/raw view only). */
    val telecomDescription: String? = null,
    /** Telecom DisconnectCause reason (debug/raw view only). */
    val telecomReason: String? = null,
    /** API 34+ DisconnectCause telephony disconnect cause. */
    val telephonyCause: Int? = null,
    /** True when [telephonyCause] came from a constructor default, not a real telephony cause. */
    val telephonyCauseDefaulted: Boolean = false,
    /** API 34+ DisconnectCause telephony precise disconnect cause. */
    val preciseCause: Int? = null,
    /** True when [preciseCause] came from a constructor default. */
    val preciseCauseDefaulted: Boolean = false,
    /** ImsReasonInfo code. */
    val imsCode: Int? = null,
    /** ImsReasonInfo extra code. */
    val imsExtra: Int? = null,
    /** ImsReasonInfo extra message (debug/raw view only). */
    val imsExtraText: String? = null,
    /** True when no ImsReasonInfo was attached. */
    val imsAbsent: Boolean = true,
    /** SIP final-response status code observed at end, if any. */
    val sipStatus: Int? = null,
    /** SIP reason phrase observed at end, if any. */
    val sipPhrase: String? = null,
    /** SIP Reason header protocol observed at end, if any. */
    val sipReasonProtocol: String? = null,
    /** SIP Reason header cause observed at end, if any. */
    val sipReasonCause: Int? = null,
    /** SIP Reason header text observed at end, if any. */
    val sipReasonText: String? = null,
    /** Whether the end was a provisional-only (non-final) response. */
    val provisionalOnly: Boolean = false,
    /** #833 timeout class key (e.g. noFinal-100only); null when not a class end. */
    val classKey: String? = null,
    /** Wall-clock end time in ms; 0L when unknown. */
    val endedAtMs: Long = 0L,
    /** True when the call was incoming (mirrors sip-api CauseChain.isIncoming). */
    val isIncoming: Boolean = false,
    /** True when the call never connected (mirrors CauseChain.neverConnected). */
    val neverConnected: Boolean = false,
)
