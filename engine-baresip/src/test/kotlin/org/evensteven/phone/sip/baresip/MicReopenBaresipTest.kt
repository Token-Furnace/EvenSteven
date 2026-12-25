package org.evensteven.phone.sip.baresip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1221 reopen failing-first pin: the baresip port exposes no capture-device
 * seam ("No capture route is exposed by this port"), so the engine keeps the
 * honest refusal — a mid-call grant must surface Refused(UNSUPPORTED) with the
 * honest log, never Invoked, and the host keeps the Option-B notice state.
 * RED on base -> GREEN with the fix.
 */
class MicReopenBaresipTest {

    private val engine: String =
        File("src/main/kotlin/org/evensteven/phone/sip/baresip/BaresipSipEngine.kt").readText()

    @Test
    fun baresipRefusesReopenUnsupportedWithHonestLog() {
        val reopen = engine.substringAfter("override fun reopenMicCapture(key: String)")
        assertTrue(reopen.contains("MicReopenResult.Refused(MicReopenRefusal.UNSUPPORTED)"))
        assertTrue(reopen.contains("MIC_REOPEN"))
        assertTrue("never claims invoked", !reopen.contains("MicReopenResult.Invoked"))
    }
}
