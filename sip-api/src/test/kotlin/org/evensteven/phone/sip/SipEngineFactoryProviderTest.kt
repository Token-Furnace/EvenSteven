package org.evensteven.phone.sip

import java.io.File
import java.util.ServiceLoader
import org.evensteven.phone.model.SipAccount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** Issue #25: the provider discovery contract the app relies on. */
class SipEngineFactoryProviderTest {

    /** Registered only in the test resources; never shipped. */
    class FakeProvider : SipEngineFactoryProvider {
        override val kind: SipEngineKind = SipEngineKind.LINPHONE
        override fun create(context: SipEngineFactoryContext): SipEngine =
            error("discovery contract only")
    }

    @Test
    fun serviceLoaderDiscoversRegisteredProvider() {
        val providers = ServiceLoader.load(SipEngineFactoryProvider::class.java).toList()
        assertEquals(listOf(SipEngineKind.LINPHONE), providers.map { it.kind })
    }

    @Test
    fun kindAssociationMatchesTheRegistryWiring() {
        val factories = ServiceLoader.load(SipEngineFactoryProvider::class.java)
            .associateBy { it.kind }
        assertEquals(setOf(SipEngineKind.LINPHONE), factories.keys)
    }

    @Test
    fun contextCopyReplacesOnlyTheListener() {
        val listener = object : VoipEngineListener {
            override fun onRegistrationChanged(status: org.evensteven.phone.model.AccountStatus) = Unit
            override fun onIncomingCall(
                callKey: String, accountId: String, number: String, name: String,
                hasVideoOffer: Boolean, hasDisplayName: Boolean,
                accountSnapshot: IncomingAccountSnapshot?,
            ) = Unit
            override fun onCallRinging(callKey: String, earlyMedia: Boolean) = Unit
            override fun onCallConnected(callKey: String, codecName: String) = Unit
            override fun onCallEnded(callKey: String, reason: String) = Unit
            override fun onRemoteHoldChanged(callKey: String, onHold: Boolean) = Unit
            override fun onAudioDevicesChanged() = Unit
            override fun onSipLog(line: String) = Unit
        }
        val base = SipEngineFactoryContext(
            listener = listener,
            postToMain = {},
            socksRelayProvider = { _: SipAccount -> null },
            socksTurnRelayProvider = { _: SipAccount -> null },
            relayTokenProvider = { _: SipAccount -> null },
            embeddedTailscaleRelayProvider = { _: SipAccount -> null },
            onTransportRecovery = {},
            pushContactParamsProvider = { null },
            embeddedTailscaleRunningProvider = { false },
            cellularCallRingingProvider = { false },
            dataDir = File("/tmp"),
            prepareTrustStore = {},
            applicationContext = Any(),
            debugBuild = false,
            fdroidWithoutAmr = false,
            smsRoleProof = false,
            isTailscaleAddress = { false },
            sipTrustRoots = { "" },
        )
        val other = object : VoipEngineListener by listener {}
        val copy = base.copy(listener = other)
        assertSame(other, copy.listener)
        assertSame(base.postToMain, copy.postToMain)
    }
}
