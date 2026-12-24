package org.evensteven.phone.sip

/**
 * #833: whether a failed call offers "Call again". The button is hidden only when
 * trying again right away is certainly pointless. When in doubt it stays, so a
 * missing cause counts as unknown and keeps the button.
 *
 * SIP status codes, RFC 3261:
 * - 486 (§21.4.24): "The callee's end system was contacted successfully, but the
 *   callee is currently not willing or able to take additional calls at this end system."
 * - 600 (§21.6.1): "The callee's end system was contacted successfully but the
 *   callee is busy and does not wish to take the call at this time."
 * - 603 (§21.6.2): "The callee's machine was successfully contacted but the user
 *   explicitly does not wish to or cannot participate."
 * - 410 (§21.4.11) gone and 604 (§21.6.3) does not exist anywhere: no such number.
 * - 488 (§21.4.26) to a call placed with video is treated like busy.
 *
 * A 404 alone keeps the button: RFC 3398 §7.2.4.1 maps both Q.850 1 (unallocated
 * number) and Q.850 2 and 3 (no route) to 404. Only a received Q.850 1 settles it.
 */
private val POINTLESS_SIP = setOf(486, 600, 603, 604, 410)

/** Q.850: 1 unallocated number, 17 user busy, 21 call rejected. */
private val POINTLESS_Q850 = setOf(1, 17, 21)

/** Android ImsReasonInfo CODE_SIP_*: only for these does its extra code hold the SIP status. */
private val IMS_SIP_CODES = 321..378

private const val SIP_NOT_ACCEPTABLE_HERE = 488
private const val TELECOM_REJECTED = 6
private const val TELECOM_BUSY = 7

fun offersCallAgain(chain: CauseChain, placedWithVideo: Boolean): Boolean {
    if (!isFailureClass(chain)) return false
    if (chain.telecomCode == TELECOM_BUSY || chain.telecomCode == TELECOM_REJECTED) return false

    // RFC 3326 §2: the protocol says which code family a Reason cause belongs to.
    // An unnamed protocol is the older stored form of a Q.850 cause.
    val reasonIsSip = chain.sipReasonProtocol.equals("SIP", ignoreCase = true)
    val reasonIsQ850 = chain.sipReasonProtocol == null ||
        chain.sipReasonProtocol.equals("Q.850", ignoreCase = true)
    val sipCodes = listOfNotNull(
        chain.sipStatus,
        chain.sipReasonCause.takeIf { reasonIsSip },
        chain.imsExtra.takeIf { chain.imsCode?.let { it in IMS_SIP_CODES } == true },
    )
    val q850Codes = listOfNotNull(
        chain.sipReasonCause.takeIf { reasonIsQ850 },
        // Android's precise cause uses the same numbers for these three.
        chain.preciseCause.takeIf { !chain.preciseCauseDefaulted },
    )
    return sipCodes.none { it in POINTLESS_SIP } &&
        q850Codes.none { it in POINTLESS_Q850 } &&
        !(placedWithVideo && SIP_NOT_ACCEPTABLE_HERE in sipCodes)
}
