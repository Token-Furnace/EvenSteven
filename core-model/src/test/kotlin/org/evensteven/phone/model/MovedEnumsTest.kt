package org.evensteven.phone.model

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Entry-name/order pins for the enums moved to :core-model in the #11 slice-2
 * de-resource move. `ProviderPreset` and `SipMediaEncryption` are persisted
 * by `.name` (SipAccountRecords `valueOf`), so a rename/reorder breaks
 * stored accounts; the plain enums pin the order the app-side label
 * extensions and exhaustive `when`s were written against.
 */
class MovedEnumsTest {
    @Test
    fun callPhaseEntriesKeepOriginalOrder() {
        assertEquals(
            listOf(
                "IDLE", "DIALING", "RINGING", "INCOMING", "CONNECTING",
                "ACTIVE", "ON_HOLD", "DISCONNECTING", "ENDED",
            ),
            CallPhase.entries.map { it.name },
        )
    }

    @Test
    fun audioRouteEntriesKeepOriginalOrder() {
        assertEquals(
            listOf("EARPIECE", "SPEAKER", "BLUETOOTH", "WIRED_HEADSET"),
            AudioRoute.entries.map { it.name },
        )
    }

    @Test
    fun providerPresetEntriesKeepPersistedOrder() {
        assertEquals(
            listOf(
                "LOCAL_PBX", "TAILSCALE_PBX", "Q_PBX", "LINPHONE", "VOIP_MS",
                "TELNYX", "TWILIO", "ONSIP", "CALLCENTRIC", "SIPGATE",
                "FRITZBOX", "OVH_TELECOM", "ZADARMA", "SIPNET", "MANGO_OFFICE",
                "BRASTEL", "CUSTOM",
            ),
            ProviderPreset.entries.map { it.name },
        )
    }

    @Test
    fun providerPresetDefaultsSurviveTheMove() {
        assertEquals("192.168.1.10", ProviderPreset.LOCAL_PBX.defaultDomain)
        assertEquals(5060, ProviderPreset.LOCAL_PBX.defaultPort)
        assertEquals(SipTransport.UDP, ProviderPreset.LOCAL_PBX.defaultTransport)
        assertEquals("pbx.ts.net", ProviderPreset.TAILSCALE_PBX.defaultDomain)
        assertEquals("", ProviderPreset.Q_PBX.defaultDomain)
        assertEquals(5061, ProviderPreset.Q_PBX.defaultPort)
        assertEquals(SipTransport.TLS, ProviderPreset.Q_PBX.defaultTransport)
    }

    @Test
    fun sipTransportEntriesKeepPersistedOrder() {
        // Persisted by .name in SipAccountRecords (`valueOf` on read), like
        // ProviderPreset above: a rename/reorder breaks stored accounts.
        assertEquals(
            listOf("UDP", "TCP", "TLS"),
            SipTransport.entries.map { it.name },
        )
    }

    @Test
    fun mediaRelayAndEncryptionEntriesKeepOrder() {
        assertEquals(
            listOf("OFF", "RELAY_PREFERRED", "RELAY_ONLY"),
            MediaRelayPolicy.entries.map { it.name },
        )
        assertEquals(
            listOf("NONE", "SRTP", "DTLS", "ZRTP"),
            SipMediaEncryption.entries.map { it.name },
        )
    }
}
