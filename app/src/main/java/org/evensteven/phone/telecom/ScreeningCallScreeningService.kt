package org.evensteven.phone.telecom

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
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
 * CallResponse flags and [respondToCall] is invoked at most once (never for
 * a non-incoming call, which returns early below). [ScreeningRespondOnce]
 * enforces the at-most-once part per call identity even if Telecom delivers
 * the callback twice. No disk/network IO runs here and no app lock is held
 * across the response.
 */
class ScreeningCallScreeningService : CallScreeningService() {

    // Process-wide exactly-once guard for the single respond site below.
    private val respondOnce = ScreeningRespondOnce()

    override fun onScreenCall(callDetails: Call.Details) {
        // Direction guard (API 29+): never respond to an outgoing call.
        // onScreenCall can be invoked for outgoing calls too, and screening
        // must never answer those: return without responding so Telecom
        // proceeds with default handling. DIRECTION_UNKNOWN (-1, some OEMs
        // on real incoming calls) deliberately falls through to the normal
        // allow path below — not responding would make Telecom wait out its
        // screening timeout before ringing. Below API 29 there is no
        // callDirection to consult.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            callDetails.callDirection == Call.Details.DIRECTION_OUTGOING
        ) {
            return
        }
        val callKey = callDetails.screeningCallKey()
        val (decision, action) = try {
            val action = decide(callDetails)
            val decision = decideCallScreening(
                direction = CallScreeningDirection.INCOMING,
                callerAvailability = callDetails.callerAvailability(),
                // Role-held snapshot is owned by the coordinator; the service does
                // not read RoleManager on this 5s path. The mapped action already
                // reflects the coordinator's role-gated outcome, so we pass false
                // as "not asserted by service" while keeping the input explicit.
                roleHeld = false,
                screeningResponds = action.respond,
                screeningDisallows = action.disallowCall,
            )
            decision to action
        } catch (_: Exception) {
            // Platform guidance: a screening service must always answer the
            // callback. Fail open with the default "allow" response - never
            // block a call because of a bad detail or a role that went away.
            CallScreeningDecision.RESPOND_ALLOW to ScreeningCallResponse.ALLOW
        }
        // NoResponse intentionally sends nothing: Telecom proceeds with the call.
        // The gate returns null for a no-response decision and for a duplicate
        // delivery of a call this service already answered.
        val response = respondOnce.onScreenCall(callKey, decision, action) ?: return
        respondToCall(callDetails, response.toPlatformCallResponse())
    }

    private fun decide(callDetails: Call.Details): ScreeningCallResponse =
        // onScreenCall's direction guard has already delegated non-incoming
        // calls (API 29+), so the coordinator only ever sees incoming calls.
        ScreeningCallResponseMapper.map(
            EvenStevenApp.instance.screeningCoordinator.onIncomingCall(
                callDetails.toIncomingCall(
                    contactsPermissionGranted =
                        ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) ==
                            PackageManager.PERMISSION_GRANTED
                )
            )
        )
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
internal fun Call.Details.toIncomingCall(contactsPermissionGranted: Boolean): IncomingCall {
    val displayName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        contactDisplayName
    } else {
        null
    }
    return IncomingCall(
        number = handle?.schemeSpecificPart,
        presentation = handlePresentation.toScreeningPresentation(),
        identity = callerIdentity(
            displayName = displayName,
            sdkInt = Build.VERSION.SDK_INT,
            contactsPermissionGranted = contactsPermissionGranted,
        ),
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
