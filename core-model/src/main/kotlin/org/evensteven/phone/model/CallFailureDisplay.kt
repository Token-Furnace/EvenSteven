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
 *   code, then phrase alone, then a raw-fallback "Call failed (code N)".
 *   The Q.850 cause from the Reason header, where present, is appended as a
 *   labelled received cause (wording `Reason Q.850 cause=N "text"` is
 *   PENDING-SHRI-RULING marked below; the plumbing is exact).
 * - CELLULAR transport: Android DisconnectCause label/description OS-localized
 *   as the OS supplied: label, else description, else reason, else the
 *   telecomCode fallback. Never empty -> "Call failed (code N)"
 *   (wording PENDING-SHRI-RULING marked below).
 * - When nothing is known at all (fields null): "Call failed (code 0)" since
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

        val reasonPart = fields?.takeIf { it.sipReasonCause != null }?.let {
            // PENDING-SHRI-RULING: exact "Reason Q.850 cause=N \"text\""
            // wording sanctioned by Shri catalogue issue #833 comment
            // 7924075973 is pending; the labelled-receipt plumbing is exact.
            val text = it.sipReasonText
            if (text?.isNotBlank() == true) " Reason Q.850 cause=${it.sipReasonCause} \"$text\""
            else " Reason Q.850 cause=${it.sipReasonCause}"
        } ?: ""

        return if (base.isNotBlank()) base + reasonPart else "Call failed (code ${code ?: 0})$reasonPart"
    }

    private fun cellularVerbatim(fields: CallFailureFields?): String {
        val code = fields?.telecomCode ?: 0

        // Android DisconnectCause label/description OS-localized as the OS supplied.
        val label = fields?.telecomLabel
        val description = fields?.telecomDescription
        val reason = fields?.telecomReason

        val osSupplied = label?.takeIf { it.isNotBlank() }
            ?: description?.takeIf { it.isNotBlank() }
            ?: reason?.takeIf { it.isNotBlank() }
            ?: null

        return osSupplied?.takeIf { it.isNotBlank() } ?: "Call failed (code $code)"
        // PENDING-SHRI-RULING: "Call failed (code N)" wording sanctioned by
        // Shri catalogue issue #833 comment 7924075973 is pending; the
        // never-empty fallback plumbing is exact.
    }

    // =========================================================================
    // #833 layout pair: reasonMain (main reason line, exactly as reported) +
    // codeLine (small code line under it). Kept alongside verbatimRowText so
    // J1 fields/callers keep compiling; verbatimRowText remains the stored
    // failureVerbatim source of truth.
    //
    // LAYOUT (Steve+Shri): main line = reason text EXACTLY as reported
    // (SIP reason phrase / Android cause text); small line under it = code
    // ("SIP <code>" plus Q.850 cause when the Reason header is present;
    // cellular "code N" family format). Wording below is PENDING-SHRI-RULING;
    // the receipt plumbing is exact verbatim-first.
    // =========================================================================

    /**
     * Main reason line for a failed call: exactly what the OS/network
     * reported, never invented wording. Null when there is nothing to report
     * (caller falls back to the never-empty "Call failed (code N)").
     *
     * SIP: the SIP reason phrase exactly as received (e.g. "Busy Here"),
     * falling back to the bare status code when no phrase is present.
     * CELLULAR: the Android DisconnectCause label/description/reason as the
     * OS supplied it.
     */
    fun reasonMain(fields: CallFailureFields?, transport: CallTransportType): String? =
        when (transport) {
            CallTransportType.SIP -> fields?.let {
                val phrase = it.sipPhrase
                if (!phrase.isNullOrBlank()) phrase else it.sipStatus?.toString()
            }
            CallTransportType.CELLULAR -> fields?.let {
                it.telecomLabel?.takeIf { it.isNotBlank() }
                    ?: it.telecomDescription?.takeIf { it.isNotBlank() }
                    ?: it.telecomReason?.takeIf { it.isNotBlank() }
            }
        }

    /**
     * Small code line shown under the main reason line.
     *
     * SIP: "SIP <status>" plus " Q.850 cause=N" when the Reason header
     * carried a cause (wording PENDING-SHRI-RULING).
     * CELLULAR: interim "code N" family format (Telecom/Telephony) pending
     * the Shri catalogue class-consume ruling (wording PENDING-SHRI-RULING).
     * Null when there is no code to report.
     */
    fun codeLine(fields: CallFailureFields?, transport: CallTransportType): String? {
        return when (transport) {
            CallTransportType.SIP -> {
                val code = fields?.sipStatus ?: return null
                val cause = fields?.sipReasonCause
                val suffix = if (cause != null) " Q.850 cause=$cause" else ""
                "SIP $code$suffix"
            }
            CallTransportType.CELLULAR -> {
                val code = fields?.telecomCode ?: 0
                // PENDING-SHRI-RULING: interim "code N" family format; final
                // wording awaits the Shri catalogue class-consume ruling.
                "code $code"
            }
        }
    }
}
