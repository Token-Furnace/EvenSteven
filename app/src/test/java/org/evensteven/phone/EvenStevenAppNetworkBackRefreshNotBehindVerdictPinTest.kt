package org.evensteven.phone

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1241 residual 2s-window RED-first pin (s20-owner retest comment 8182800411:
 * call ~2 s after change lost 2 of 4 without trace; PBX INVITE to old
 * connection before new registration; gap new-address -> new-registration up
 * to 6 s, once 23 s). The service-path network-change refresh must request
 * registration proof for tunnel-only watcher-off engines without waiting for
 * a failed registration state: cached-Ok blackholed accounts are skipped by
 * the needRecovery gate today, so the owed REGISTER waits for the kept-leg
 * verdict path (~2.6 s + grace). RED on merged head 7281854295.
 */
class EvenStevenAppNetworkBackRefreshNotBehindVerdictPinTest {

    private fun engineSource(): String = listOf(
        File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
        File("../../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun networkBackRefreshUnconditionalForWatcherOffTunnelEngine() {
        val section = engineSource()
            .substringAfter("override fun onNetworkAvailable() {")
            .substringBefore("override fun onPushWake()")
        val gateAt = section.indexOf("acc.state != LinRegState.Ok")
        val refreshAt = section.indexOf("core.refreshRegisters()")
        assertTrue("needRecovery gate present", gateAt >= 0)
        assertTrue(
            "watcher-off (monOff) tunnel engines must refresh all accounts on network available without the Ok-state gate",
            refreshAt >= 0,
        )
        // RED-first: pre-fix the refresh sits behind the needRecovery gate; the
        // monOff arm must reach core.refreshRegisters() regardless of state.
        val refreshAllAt = section.indexOf("refreshAll = monOff")
        assertTrue(
            "refreshAll monOff arm must precede the refresh call inside the gate",
            refreshAllAt >= 0 && refreshAllAt < refreshAt,
        )
        val gateArmAt = section.indexOf("needRecovery.isNotEmpty() || refreshAll")
        assertTrue("gate must open for refreshAll", gateArmAt >= 0 && gateArmAt < refreshAllAt + 200)
    }
}
