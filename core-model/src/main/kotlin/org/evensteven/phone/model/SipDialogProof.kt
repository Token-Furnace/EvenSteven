package org.evensteven.phone.model

/**
 * Single-dialog proof correlation (issue #54).
 *
 * A run is accepted only when every evidence segment — authenticated
 * signaling, the answered dialog, relay-selected protected media in both
 * directions, and teardown — carries the *same* dialog id. Evidence
 * combined from different calls is rejected, and any missing terminal
 * evidence is reported as [SipDialogProofOutcome.Unknown] with the exact
 * reason instead of being rounded up to a pass. Segments carry sanitized
 * outcomes only (booleans and the correlation id): never addresses, host
 * names, keys, or media content.
 *
 * The JVM fixture drives the Baresip engine through its fake port; the native
 * Linphone SDK cannot run there, so LINPHONE evidence is rejected as
 * [SipDialogProofUnknown.UNSUPPORTED_ENGINE] — a future device fixture
 * for Linphone must revisit that gate explicitly rather than inherit
 * a pass.
 */

/** Engine a fixture run targets. The JVM fixture supports Baresip only. */
enum class SipDialogProofEngine {
    BARESIP,
    LINPHONE,
}

/** Why a dialog proof did not reach Accepted. Checked in declaration order. */
enum class SipDialogProofUnknown {
    /** The fixture cannot drive this engine (native SDK unavailable here). */
    UNSUPPORTED_ENGINE,

    /** No dialog exists: registration completed but no call was answered. */
    REGISTRATION_ONLY,

    /** Signaling segment absent (and not a registration-only run). */
    MISSING_SIGNALING,

    /** Signaling was not authenticated TLS via SOCKS5. */
    UNAUTHENTICATED_SIGNALING,

    /** The dialog was never answered. */
    UNANSWERED_DIALOG,

    /** A segment carries a different (or blank) dialog id. */
    DIALOG_MISMATCH,

    /** Media segment absent. */
    MISSING_MEDIA,

    /** Media flowed but no TURN relay was selected (direct media). */
    DIRECT_MEDIA_NOT_RELAYED,

    /** Exactly one direction carried protected media. */
    ONE_WAY_MEDIA,

    /** Neither direction carried protected media. */
    UNPROTECTED_MEDIA,

    /** Teardown segment absent. */
    MISSING_TEARDOWN,

    /** Teardown segment present but incomplete. */
    INCOMPLETE_TEARDOWN,
}

sealed interface SipDialogProofOutcome {
    /** Every segment correlated on one dialog and satisfied its condition. */
    data class Accepted(val dialogId: String) : SipDialogProofOutcome

    /** Proof incomplete or contradicted; [reason] names the first failed check. */
    data class Unknown(val reason: SipDialogProofUnknown) : SipDialogProofOutcome
}

/** Authenticated-signaling + answered-dialog evidence for one dialog. */
data class SipDialogSignaling(
    val dialogId: String,
    val authenticatedTlsViaSocks5: Boolean,
    val answered: Boolean,
)

/** Media evidence for one dialog: relay selection + per-direction protection. */
data class SipDialogMedia(
    val dialogId: String,
    val relaySelected: Boolean,
    val protectedOutbound: Boolean,
    val protectedInbound: Boolean,
)

/** Teardown evidence for one dialog. */
data class SipDialogTeardown(
    val dialogId: String,
    val complete: Boolean,
)

/**
 * All segments of one candidate run. [registrationOnly] marks a run that
 * ended after registration with no dialog; it takes precedence over a
 * missing-signaling report so the negative control reads honestly.
 */
data class SipDialogEvidence(
    val engine: SipDialogProofEngine = SipDialogProofEngine.BARESIP,
    val registrationOnly: Boolean = false,
    val signaling: SipDialogSignaling? = null,
    val media: SipDialogMedia? = null,
    val teardown: SipDialogTeardown? = null,
)

/**
 * Correlates one run's segments. Checks run in [SipDialogProofUnknown]
 * declaration order; the first failure wins, so a mismatched dialog is
 * reported even when later segments are also incomplete.
 */
fun evaluateSipDialogProof(evidence: SipDialogEvidence): SipDialogProofOutcome {
    fun unknown(reason: SipDialogProofUnknown) = SipDialogProofOutcome.Unknown(reason)

    if (evidence.engine == SipDialogProofEngine.LINPHONE) {
        return unknown(SipDialogProofUnknown.UNSUPPORTED_ENGINE)
    }

    val signaling = evidence.signaling
        ?: return unknown(
            if (evidence.registrationOnly) {
                SipDialogProofUnknown.REGISTRATION_ONLY
            } else {
                SipDialogProofUnknown.MISSING_SIGNALING
            }
        )
    if (signaling.dialogId.isBlank()) return unknown(SipDialogProofUnknown.DIALOG_MISMATCH)
    if (!signaling.authenticatedTlsViaSocks5) {
        return unknown(SipDialogProofUnknown.UNAUTHENTICATED_SIGNALING)
    }
    if (!signaling.answered) return unknown(SipDialogProofUnknown.UNANSWERED_DIALOG)

    val media = evidence.media ?: return unknown(SipDialogProofUnknown.MISSING_MEDIA)
    if (media.dialogId != signaling.dialogId) {
        return unknown(SipDialogProofUnknown.DIALOG_MISMATCH)
    }
    if (!media.relaySelected) return unknown(SipDialogProofUnknown.DIRECT_MEDIA_NOT_RELAYED)
    if (media.protectedOutbound && media.protectedInbound) {
        // Both directions protected; continue to teardown.
    } else if (media.protectedOutbound || media.protectedInbound) {
        return unknown(SipDialogProofUnknown.ONE_WAY_MEDIA)
    } else {
        return unknown(SipDialogProofUnknown.UNPROTECTED_MEDIA)
    }

    val teardown = evidence.teardown ?: return unknown(SipDialogProofUnknown.MISSING_TEARDOWN)
    if (teardown.dialogId != signaling.dialogId) {
        return unknown(SipDialogProofUnknown.DIALOG_MISMATCH)
    }
    if (!teardown.complete) return unknown(SipDialogProofUnknown.INCOMPLETE_TEARDOWN)

    return SipDialogProofOutcome.Accepted(signaling.dialogId)
}
