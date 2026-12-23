package org.evensteven.phone.sms

import org.evensteven.phone.ui.sms.SmsRoleAction
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure decision truth table for the SMS-role offer (#38/#39 activation). */
class SmsRoleSupportTest {

    @Test fun unsupportedStaysHidden() {
        assertEquals(
            SmsRoleAction.UNAVAILABLE,
            SmsRoleSupportHolder.decide(supported = false, available = false, held = false),
        )
    }

    @Test fun heldWinsEvenWhenUnavailableReported() {
        assertEquals(
            SmsRoleAction.ALREADY_HELD,
            SmsRoleSupportHolder.decide(supported = true, available = false, held = true),
        )
    }

    @Test fun availableAndNotHeldRequests() {
        assertEquals(
            SmsRoleAction.REQUEST_SMS,
            SmsRoleSupportHolder.decide(supported = true, available = true, held = false),
        )
    }

    @Test fun unavailableFallsBackToDefaultAppsSettings() {
        assertEquals(
            SmsRoleAction.OPEN_DEFAULT_APPS_SETTINGS,
            SmsRoleSupportHolder.decide(supported = true, available = false, held = false),
        )
    }

    @Test fun failedObservationStaysHidden() {
        assertEquals(
            SmsRoleAction.UNAVAILABLE,
            SmsRoleSupportHolder.decide(supported = true, available = null, held = false),
        )
    }
}
