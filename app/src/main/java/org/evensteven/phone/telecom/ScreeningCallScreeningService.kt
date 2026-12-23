package org.evensteven.phone.telecom

import android.Manifest
import android.content.Context
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import org.evensteven.phone.EvenStevenApp
import org.evensteven.phone.data.ringAccountKey
import org.evensteven.phone.routing.AndroidEmergencyDetector
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.blockReason
import org.evensteven.phone.screening.CallMatch
import org.evensteven.phone.spamlist.notifySpamWarning
import org.evensteven.phone.spamlist.spamListHits
import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.LookupBudget
import org.evensteven.phone.screening.CallerPresentation
import org.evensteven.phone.screening.IncomingCall
import org.evensteven.phone.screening.ScreeningCallResponse

/**
 * Call screening service for SIM calls (Issue #35).
 *
 * The callback is synchronous end to end: the shared
 * [org.evensteven.phone.screening.ScreeningCoordinator] takes a role snapshot,
 * applies the pure policy, the shared mapping turns the outcome into
 * CallResponse flags and [respondToCall] is invoked at most once (never for
 * a non-incoming call, which returns early below). The respond-once core is
 * [screenAndRespondOnce], unit-tested on the JVM. It reads contacts
 * and call history when screening is on, never the network, and holds no app
 * lock across the response.
 */
class ScreeningCallScreeningService : CallScreeningService() {

    // Cross-delivery exactly-once: screenAndRespondOnce caps responds per
    // invocation; this guard additionally suppresses duplicate onScreenCall
    // deliveries for the same call (see ScreeningDuplicateGuard).
    private val duplicateGuard = ScreeningDuplicateGuard()

    private companion object {
        /** Well inside the 5 s Telecom allows for an answer. */
        const val LIST_WAIT_MS = 1_500L
    }

    override fun onScreenCall(callDetails: Call.Details) {
        // Direction guard (API 29+): never respond to an outgoing call.
        // onScreenCall can be invoked for outgoing calls too, and screening
        // must never answer those: return without responding so Telecom
        // proceeds with default handling. Below API 29 there is no
        // callDirection to consult. DIRECTION_UNKNOWN (-1, some OEMs on real
        // incoming calls) is not incoming either, but it is not delegated:
        // screenAndRespondOnce fails it open with one explicit ALLOW response
        // (never consulting the coordinator), so Telecom rings immediately
        // instead of waiting out its screening timeout and the call can never
        // be rejected from an unattributable direction.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            callDetails.callDirection == Call.Details.DIRECTION_OUTGOING
        ) {
            // With another app as dialer, this is the only place an emergency
            // call could be seen, so that the callback window opens. Not proven:
            // nothing shows that Android calls a screening service for
            // emergency numbers at all, so nothing may rely on it.
            noteOutgoingEmergency(
                number = { callDetails.handle?.schemeSpecificPart },
                isEmergency = { AndroidEmergencyDetector(this).isEmergencyNumber(it) },
                note = { EvenStevenApp.instance.settingsRepository.noteEmergencyCall() },
            )
            return
        }
        // Map the platform direction instead of assuming INCOMING: only a
        // genuine incoming direction is screened; UNKNOWN fails open in the
        // respond-once core and below API 29 there is no direction to read.
        val direction = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            directionForCallDirection(callDetails.callDirection)
        } else {
            CallScreeningDirection.INCOMING
        }
        // Set only for a screened incoming call; read after the answer is given.
        var screenedNumber: String? = null
        var hidden = false
        val simLines = { EvenStevenApp.instance.simRepository.inventory.value.bindings.map { it.ringAccountKey } }
        screenAndRespondOnce(
            direction = direction,
            callerAvailability = { callDetails.callerAvailability() },
            incomingCall = {
                // A call often starts the app, so give the lists a moment to be read.
                EvenStevenApp.instance.spamLists.awaitLoaded(LIST_WAIT_MS)
                val lookups = LookupBudget()
                callDetails.toIncomingCall(
                    context = this,
                    lookups = lookups,
                    afterEmergencyCall = EvenStevenApp.instance.settingsRepository.isAfterEmergencyCall(),
                    recentlyDialled = {
                        EvenStevenApp.instance.settingsRepository.current.screeningEnabled &&
                            lookups.within(true) { EvenStevenApp.instance.callLogRepository.wasRecentlyDialled(it) }
                    },
                )
            },
            coordinator = { call ->
                screenedNumber = call.number
                val app = EvenStevenApp.instance
                var match: CallMatch? = null
                app.screeningCoordinator.onIncomingCall(
                    call = call,
                    simLines = simLines(),
                    onMatch = { match = it },
                ).also { outcome ->
                    hidden = (outcome as? ScreeningOutcome.Apply)?.action == CallAction.SILENT
                    match?.let { app.screenedSimCalls.put(callDetails.creationTimeMillis, it, outcome) }
                    outcome.blockReason?.let { reason ->
                        app.callLogRepository
                            .recordScreenedSimCall(callDetails.creationTimeMillis, reason)
                    }
                }
            },
            toResponse = { it.toPlatformCallResponse() },
            respond = { response ->
                if (duplicateGuard.tryClaim(callDetails.screeningCallKey())) {
                    respondToCall(callDetails, response)
                    val ringing = screenedNumber?.takeUnless { response.disallowCall || hidden }
                    // A failed warning must not disturb the answer already given.
                    if (ringing != null) {
                        runCatching {
                            val actions = EvenStevenApp.instance.effectiveScreeningConfig.actions
                            notifySpamWarning(this, ringing, actions.possibleSimLines(simLines()))
                        }
                    }
                }
            },
        )
    }
}

/** Opens the after-emergency window for an outgoing emergency call. Never throws. */
internal fun noteOutgoingEmergency(
    number: () -> String?,
    isEmergency: (String) -> Boolean,
    note: () -> Unit,
) {
    runCatching {
        val dialled = number()
        if (!dialled.isNullOrBlank() && isEmergency(dialled)) note()
    }
}

/**
 * Pure caller-identity resolution for the screening boundary.
 *
 * A non-blank Telecom-resolved display name is a confirmed saved contact.
 * Below API 30 there is no display name to read, and without the contacts
 * permission a blank name cannot be attributed: both are
 * [CallerIdentity.ContactsUnavailable] (the rules fail open on uncertainty,
 * so they are never mistaken for a confirmed unsaved caller). Only a blank
 * name on API 30+ with the permission granted — Telecom resolved the call
 * and found no contact — is [CallerIdentity.Unsaved].
 */
internal fun callerIdentity(
    displayName: String?,
    sdkInt: Int,
    contactsPermissionGranted: Boolean,
): CallerIdentity =
    displayName?.takeIf { it.isNotBlank() }?.let { CallerIdentity.Saved(it) }
        ?: if (sdkInt < 30 || !contactsPermissionGranted) {
            CallerIdentity.ContactsUnavailable
        } else {
            CallerIdentity.Unsaved
        }

/**
 * Boundary mapping from a Telecom call to the pure screening input.
 *
 * [Call.Details.getContactDisplayName] (API 30) is already resolved by
 * Telecom, so reading it performs no lookup of our own. A contacts query with
 * ContentResolver would be blocking IO inside onScreenCall and is therefore
 * not done here; identity attribution follows [callerIdentity].
 */
internal fun Call.Details.toIncomingCall(
    context: Context,
    afterEmergencyCall: Boolean,
    lookups: LookupBudget = LookupBudget(),
    recentlyDialled: (String) -> Boolean = { false },
): IncomingCall {
    val number = handle?.schemeSpecificPart
    val telecomName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) contactDisplayName else null
    return IncomingCall(
        number = number,
        presentation = handlePresentation.toScreeningPresentation(),
        // Telecom does not promise a contact name here, and has none below API
        // 30, so a missing name is checked in Contacts before it counts.
        identity = when {
            !telecomName.isNullOrBlank() -> CallerIdentity.Saved(telecomName)
            number.isNullOrBlank() -> CallerIdentity.ContactsUnavailable
            // The block list alone needs no contacts, so no lookup delays the call.
            !EvenStevenApp.instance.settingsRepository.current.screeningEnabled -> CallerIdentity.ContactsUnavailable
            else -> lookups.within(CallerIdentity.LookupError) { screeningIdentity(context, number) }
        },
        homeCountry = homeCountry(context),
        afterEmergencyCall = afterEmergencyCall,
        spamLists = spamListHits(context, number).map { it.rule },
        recentlyDialled = !number.isNullOrBlank() && recentlyDialled(number),
    )
}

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

/**
 * Caller availability as the service can observe from the Telecom details.
 * Mirrors the same signals used by [toIncomingCall]: a non-blank scheme-specific
 * part means AVAILABLE; an explicitly unavailable presentation means UNAVAILABLE;
 * otherwise UNKNOWN (missing/restricted/unknown/payphone/unmapped).
 */
internal fun Call.Details.callerAvailability(): CallerAvailability {
    val number = handle?.schemeSpecificPart
    if (!number.isNullOrBlank()) return CallerAvailability.AVAILABLE
    return when (handlePresentation) {
        TelecomManager.PRESENTATION_UNAVAILABLE -> CallerAvailability.UNAVAILABLE
        else -> CallerAvailability.UNKNOWN
    }
}

private fun ScreeningCallResponse.toPlatformCallResponse(): CallScreeningService.CallResponse {
    val builder = CallScreeningService.CallResponse.Builder()
        .setDisallowCall(disallowCall)
        .setRejectCall(rejectCall)
        .setSkipCallLog(skipCallLog)
        .setSkipNotification(skipNotification)
    // setSilenceCall is API 29+: below it a silent reject still disallows and
    // rejects the call, it just cannot suppress the ringtone via this flag.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        builder.setSilenceCall(silenceCall)
    }
    return builder.build()
}
