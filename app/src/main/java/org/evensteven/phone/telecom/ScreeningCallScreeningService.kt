package org.evensteven.phone.telecom

import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.ScreeningCallResponse
import org.evensteven.phone.screening.ScreeningCallResponseMapper

/**
 * Call screening service for SIM calls (Issue #35).
 *
 * The callback is synchronous end to end: the shared
 * [org.evensteven.phone.screening.ScreeningCoordinator] takes a role snapshot,
 * applies the pure policy, the shared mapping turns the outcome into
 * CallResponse flags and [respondToCall] is invoked exactly once. No
 * disk/network IO runs here and no app lock is held across the response.
 */
class ScreeningCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        val response = try {
            val action = decide(callDetails)
            if (action.respond) action.toPlatformCallResponse() else null
        } catch (_: Exception) {
            // Platform guidance: a screening service must always answer the
            // callback. Fail open with the default "allow" response - never
            // block a call because of a bad detail or a role that went away.
            allowCallResponse()
        }
        // NoResponse intentionally sends nothing: Telecom proceeds with the call.
        if (response != null) respondToCall(callDetails, response)
    }

    private fun decide(callDetails: Call.Details): ScreeningCallResponse =
        if (callDetails.callDirection == Call.Details.DIRECTION_INCOMING) {
            ScreeningCallResponseMapper.map(
                EvenStevenApp.instance.screeningCoordinator.onIncomingCall(callDetails.toIncomingCall())
            )
        } else {
            // Policy only applies to incoming calls; outgoing calls always proceed.
            ScreeningCallResponse.ALLOW
        }
}

/**
 * Boundary mapping from a Telecom call to the pure screening input.
 *
 * [Call.Details.getContactDisplayName] is already resolved by Telecom, so
 * reading it performs no lookup of our own. A contacts query with
 * ContentResolver would be blocking IO inside onScreenCall and is therefore
 * not done here; a missing name stays [CallerIdentity.Unsaved].
 */
internal fun Call.Details.toIncomingCall(): IncomingCall = IncomingCall(
    number = handle?.schemeSpecificPart,
    presentation = handlePresentation.toScreeningPresentation(),
    identity = contactDisplayName?.takeIf { it.isNotBlank() }
        ?.let { CallerIdentity.Saved(it) }
        ?: CallerIdentity.Unsaved,
)

/**
 * Telecom presentation -> pure screening presentation.
 *
 * RESTRICTED is the only value that can feed a withheld policy. Unknown,
 * unavailable, payphone and future values fail open as [CallerPresentation.UNKNOWN]
 * so a call is never silently rejected from an unattributable presentation.
 */
internal fun Int.toScreeningPresentation(): CallerPresentation = when (this) {
    TelecomManager.PRESENTATION_ALLOWED -> CallerPresentation.ALLOWED
    TelecomManager.PRESENTATION_RESTRICTED -> CallerPresentation.WITHHELD
    TelecomManager.PRESENTATION_UNKNOWN -> CallerPresentation.UNKNOWN
    TelecomManager.PRESENTATION_UNAVAILABLE -> CallerPresentation.UNAVAILABLE
    // Payphone numbers are not the caller's own identity: fail open.
    TelecomManager.PRESENTATION_PAYPHONE -> CallerPresentation.UNKNOWN
    else -> CallerPresentation.UNKNOWN
}

private fun ScreeningCallResponse.toPlatformCallResponse(): CallScreeningService.CallResponse =
    CallScreeningService.CallResponse.Builder()
        .setDisallowCall(disallowCall)
        .setRejectCall(rejectCall)
        .setSilenceCall(silenceCall)
        .setSkipCallLog(skipCallLog)
        .setSkipNotification(skipNotification)
        .build()

private fun allowCallResponse(): CallScreeningService.CallResponse =
    ScreeningCallResponse.ALLOW.toPlatformCallResponse()
