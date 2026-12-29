package org.evensteven.phone.ui.messages

import org.evensteven.phone.ui.sms.SmsRoleAction

/** Result of the user's latest SMS default-role request. */
data class SmsRoleRefusalFeedback(
    val visible: Boolean = false,
    val dismissed: Boolean = false,
    val returnedResult: String = "",
) {
    /** An external grant ends the request, even if the role is later lost. */
    fun onRoleObserved(action: SmsRoleAction): SmsRoleRefusalFeedback =
        if (action == SmsRoleAction.ALREADY_HELD) SmsRoleRefusalFeedback() else this
}

/** A retry starts a fresh request and clears the previous help card. */
fun smsRoleRefusalRequestStarted(): SmsRoleRefusalFeedback = SmsRoleRefusalFeedback()

/**
 * Use the re-read role action to decide whether the role was obtained. Android's
 * result code is retained for More info, but cannot distinguish cancel from refusal.
 */
fun smsRoleRefusalRequestReturned(
    action: SmsRoleAction,
    returnedResult: String,
): SmsRoleRefusalFeedback = SmsRoleRefusalFeedback(
    visible = action == SmsRoleAction.REQUEST_SMS ||
        action == SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
    returnedResult = returnedResult,
)

fun smsRoleRefusalIsVisible(
    feedback: SmsRoleRefusalFeedback,
    action: SmsRoleAction,
): Boolean = feedback.visible &&
    !feedback.dismissed &&
    action != SmsRoleAction.ALREADY_HELD &&
    action != SmsRoleAction.UNAVAILABLE

fun smsRoleRefusalDismissed(feedback: SmsRoleRefusalFeedback): SmsRoleRefusalFeedback =
    feedback.copy(dismissed = true)
