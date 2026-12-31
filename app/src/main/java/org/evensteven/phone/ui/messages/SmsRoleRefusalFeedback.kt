package org.evensteven.phone.ui.messages

import org.evensteven.phone.ui.sms.SmsRoleAction

/** Result of the user's latest SMS default-role request. */
data class SmsRoleRefusalFeedback(
    val visible: Boolean = false,
    val dismissed: Boolean = false,
    val returnedResult: String = "",
    /** #1689: asked on the Messages tab, so the answer is shown there too. */
    val askedInMessages: Boolean = false,
) {
    /** An external grant ends the request, even if the role is later lost. */
    fun onRoleObserved(action: SmsRoleAction): SmsRoleRefusalFeedback =
        if (action == SmsRoleAction.ALREADY_HELD) SmsRoleRefusalFeedback() else this
}

/** A retry starts a fresh request and clears the previous help card. */
fun smsRoleRefusalRequestStarted(askedInMessages: Boolean = false): SmsRoleRefusalFeedback =
    SmsRoleRefusalFeedback(askedInMessages = askedInMessages)

/**
 * Use the re-read role action to decide whether the role was obtained. Android's
 * result code is retained for More info, but cannot distinguish cancel from refusal.
 */
fun smsRoleRefusalRequestReturned(
    action: SmsRoleAction,
    returnedResult: String,
    askedInMessages: Boolean = false,
): SmsRoleRefusalFeedback = SmsRoleRefusalFeedback(
    visible = action == SmsRoleAction.REQUEST_SMS ||
        action == SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
    returnedResult = returnedResult,
    askedInMessages = askedInMessages,
)

fun smsRoleRefusalIsVisible(
    feedback: SmsRoleRefusalFeedback,
    action: SmsRoleAction,
): Boolean = feedback.visible &&
    !feedback.dismissed &&
    action != SmsRoleAction.ALREADY_HELD &&
    action != SmsRoleAction.UNAVAILABLE

/** #1689: Android can refuse without asking; then this card is the only sign of it. */
fun smsRoleRefusalIsVisibleInMessages(
    feedback: SmsRoleRefusalFeedback,
    action: SmsRoleAction,
): Boolean = feedback.askedInMessages && smsRoleRefusalIsVisible(feedback, action)

fun smsRoleRefusalDismissed(feedback: SmsRoleRefusalFeedback): SmsRoleRefusalFeedback =
    feedback.copy(dismissed = true)
