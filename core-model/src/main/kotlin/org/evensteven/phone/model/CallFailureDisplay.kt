package org.evensteven.phone.model

/**
 * Pure, Android-free verbatim display for a failed call's row/list text.
 *
 * Implements Steve ruling #833 (comment 20:03:48Z): show exactly what the OS
 * or network reported, no invented wording, never empty.
 *
 * - SIP transport: status code + reason phrase exactly as received
 *   (e.g. "486 Busy Here"), using the [SipEndReason.display] shape
 *   "$code $phrase" when code and phrase are present, falling back to bare
 *   code, then phrase alone, then the reported telecom constant as
 *   "code N" - never an invented sentence (review B3). The Q.850 cause
 *   from the Reason header, where a Q.850-protocol Reason actually carried
 *   it (RFC 3326 §2; RFC 3398 §7.2.4.1 maps Q.850 to SIP, this only echoes
 *   what was received), is appended as a labelled received cause.
 * - CELLULAR transport: Android DisconnectCause label/description OS-localized
 *   as the OS supplied: label, else description, else the network's own
 *   words (ImsReasonInfo extra message), else the telecomCode fallback
 *   "code N". The DisconnectCause reason string is NOT used as
 *   display text (Android documents it as not-for-display/logging); it
 *   stays in the raw fields for the details view only. Never empty:
 *   "code N" is the reported constant itself, not an invented sentence.
 * - When nothing is known at all (fields null): "code 0" since
 *   [CallFailureFields.telecomCode] defaults to 0 = UNKNOWN. Raw fields are
 *   kept so the details screen can still show the full raw cause chain.
 *
 * Wording strings are PENDING-SHRI-RULING; plumbing codes are exact verbatim
 * first. Mapping-table plain-words templates are demoted to
 * classification/logging/debug grouping only and are NOT used here.
 *
 * #833 Shri correction 13:32Z: the vague/unknown main line when no reason was
 * reported is "Call not connected" (replaces "Call failed" as main line),
 * with the code line underneath; surfaces fall back to [NOT_CONNECTED_MAIN]
 * whenever [reasonMain] is null.
 */
object CallFailureDisplay {

    /** #833 Shri correction 13:32Z: main line when no reason text was reported. */
    const val NOT_CONNECTED_MAIN = "Call not connected"

    /**
     * Verbatim row/list text for a failed call, never empty.
     *
     * @param fields the captured failure cause chain, or null when nothing is known.
     * @param transport the call's transport type (SIP or CELLULAR).
     */
    fun verbatimRowText(fields: CallFailureFields?, transport: CallTransportType): String =
        when (transport) {
            CallTransportType.SIP -> sipVerbatim(fields)
            CallTransportType.CELLULAR -> cellularVerbatim(fields)
        }

    private fun sipVerbatim(fields: CallFailureFields?): String {
        val code = fields?.sipStatus
        val phrase = fields?.sipPhrase

        val base = when {
            code != null && phrase?.isNotBlank() == true -> "$code $phrase"
            code != null -> code.toString()
            phrase?.isNotBlank() == true -> phrase!!
            else -> ""
        }

        // RFC 3326 §2: only a Q.850-protocol Reason cause is a Q.850 cause;
        // a SIP-protocol cause is a SIP status code and must never be
        // relabelled Q.850 here (review m2). A null protocol is the legacy
        // stored shape (cause recorded without its protocol) and keeps the
        // historical Q.850 labelling.
        val q850Cause = fields?.q850Cause()
        val reasonPart = if (q850Cause != null) {
            val text = fields?.sipReasonText
            if (text?.isNotBlank() == true) " Reason Q.850 cause=$q850Cause \"$text\""
            else " Reason Q.850 cause=$q850Cause"
        } else ""

        // No phrase and no SIP code: show the reported telecom constant
        // itself ("code N"), never an invented sentence (review B3).
        return if (base.isNotBlank()) base + reasonPart
        else "code ${fields?.telecomCode ?: 0}$reasonPart"
    }

    private fun cellularVerbatim(fields: CallFailureFields?): String {
        val code = fields?.telecomCode ?: 0

        // Android DisconnectCause label/description OS-localized as the OS
        // supplied. The reason string is deliberately NOT display text:
        // Android documents DisconnectCause.reason as not intended for
        // display (logging only); it remains available in raw fields.
        val osSupplied = fields?.telecomLabel?.takeIf { it.isNotBlank() }
            ?: fields?.telecomDescription?.takeIf { it.isNotBlank() }
            ?: fields?.imsExtraText?.takeIf { it.isNotBlank() }

        return osSupplied?.takeIf { it.isNotBlank() } ?: "code $code"
    }

    /**
     * The Q.850 cause value when this snapshot's Reason protocol is Q.850
     * (or unwritten, the legacy stored shape); null for a SIP-protocol or
     * absent cause. RFC 3326 §2 (Q.850 cause parameter); RFC 3398 §7.2.4.1
     * maps Q.850 causes to SIP codes - echoed here, never derived.
     */
    private fun CallFailureFields.q850Cause(): Int? =
        sipReasonCause?.takeIf {
            sipReasonProtocol == null || sipReasonProtocol.equals("Q.850", ignoreCase = true)
        }

    // =========================================================================
    // #833 layout pair: reasonMain (main reason line, exactly as reported) +
    // codeLine (small code line under it). Kept alongside verbatimRowText so
    // J1 fields/callers keep compiling; verbatimRowText remains the stored
    // failureVerbatim source of truth.
    //
    // LAYOUT (Steve+Shri 21 Dec, Shri correction 13:32Z): main line = reason
    // text EXACTLY as reported (SIP reason phrase / Android cause text);
    // small line under it = code ("SIP <code>" plus Q.850 cause when the
    // Reason header is present; cellular "code N" family format). When no
    // reason text was reported the main line is [NOT_CONNECTED_MAIN] with the
    // code line underneath (never code-as-main, never "Call failed"). Two
    // lines only - no three-line layout. Wording below is PENDING-SHRI-RULING;
    // the receipt plumbing is exact verbatim-first.
    // =========================================================================

    /**
     * Main reason line for a failed call: exactly what the OS/network
     * reported, never invented wording. Null when no reason *text* was
     * reported; the caller then shows [NOT_CONNECTED_MAIN] as the main line
     * with the code line underneath it (Shri correction 13:32Z: no-reason
     * replaces "Call failed" as main line; code appears once, underneath).
     *
     * SIP: the SIP reason phrase exactly as received (e.g. "Busy Here").
     * No phrase -> null (the bare status belongs on the code line only).
     * CELLULAR: the Android DisconnectCause label, else description, as
     * the OS supplied it, else the ImsReasonInfo extra message. The reason string is never main-line text
     * (Android: not-for-display/logging; raw details view only).
     */
    fun reasonMain(fields: CallFailureFields?, transport: CallTransportType): String? =
        when (transport) {
            CallTransportType.SIP -> fields?.sipPhrase?.takeIf { it.isNotBlank() }
            CallTransportType.CELLULAR -> fields?.let {
                it.telecomLabel?.takeIf { it.isNotBlank() }
                    ?: it.telecomDescription?.takeIf { it.isNotBlank() }
                    ?: it.imsExtraText?.takeIf { it.isNotBlank() }
            }
        }

    /**
     * Small code line shown under the main reason line.
     *
     * SIP: "SIP <status>", plus " · Q.850 <cause>" (spec format, review m1)
     * only when a Q.850-protocol Reason header carried that cause
     * (RFC 3326 §2; never derived from the SIP code per RFC 3398 §7.2.4.1).
     * With neither status nor phrase reported, the reported telecom
     * constant "code N" (review m3: a FAILED row never shows no reason).
     * CELLULAR: the reported telecom constant "code N" (interim family
     * format, unchanged). Null only when there is nothing to report
     * (no fields, or a phrase-only SIP snapshot).
     */
    fun codeLine(fields: CallFailureFields?, transport: CallTransportType): String? {
        return when (transport) {
            CallTransportType.SIP -> {
                val code = fields?.sipStatus
                if (code != null) {
                    val cause = fields?.q850Cause()
                    val suffix = if (cause != null) " · Q.850 $cause" else ""
                    "SIP $code$suffix"
                } else if (fields != null && fields.sipPhrase.isNullOrBlank()) {
                    "code ${fields.telecomCode}"
                } else {
                    null
                }
            }
            CallTransportType.CELLULAR -> {
                val code = fields?.telecomCode ?: 0
                // Interim "code N" family format (unchanged pending ruling).
                "code $code"
            }
        }
    }

    // =========================================================================
    // #833 vague list (Steve OK 13:59Z, completes Shri 13:32Z/13:48Z):
    // 'Call not connected' main line for (1) no reason text (codes only
    // underneath), (2) 403 SIP+SIM, (3) 404 on SIM calls only. Small line =
    // reported text + code, e.g. 'Forbidden · SIP 403'. SIP 404 keeps
    // 'Not Found' main; clear reasons unchanged. Wording PENDING-SHRI-RULING;
    // plumbing exact.
    // =========================================================================

    /**
     * True when the failure is on the vague list: no reason text was
     * reported, a 403 (SIP response 403 or ImsReasonInfo CODE_SIP_FORBIDDEN
     * 332), or a 404 on a SIM/IMS call (ImsReasonInfo CODE_SIP_NOT_FOUND
     * 333). SIP-engine 404 (status 404, no IMS code) keeps 'Not Found'.
     */
    fun isVagueReason(fields: CallFailureFields?, transport: CallTransportType): Boolean {
        if (fields == null) return true
        if (reasonMain(fields, transport) == null) return true
        if (fields.sipStatus == 403 || fields.imsCode == 332) return true
        if (fields.imsCode == 333) return true
        return false
    }

    /**
     * Main line for a failed call under the vague list: [NOT_CONNECTED_MAIN]
     * for vague failures, otherwise exactly what the OS/network reported
     * ([reasonMain], never empty).
     */
    fun mainLine(fields: CallFailureFields?, transport: CallTransportType): String =
        if (isVagueReason(fields, transport)) NOT_CONNECTED_MAIN
        else reasonMain(fields, transport) ?: NOT_CONNECTED_MAIN

    /**
     * Small line under the main line: for vague failures with reported text
     * the reported text plus the code (e.g. 'Forbidden · SIP 403'); vague
     * without reported text keeps codes only; clear failures keep [codeLine].
     */
    fun smallLine(fields: CallFailureFields?, transport: CallTransportType): String? {
        val code = codeLine(fields, transport)
        if (!isVagueReason(fields, transport)) return code
        val reported = reasonMain(fields, transport)?.takeIf { it.isNotBlank() }
        return when {
            reported != null && code != null -> "$reported · $code"
            else -> reported ?: code
        }
    }
}
