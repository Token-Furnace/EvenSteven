package org.evensteven.phone.sip.baresip

import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.sip.SipEngineKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BaresipOnNetworkAvailableGateTest {

    private fun account(id: String = "t1") = SipAccount(
        id = id,
        displayName = "Alice",
        username = "alice",
        password = "secret",
        domain = "example.com",
        port = 5061,
        transport = SipTransport.TLS,
        mediaEncryption = SipMediaEncryption.SRTP,
        mediaEncryptionMandatory = true,
        enabled = true,
    )

    @Test fun onNetworkAvailable_skipsReregisterWhenTunnelOnlyAtCreation() {
        val port = FakeBaresipPort()
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(port, listener, monOffAtCreation = true)
        engine.syncAccounts(listOf(account()))
        engine.onNetworkAvailable()
        assertTrue("tunnel-only gate must skip reregister", port.registered.none { it.second })
        assertTrue(listener.logs.any { it.contains("onNetworkAvailable skipped") })
    }

    @Test fun onNetworkAvailable_reregistersWhenNotTunnelOnlyAtCreation() {
        val port = FakeBaresipPort()
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(port, listener, monOffAtCreation = false)
        engine.syncAccounts(listOf(account("mixed-1")))
        engine.onNetworkAvailable()
        assertTrue("non-tunnel engine must reregister", port.registered.any { it.first == "mixed-1" && it.second })
    }

    @Test fun refreshRegistrations_stillFunctionalWhenGated() {
        val port = FakeBaresipPort()
        val listener = RecordingVoipListener()
        val engine = BaresipSipEngine(port, listener, monOffAtCreation = true)
        engine.syncAccounts(listOf(account("fail-1")))
        engine.refreshRegistrations()
        assertTrue("F-fail path must still reregister through refreshRegistrations", port.registered.any { it.first == "fail-1" })
    }
}
