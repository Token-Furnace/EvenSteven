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
 * - CELLULAR transport: the network's own words (ImsReasonInfo extra message),
 *   else Android's DisconnectCause label, else its description, as the OS
 *   supplied them, else the telecomCode fallback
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
 */
object CallFailureDisplay {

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
        // The network's own words come first (Shri, 24 December 2026).
        val osSupplied = fields?.imsExtraText?.takeIf { it.isNotBlank() }
            ?: fields?.telecomLabel?.takeIf { it.isNotBlank() }
            ?: fields?.telecomDescription?.takeIf { it.isNotBlank() }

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
    // reason text was reported the main line is "Call not connected" with the
    // code line underneath (never code-as-main, never "Call failed"). Two
    // lines only - no three-line layout. Wording below is PENDING-SHRI-RULING;
    // the receipt plumbing is exact verbatim-first.
    // =========================================================================

    /**
     * Main reason line for a failed call: exactly what the OS/network
     * reported, never invented wording. Null when no reason *text* was
     * reported; the caller then shows "Call not connected" as the main line
     * with the code line underneath it (Shri correction 13:32Z: no-reason
     * replaces "Call failed" as main line; code appears once, underneath).
     *
     * SIP: the SIP reason phrase exactly as received (e.g. "Busy Here").
     * No phrase -> null (the bare status belongs on the code line only).
     * Without a SIP status, this app's own reason ("Connection lost") comes first.
     * CELLULAR: the network's own words (ImsReasonInfo extra message), else
     * the Android DisconnectCause label, else description. The reason string is never main-line text
     * (Android: not-for-display/logging; raw details view only).
     */
    fun reasonMain(fields: CallFailureFields?, transport: CallTransportType): String? =
        when (transport) {
            CallTransportType.SIP ->
                fields?.telecomDescription?.takeIf { fields.sipStatus == null && it.isNotBlank() }
                    ?: fields?.sipPhrase?.takeIf { it.isNotBlank() }
            CallTransportType.CELLULAR -> fields?.let {
                it.imsExtraText?.takeIf { it.isNotBlank() }
                    ?: it.telecomLabel?.takeIf { it.isNotBlank() }
                    ?: it.telecomDescription?.takeIf { it.isNotBlank() }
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
     * CELLULAR: "SIP <status>" when the mobile network sent one
     * ([networkSipStatus]), else the reported telecom constant "code N". Null only when there is nothing to report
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
                networkSipStatus(fields?.imsCode, fields?.imsExtra)?.let { "SIP $it" }
                    ?: "code ${fields?.telecomCode ?: 0}"
            }
        }
    }

    /**
     * The SIP status the mobile network sent for a SIM call, or null. Android
     * gives it as the extra code of ImsReasonInfo for its SIP codes (321
     * CODE_SIP_REDIRECTED to 362 CODE_SIP_GLOBAL_ERROR) and for 1515
     * CODE_UNOBTAINABLE_NUMBER, as seen on the S25: "332, 403, Forbidden".
     * Other IMS codes use the extra code for something else.
     * RFC 3261 §7.2: 3xx to 6xx are the final responses that aren't a success.
     */
    fun networkSipStatus(imsCode: Int?, imsExtra: Int?): Int? =
        imsExtra?.takeIf {
            it in 300..699 && ((imsCode != null && imsCode in IMS_SIP_FIRST..IMS_SIP_LAST) || imsCode == IMS_UNOBTAINABLE_NUMBER)
        }

    // ---- "Call not connected" (#833, approved by Shri and Steve 2026-12-23) ----

    /** Android ImsReasonInfo: CODE_SIP_FORBIDDEN, CODE_SIP_NOT_FOUND, CODE_UNOBTAINABLE_NUMBER. */
    private const val IMS_FORBIDDEN = 332
    private const val IMS_NOT_FOUND = 333
    private const val IMS_UNOBTAINABLE_NUMBER = 1515
    private const val IMS_SIP_FIRST = 321
    private const val IMS_SIP_LAST = 362

    /** Q.850 cause 1, unallocated (unassigned) number. */
    private const val Q850_UNALLOCATED_NUMBER = 1

    /** The app's own texts, translated by the caller. Everything else is shown as reported. */
    data class Words(val notConnected: String, val declined: String, val numberNotFound: String, val busy: String)

    /** The two lines of a failed call: [main], and [small] underneath. */
    data class Lines(val main: String, val small: String?)

    /**
     * The two lines shown for a failed call (Shri, 23 and 24 December 2026).
     * [reported] is the reason text as received, [code] the code line.
     *
     * - The number certainly doesn't exist: "Call not connected", with
     *   "Number not found" and the code underneath. That is certain only for
     *   604 (RFC 3261 §21.6.3: "The server has authoritative information that the
     *   user indicated in the Request-URI does not exist anywhere"), 410 (§21.4.11:
     *   "no longer available at the server and no forwarding address is known")
     *   and a received Q.850 cause 1, unallocated number.
     * - 603 (§21.6.2: "the user explicitly does not wish to or cannot
     *   participate"): "Call declined". The standard text "Decline" reads like a
     *   button. It doesn't say who declined: carriers also use 603 when they block.
     * - No text, 403 or 404: "Call not connected", the reported text underneath.
     *   403 (§21.4.4) is "refusing to fulfill it" and doesn't say why. 404
     *   (§21.4.5) should mean that the user doesn't exist, but RFC 3398 §7.2.4.1
     *   also maps "no route" to it, and the S25 reported it for a number that rang
     *   and wasn't answered (IMS 1515 with 404, 22 December 2026).
     * - Anything else: the reason exactly as reported.
     */
    fun lines(
        reported: String?,
        code: String?,
        sipStatus: Int?,
        imsCode: Int?,
        imsExtra: Int?,
        q850Causes: List<Int>,
        words: Words,
    ): Lines {
        val status = sipStatus ?: networkSipStatus(imsCode, imsExtra)
        fun under(text: String?) = listOfNotNull(text, code).joinToString(" · ").ifBlank { null }
        return when {
            status == 604 || status == 410 || Q850_UNALLOCATED_NUMBER in q850Causes ->
                Lines(words.notConnected, under(words.numberNotFound))
            status == 603 -> Lines(words.declined, under(reported))
            // 486 Busy: "The line is busy" main, "SIP 486" code underneath (Shri + Steve).
            // Only for an actual SIP 486, not a SIM/IMS 486 extra code (status may come from
            // networkSipStatus for SIM calls; those keep their own label as main line).
            // A bare 486 without any reason text stays the vague case: "Call not connected".
            sipStatus == 486 && reported != null -> Lines(words.busy, code)
            reported == null || status == 403 || status == 404 ||
                imsCode == IMS_FORBIDDEN || imsCode == IMS_NOT_FOUND ->
                Lines(words.notConnected, under(reported))
            else -> Lines(reported, code)
        }
    }

    /** [lines] for a stored call: Recents and the contact card. */
    fun lines(fields: CallFailureFields?, transport: CallTransportType, words: Words): Lines = lines(
        reported = reasonMain(fields, transport),
        code = codeLine(fields, transport),
        sipStatus = fields?.sipStatus,
        imsCode = fields?.imsCode,
        imsExtra = fields?.imsExtra,
        // Android's precise cause uses the Q.850 number for an unallocated number.
        q850Causes = listOfNotNull(fields?.q850Cause(), fields?.preciseCause?.takeIf { !fields.preciseCauseDefaulted }),
        words = words,
    )
}
