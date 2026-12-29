package org.evensteven.phone.model

import android.content.Context
import androidx.annotation.StringRes
import org.evensteven.feature.FeatureAction
import org.evensteven.phone.R
import org.evensteven.phone.screening.scamcallcheck.ScamCallCheckParse
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.RejectReason
import org.evensteven.phone.screening.CallerPresentation as ScreeningCallerPresentation

/**
 * App-side localized-label resolvers (#20 slice 2): the shared enums carry a
 * de-resourced stable [labelKey]; every mapping below resolves that key to the
 * app string resource. Same strings, same locales, same null-means-no-label
 * semantics as the removed app-side `labelRes` extensions. Resolvers are
 * keyed by the enum entry name so an entry rename fails compilation here.
 */

@StringRes
fun registrationStateLabelRes(key: String): Int = when (key) {
    RegistrationState.UNREGISTERED.name -> R.string.reg_unregistered
    RegistrationState.REGISTERING.name -> R.string.reg_registering
    RegistrationState.REGISTERED.name -> R.string.reg_registered
    RegistrationState.ERROR.name -> R.string.reg_error
    else -> error("Unmapped RegistrationState label key: $key")
}

@StringRes
fun callPhaseLabelRes(key: String): Int = when (key) {
    CallPhase.IDLE.name -> R.string.phase_ended
    CallPhase.DIALING.name -> R.string.phase_dialing
    CallPhase.RINGING.name -> R.string.phase_ringing
    CallPhase.INCOMING.name -> R.string.phase_incoming
    CallPhase.CONNECTING.name -> R.string.phase_connecting
    CallPhase.ACTIVE.name -> R.string.phase_active
    CallPhase.ON_HOLD.name -> R.string.phase_on_hold
    CallPhase.DISCONNECTING.name -> R.string.phase_disconnecting
    CallPhase.ENDED.name -> R.string.phase_ended
    else -> error("Unmapped CallPhase label key: $key")
}

@StringRes
fun audioRouteLabelRes(key: String): Int = when (key) {
    AudioRoute.EARPIECE.name -> R.string.audio_earpiece
    AudioRoute.SPEAKER.name -> R.string.audio_speaker
    AudioRoute.BLUETOOTH.name -> R.string.audio_bluetooth
    AudioRoute.WIRED_HEADSET.name -> R.string.audio_headset
    else -> error("Unmapped AudioRoute label key: $key")
}

@StringRes
fun sipMediaEncryptionLabelRes(key: String): Int = when (key) {
    SipMediaEncryption.NONE.name -> R.string.enc_none
    SipMediaEncryption.SRTP.name -> R.string.enc_srtp
    SipMediaEncryption.DTLS.name -> R.string.enc_dtls
    SipMediaEncryption.ZRTP.name -> R.string.enc_zrtp
    else -> error("Unmapped SipMediaEncryption label key: $key")
}

@StringRes
fun mediaRelayPolicyLabelRes(key: String): Int = when (key) {
    MediaRelayPolicy.OFF.name -> R.string.media_relay_policy_off
    MediaRelayPolicy.RELAY_PREFERRED.name -> R.string.media_relay_policy_preferred
    MediaRelayPolicy.RELAY_ONLY.name -> R.string.media_relay_policy_only
    else -> error("Unmapped MediaRelayPolicy label key: $key")
}

@StringRes
fun turnRelayTransportLabelRes(key: String): Int = when (key) {
    TurnRelayTransport.TLS.name -> R.string.turn_relay_transport_tls
    TurnRelayTransport.TCP.name -> R.string.turn_relay_transport_tcp
    TurnRelayTransport.UDP.name -> R.string.turn_relay_transport_udp
    else -> error("Unmapped TurnRelayTransport label key: $key")
}

@StringRes
fun providerPresetNameRes(key: String?): Int? = key?.let { k ->
    when (k) {
        ProviderPreset.LOCAL_PBX.name -> R.string.provider_local_name
        ProviderPreset.CUSTOM.name -> R.string.provider_custom_name
        else -> null
    }
}

@StringRes
fun callerPresentationLabelRes(key: String?): Int? = key?.let { k ->
    when (k) {
        CallerPresentation.RESTRICTED.name -> R.string.caller_presentation_private
        CallerPresentation.UNKNOWN.name -> R.string.history_unknown
        CallerPresentation.PAYPHONE.name -> R.string.caller_presentation_payphone
        CallerPresentation.UNAVAILABLE.name -> R.string.caller_presentation_unavailable
        else -> null
    }
}

@StringRes
fun screeningCallerPresentationLabelRes(key: String?): Int? = key?.let { k ->
    when (k) {
        ScreeningCallerPresentation.WITHHELD.name -> R.string.caller_presentation_withheld
        ScreeningCallerPresentation.UNKNOWN.name -> R.string.history_unknown
        ScreeningCallerPresentation.UNAVAILABLE.name -> R.string.caller_presentation_unavailable
        else -> null
    }
}

@StringRes
fun callLogLabelRes(key: String?): Int? = key?.let { k ->
    when (k) {
        "RESTRICTED" -> R.string.caller_presentation_private
        "UNKNOWN" -> R.string.history_unknown
        "PAYPHONE" -> R.string.caller_presentation_payphone
        "UNAVAILABLE" -> R.string.caller_presentation_unavailable
        else -> null
    }
}

@StringRes
fun callDirectionLabelRes(key: String): Int = when (key) {
    CallDirection.INCOMING.name -> R.string.phase_incoming
    CallDirection.OUTGOING.name -> R.string.history_outgoing
    CallDirection.MISSED.name -> R.string.history_missed
    CallDirection.FAILED.name -> R.string.history_failed
    CallDirection.REJECTED.name -> R.string.history_declined
    CallDirection.BLOCKED.name -> R.string.history_blocked
    CallDirection.ANSWERED_ELSEWHERE.name -> R.string.history_elsewhere
    CallDirection.VOICEMAIL.name -> R.string.history_voicemail
    CallDirection.UNKNOWN.name -> R.string.history_unknown
    else -> error("Unmapped CallDirection label key: $key")
}

@StringRes
fun callOutcomeLabelRes(key: String?): Int? = key?.let { k ->
    when (k) {
        CallOutcome.ANSWERED.name -> R.string.recents_result_answered
        CallOutcome.MISSED.name -> R.string.recents_result_missed
        CallOutcome.REJECTED.name -> R.string.history_declined
        CallOutcome.BLOCKED.name -> R.string.history_blocked
        else -> null
    }
}

@StringRes
fun featureActionLabelRes(key: String): Int = when (key) {
    FeatureAction.INSTALL.name -> R.string.feature_install
    FeatureAction.CANCEL.name -> R.string.cancel
    FeatureAction.START.name -> R.string.feature_start
    FeatureAction.STOP.name -> R.string.feature_stop
    FeatureAction.ENABLE.name -> R.string.feature_enable
    FeatureAction.DISABLE.name -> R.string.feature_disable
    FeatureAction.UNINSTALL.name -> R.string.feature_uninstall
    else -> error("Unmapped FeatureAction label key: $key")
}

/** Which rule matched a call, from the stored [RejectReason] name. */
@StringRes
fun blockReasonLabelRes(reason: String?): Int? = when (reason) {
    RejectReason.WITHHELD.name -> R.string.screening_reason_withheld
    RejectReason.FOREIGN.name -> R.string.screening_reason_country
    RejectReason.SPAM_LIST.name -> R.string.screening_reason_spam_list
    RejectReason.SCAM_CODE.name -> R.string.screening_reason_scam
    RejectReason.EXPLICIT_DENY.name -> R.string.screening_reason_number
    RejectReason.UNKNOWN.name -> R.string.screening_reason_contacts
    else -> null
}

/** "Blocked: ..." or, for a call that only did not ring, "Silenced: ...". */
@StringRes
fun screenedRowFormatRes(direction: CallDirection): Int =
    if (direction == CallDirection.MISSED) R.string.screening_silenced else R.string.screening_blocked

/** What screening did to this history row, or null when it did nothing. */
fun Context.screenedRowText(record: UnifiedCallRecord): String? =
    blockReasonLabelRes(record.blockReason)?.let {
        getString(screenedRowFormatRes(record.direction), getString(it))
    }

/** The sentence for a ringing call, as format and reason; null when screening has nothing to say. */
fun screeningNoticeRes(call: UnifiedCallInfo): Pair<Int, Int>? {
    if (!call.isIncoming || call.phase != CallPhase.INCOMING) return null
    val action = CallAction.of(call.screening?.action) ?: return null
    val reason = blockReasonLabelRes(call.screening?.reason) ?: return null
    // The warning with the name of the list already says this.
    if (!action.isSilent && call.spamListName != null && call.screening?.reason == RejectReason.SPAM_LIST.name) return null
    return (if (action.isSilent) R.string.screening_silenced else R.string.screening_warning) to reason
}

fun Context.screeningNotice(call: UnifiedCallInfo): String? =
    screeningNoticeRes(call)?.let { (format, reason) -> getString(format, getString(reason)) }

/** Notification text: the warning first, because long lines are cut at the end. */
fun withScreeningNotice(notice: String?, body: String): String =
    if (notice == null) body else "$notice · $body"

/** A named list wins even if an earlier online result is still on the call. */
internal sealed interface IncomingSpamWarning {
    data class Listed(val name: String) : IncomingSpamWarning
    data class Online(val reports: Int?, val page: String? = null) : IncomingSpamWarning
}

internal fun UnifiedCallInfo.incomingSpamWarning(): IncomingSpamWarning? {
    if (!isIncoming || phase != CallPhase.INCOMING) return null
    spamListName?.let { return IncomingSpamWarning.Listed(it) }
    if (transportType == CallTransportType.CELLULAR && remoteNumber.isBlank()) return null
    val verdict = scamVerdict ?: return null
    if (verdict.riskLevel != "suspicious") return null
    return IncomingSpamWarning.Online(
        verdict.reportCount?.takeIf { it > 0 },
        verdict.canonicalUrl?.takeIf(ScamCallCheckParse::isNumberPage),
    )
}

/** Recheck after keyguard dismissal. Telecom can hide the same handle before UI state catches up. */
internal fun UnifiedCallInfo.openSpamPageIfCurrent(
    page: String,
    current: UnifiedCallInfo?,
    simPresentation: (UnifiedCallInfo) -> CallerPresentationDecision?,
    open: (String) -> Unit,
) {
    if (current == null || current.callId != callId || current.transportType != transportType) return
    if ((current.incomingSpamWarning() as? IncomingSpamWarning.Online)?.page != page) return
    if (transportType == CallTransportType.CELLULAR && simPresentation(current)?.allowLookup != true) return
    open(page)
}

internal fun Context.incomingSpamText(call: UnifiedCallInfo): String? =
    when (val warning = call.incomingSpamWarning()) {
        is IncomingSpamWarning.Listed -> getString(R.string.spam_warning, warning.name)
        is IncomingSpamWarning.Online -> withScreeningNotice(
            getString(R.string.spam_chip_headline), getString(R.string.spam_chip_attribution)
        )
        null -> null
    }
