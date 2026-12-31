package org.evensteven.phone.ui.messages

import org.evensteven.phone.ui.sms.SmsRoleAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsRoleRefusalFeedbackTest {
    @Test
    fun firstCancelOrRefusalShowsHelpWithTheActualResultAndNoAccountGate() {
        val canceled = smsRoleRefusalRequestReturned(SmsRoleAction.REQUEST_SMS, "RESULT_CANCELED (0)")
        assertTrue(smsRoleRefusalIsVisible(canceled, SmsRoleAction.REQUEST_SMS))
        assertEquals("RESULT_CANCELED (0)", canceled.returnedResult)
        assertTrue(
            smsRoleRefusalIsVisible(
                smsRoleRefusalRequestReturned(
                    SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
                    "RESULT_CANCELED (0)",
                ),
                SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
            )
        )

        val acceptedButStillUnheld = smsRoleRefusalRequestReturned(
            SmsRoleAction.REQUEST_SMS,
            "RESULT_OK (-1)",
        )
        assertTrue(smsRoleRefusalIsVisible(acceptedButStillUnheld, SmsRoleAction.REQUEST_SMS))
        assertEquals("RESULT_OK (-1)", acceptedButStillUnheld.returnedResult)
    }

    @Test
    fun externalGrantThenLossDoesNotReviveAnOldRefusal() {
        val offer = SmsRoleAction.REQUEST_SMS
        val refused = smsRoleRefusalRequestReturned(offer, "RESULT_CANCELED (0)")
        assertTrue(smsRoleRefusalIsVisible(refused.onRoleObserved(offer), offer))
        for (old in listOf(refused, smsRoleRefusalDismissed(refused))) {
            val lost = old.onRoleObserved(SmsRoleAction.ALREADY_HELD).onRoleObserved(offer)
            assertFalse(smsRoleRefusalIsVisible(lost, offer))
            assertEquals("", lost.returnedResult)
        }
        val next = smsRoleRefusalRequestReturned(offer, "RESULT_CANCELED (0)")
        assertTrue(smsRoleRefusalIsVisible(next, offer))
    }

    @Test
    fun activeRoleAndUnavailableOfferAreNegativeControls() {
        val granted = smsRoleRefusalRequestReturned(SmsRoleAction.ALREADY_HELD, "RESULT_OK (-1)")
        assertFalse(smsRoleRefusalIsVisible(granted, SmsRoleAction.ALREADY_HELD))
        assertFalse(
            smsRoleRefusalIsVisible(
                smsRoleRefusalRequestReturned(SmsRoleAction.UNAVAILABLE, "resultCode 9"),
                SmsRoleAction.UNAVAILABLE,
            )
        )
    }

    @Test
    fun retryClearsPreviousRefusalAndDismissalThenCancelShowsItAgain() {
        val refused = smsRoleRefusalRequestReturned(SmsRoleAction.REQUEST_SMS, "RESULT_CANCELED (0)")
        val dismissed = smsRoleRefusalDismissed(refused)
        assertFalse(smsRoleRefusalIsVisible(dismissed, SmsRoleAction.REQUEST_SMS))

        val retry = smsRoleRefusalRequestStarted()
        assertFalse(smsRoleRefusalIsVisible(retry, SmsRoleAction.REQUEST_SMS))
        assertEquals("", retry.returnedResult)

        val canceledAgain = smsRoleRefusalRequestReturned(SmsRoleAction.REQUEST_SMS, "RESULT_CANCELED (0)")
        assertTrue(smsRoleRefusalIsVisible(canceledAgain, SmsRoleAction.REQUEST_SMS))
    }

    @Test
    fun messagesShowsOnlyARefusalAskedThereUntilClosedOrGranted() {
        val offer = SmsRoleAction.REQUEST_SMS
        fun refused(inMessages: Boolean): SmsRoleRefusalFeedback {
            val started = smsRoleRefusalRequestStarted(inMessages)
            assertFalse(smsRoleRefusalIsVisibleInMessages(started, offer))
            return smsRoleRefusalRequestReturned(offer, "RESULT_CANCELED (0)", started.askedInMessages)
        }
        assertFalse(smsRoleRefusalIsVisibleInMessages(refused(inMessages = false), offer))
        assertTrue(smsRoleRefusalIsVisible(refused(inMessages = false), offer))

        val here = refused(inMessages = true)
        assertTrue(smsRoleRefusalIsVisibleInMessages(here, offer))
        assertTrue(smsRoleRefusalIsVisible(here, offer))
        assertFalse(smsRoleRefusalIsVisibleInMessages(smsRoleRefusalDismissed(here), offer))
        assertTrue(smsRoleRefusalIsVisibleInMessages(refused(inMessages = true), offer))
        val held = SmsRoleAction.ALREADY_HELD
        assertFalse(smsRoleRefusalIsVisibleInMessages(here, held))
        assertFalse(smsRoleRefusalIsVisibleInMessages(here.onRoleObserved(held), offer))
    }

    @Test
    fun moreInfoTogglesAndAppInfoTargetsTheCurrentPackage() {
        assertTrue(org.evensteven.phone.ui.roleRefusedMoreInfoNextState(false))
        assertFalse(org.evensteven.phone.ui.roleRefusedMoreInfoNextState(true))
        assertEquals(
            "package:org.evensteven.phone",
            org.evensteven.phone.ui.roleRefusedAppInfoUri("org.evensteven.phone"),
        )
    }
}
