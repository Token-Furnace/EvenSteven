package org.evensteven.phone.model

/**
 * #833 layout (Steve+Shri): a failure message shows exactly what the
 * network/OS reported.
 *
 * - [main] is the reason text as reported - for SIP, the reason phrase
 *   exactly as received (RFC 3261 §7.2 status-line reason-phrase).
 * - [code] is the small code line under it - for SIP, `SIP 503` plus
 *   `Q.850 34` when an RFC 3326 `Reason` header carried that cause.
 *
 * Neither field ever carries a SIP `Server` header value, and no field is
 * filled from a code-to-phrase table: absent reported text stays absent
 * (the app's own wording covers app-originated states only). Bounded by the
 * producer; presentation only.
 */
data class SipFailureText(
    val main: String,
    val code: String? = null,
)
