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
}
