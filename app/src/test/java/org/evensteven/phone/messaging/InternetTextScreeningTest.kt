package org.evensteven.phone.messaging

import org.evensteven.phone.screening.CallerIdentity
import org.evensteven.phone.screening.IncomingSms
import org.evensteven.phone.screening.ScreeningOutcome
import org.evensteven.phone.screening.SmsScreeningConfig
import org.evensteven.phone.screening.TextsListChoice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InternetTextScreeningTest {
    private val sms = IncomingSms("2045550199", homeCountry = "CA")
    private val move = listOf("Fixture" to TextsListChoice.MOVE_TO_BLOCKED)

    @Test fun explicitBlockWorksWithEitherSwitchSetting() {
        for (enabled in listOf(false, true)) {
            val config = SmsScreeningConfig(enabled = enabled, explicitDeny = setOf("+12045550199"))
            assertTrue(internetTextDecision(sms, config, emptyList()) is ScreeningOutcome.Reject)
            assertEquals(ScreeningOutcome.Allow, internetTextDecision(sms.copy(afterEmergencyCall = true), config, move))
            assertEquals(ScreeningOutcome.Allow, internetTextDecision(sms.copy(sender = "2045550100"), config, emptyList()))
        }
    }

    @Test fun listsRespectWarnMoveAndExemptions() {
        val config = SmsScreeningConfig(enabled = true, rejectUnknown = true, rejectWithheld = true)
        assertEquals(ScreeningOutcome.Allow, internetTextDecision(sms, config, emptyList()))
        assertEquals(ScreeningOutcome.AllowWithWarn("Fixture"), internetTextDecision(sms, config, listOf("Fixture" to TextsListChoice.WARN)))
        assertTrue(internetTextDecision(sms, config, move) is ScreeningOutcome.Reject)
        assertEquals(ScreeningOutcome.Allow, internetTextDecision(sms.copy(identity = CallerIdentity.Saved("Friend")), config, move))
        assertEquals(ScreeningOutcome.Allow, internetTextDecision(sms, config.copy(explicitAllow = setOf("+12045550199")), move))
    }
}
