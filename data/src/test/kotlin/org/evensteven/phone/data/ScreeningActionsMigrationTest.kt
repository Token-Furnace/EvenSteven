package org.evensteven.phone.data

import org.evensteven.phone.screening.CallAction
import org.evensteven.phone.screening.CallRule
import org.evensteven.phone.screening.ScreeningActions
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreeningActionsMigrationTest {
    private fun actions(vararg stored: Pair<String, Any?>) = ScreeningConfigCodec.decode(mapOf(*stored)).actions
    private fun ScreeningActions.all(rule: CallRule) = actionFor(null, rule)

    @Test
    fun `with screening on the old switches keep their effect`() {
        val migrated = actions(
            "screening_enabled" to true, "screening_reject_withheld" to true, "screening_allowed_countries" to "CA",
        )
        assertEquals(CallAction.REJECT, migrated.all(CallRule.HIDDEN))
        assertEquals(CallAction.REJECT, migrated.all(CallRule.COUNTRY))
        assertEquals(CallAction.OFF, migrated.all(CallRule.SCAM_CODE))
        assertEquals(CallAction.OFF, migrated.all(CallRule.NOT_CONTACT))
    }

    @Test
    fun `with screening off the defaults apply`() {
        assertEquals(ScreeningActions(), actions("screening_enabled" to false, "screening_reject_withheld" to true))
    }

    @Test
    fun `once saved, the new key wins over the old switches`() {
        val chosen = ScreeningActions().with("sim:1", CallRule.HIDDEN, CallAction.SILENT)
        assertEquals(
            chosen,
            actions("screening_enabled" to true, "screening_reject_withheld" to true, "screening_actions" to chosen.encode()),
        )
    }
}
