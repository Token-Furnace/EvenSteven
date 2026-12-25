package org.evensteven.phone.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #1241 DNS-push threading pin. ConnectivityManager delivers
 * onLinkPropertiesChanged on its binder thread, but the push reaches the
 * Linphone core (setDnsServersApp), which is main-thread-only. The service
 * callback cannot be unit-driven without an Android service harness, so the
 * marshaling is pinned on source shape like the other service wiring pins.
 */
class SipForegroundServiceDnsThreadingTest {

    private fun mainSource(): String = listOf(
        File("src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
        File("app/src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
    ).first { it.exists() }.readText()

    @Test
    fun dnsPush_onLinkPropertiesChanged_marshalsToMainInsideRunnable() {
        val section = mainSource()
            .substringAfter("override fun onLinkPropertiesChanged")
            .substringBefore("cm.registerNetworkCallback(req, cb)")
        val runnableAt = section.indexOf("Runnable {")
        val pushAt = section.indexOf("onDnsServersChanged(dns)")
        val postAt = section.indexOf("mainHandler.post(")
        assertTrue("DNS push must build a runnable", runnableAt >= 0)
        assertTrue("DNS push must still reach the coordinator", pushAt >= 0)
        assertTrue("DNS push must post to the main handler", postAt >= 0)
        assertTrue(
            "coordinator call must sit inside the posted runnable, posted after it",
            runnableAt < pushAt && pushAt < postAt,
        )
        assertTrue(
            "empty-list guard must stay before the coordinator call inside the runnable",
            section.indexOf("if (dns.isEmpty()) return@runCatching") < pushAt,
        )
        assertTrue(
            "E4: current active network's link properties must resolve inside the runnable before the push",
            section.indexOf("getLinkProperties(active)") < pushAt && section.indexOf("getLinkProperties(active)") > runnableAt,
        )
        assertFalse(
            "old inline coordinator call on the callback thread must be gone",
            section.contains("app.callCoordinator.onDnsServersChanged(dns)"),
        )
    }
}
