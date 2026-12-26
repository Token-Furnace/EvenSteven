package org.evensteven.phone.ring

import org.evensteven.phone.ui.ring.AccountRingSettings
import org.evensteven.phone.ui.ring.RingEnvironment
import org.evensteven.phone.ui.ring.RingMode
import org.evensteven.phone.ui.ring.RingPolicy
import org.evensteven.phone.ui.ring.RingTone
import org.evensteven.phone.ui.ring.RingerMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ScreeningToneTest {
    private val unwanted = AccountRingSettings(tone = RingTone.Preinstalled("content://unwanted"))

    private fun tone(
        line: AccountRingSettings,
        screening: AccountRingSettings = unwanted,
        mode: RingerMode = RingerMode.NORMAL,
    ) = RingPolicy.withScreeningTone(line, screening, mode)

    @Test fun `the unwanted tone replaces only the tone`() {
        val line = AccountRingSettings(vibrate = true)
        assertEquals(line.copy(tone = unwanted.tone), tone(line))
    }

    @Test fun `no tone chosen keeps the line's own tone`() {
        val line = AccountRingSettings(tone = RingTone.Preinstalled("content://line"))
        assertEquals(line, tone(line, AccountRingSettings.DEFAULT))
        assertEquals(line, tone(line, AccountRingSettings(silent = true)))
    }

    @Test fun `a silent or vibrate-only line is never made loud`() {
        for (line in listOf(AccountRingSettings(silent = true), AccountRingSettings(vibrateOnly = true))) {
            assertEquals(line, tone(line))
            val decision = RingPolicy.resolve(tone(line), RingEnvironment(), "content://system", true)
            assertEquals(null, decision.tone)
        }
    }

    @Test fun `a phone on vibrate still vibrates for a default line`() {
        val line = tone(AccountRingSettings.DEFAULT, mode = RingerMode.VIBRATE)
        val environment = RingEnvironment(ringerMode = RingerMode.VIBRATE)
        assertEquals(RingMode.VIBRATE_ONLY, RingPolicy.resolve(line, environment, "content://system", true).mode)
    }
}
