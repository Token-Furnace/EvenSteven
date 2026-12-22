package org.evensteven.phone.network

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * Issue #783 follow-up: structural validation of the tsnet node state.
 * All key material below is invented; no real keys anywhere.
 */
class TailscaleNodeStateTest {

    private val fakeMachineKey = Base64.getEncoder().encodeToString("privkey:FAKEMACHINEKEY0123456789".toByteArray(StandardCharsets.UTF_8))
    private val fakePrivateNodeKey = "privkey:FAKENODEKEY0123456789ABCDEFGHIJ"
    private val profileId = "profile-0123abcd"

    private fun prefsJson(privateNodeKey: String = fakePrivateNodeKey): String = JSONObject()
        .put("ControlURL", "https://control.example.invalid")
        .put("Hostname", "fake-phone")
        .put("NodeID", "nFAKE123456789")
        .put("PrivateNodeKey", privateNodeKey)
        .put("UserProfile", JSONObject().put("ID", "42").put("LoginName", "fake@example.invalid"))
        .toString()

    private fun state(profileValue: String): ByteArray = JSONObject()
        .put("_machinekey", fakeMachineKey)
        .put("_current-profile", profileId)
        .put(profileId, profileValue)
        .toString()
        .toByteArray(StandardCharsets.UTF_8)

    @Test
    fun signedInProfileAsJsonStringIsAccepted() {
        assertTrue(TailscaleNodeState.isSignedInState(state(prefsJson())))
    }

    @Test
    fun signedInProfileAsBase64JsonIsAccepted() {
        val encoded = Base64.getEncoder().encodeToString(prefsJson().toByteArray(StandardCharsets.UTF_8))
        assertTrue(TailscaleNodeState.isSignedInState(state(encoded)))
    }

    @Test
    fun neverSignedInStateIsNotASignedInState() {
        val bytes = JSONObject().put("_machinekey", fakeMachineKey).toString().toByteArray(StandardCharsets.UTF_8)
        assertFalse(TailscaleNodeState.isSignedInState(bytes))
    }

    @Test
    fun damagedOrForeignStatesAreRefused() {
        // Truncated JSON.
        assertFalse(TailscaleNodeState.isSignedInState(state(prefsJson()).copyOfRange(0, 40)))
        // Not JSON at all.
        assertFalse(TailscaleNodeState.isSignedInState("hello fault".toByteArray(StandardCharsets.UTF_8)))
        // Empty.
        assertFalse(TailscaleNodeState.isSignedInState(ByteArray(0)))
        // Oversize even though the prefix is a valid state.
        val valid = state(prefsJson())
        assertFalse(TailscaleNodeState.isSignedInState(valid + ByteArray(TailscaleNodeState.MAX_BYTES)))
        // Current profile named but missing from the file.
        val missing = JSONObject()
            .put("_machinekey", fakeMachineKey)
            .put("_current-profile", profileId)
            .toString().toByteArray(StandardCharsets.UTF_8)
        assertFalse(TailscaleNodeState.isSignedInState(missing))
        // Profile without a private node key (signed out / logged-out prefs).
        assertFalse(TailscaleNodeState.isSignedInState(state(prefsJson(privateNodeKey = ""))))
        // Private key in the wrong shape.
        assertFalse(TailscaleNodeState.isSignedInState(state(prefsJson(privateNodeKey = "FAKEKEY0123456789"))))
        // No machine key.
        val noMachine = JSONObject()
            .put("_current-profile", profileId)
            .put(profileId, prefsJson())
            .toString().toByteArray(StandardCharsets.UTF_8)
        assertFalse(TailscaleNodeState.isSignedInState(noMachine))
    }
}
