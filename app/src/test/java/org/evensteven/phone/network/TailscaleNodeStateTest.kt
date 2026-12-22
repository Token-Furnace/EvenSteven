package org.evensteven.phone.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Issue #783 follow-up: structural validation of the tsnet node state file. In the real file
 * every top-level value is a base64 string; the current profile names another top-level key.
 * All key material below is invented; no real keys anywhere.
 */
class TailscaleNodeStateTest {

    private val machineKey = "privkey:" + "0a1b2c3d".repeat(8)
    private val nodeKey = "privkey:" + "4e5f6a7b".repeat(8)
    private val zeroKey = "privkey:" + "0".repeat(64)
    private val profileId = "profile-0123"

    private fun b64(text: String): String = Base64.getEncoder().encodeToString(text.toByteArray())

    private fun prefs(key: String? = nodeKey, loggedOut: Boolean = false): JSONObject = JSONObject()
        .put("ControlURL", "https://control.example.invalid")
        .put("LoggedOut", loggedOut)
        .put("Hostname", "fake-phone")
        .put(
            "Config",
            JSONObject().put("NodeID", "nFAKE123456789").apply { if (key != null) put("PrivateNodeKey", key) }
        )

    /** A complete signed-in file; each refusal test breaks exactly one thing in it. */
    private fun signedIn(prefs: JSONObject = prefs()): JSONObject = JSONObject()
        .put("_machinekey", b64(machineKey))
        .put("_current-profile", b64(profileId))
        .put("_profiles", b64("""{"0123":{"ID":"0123","Name":"fake@example.invalid","Key":"$profileId"}}"""))
        .put(profileId, b64(prefs.toString()))

    private fun accepted(state: JSONObject) = TailscaleNodeState.isSignedInState(state.toString().toByteArray())

    @Test
    fun signedInStateIsAccepted() {
        assertTrue(accepted(signedIn()))
    }

    @Test
    fun neverSignedInStateIsRefused() {
        assertFalse(accepted(JSONObject().put("_machinekey", b64(machineKey))))
    }

    @Test
    fun emptyNonJsonAndTruncatedAreRefused() {
        assertFalse(TailscaleNodeState.isSignedInState(ByteArray(0)))
        assertFalse(TailscaleNodeState.isSignedInState("hello fault".toByteArray()))
        assertFalse(TailscaleNodeState.isSignedInState("[]".toByteArray()))
        val bytes = signedIn().toString().toByteArray()
        assertFalse(TailscaleNodeState.isSignedInState(bytes.copyOf(bytes.size / 2)))
    }

    @Test
    fun sizeLimitIsExact() {
        assertEquals(64 * 1024, TailscaleNodeState.MAX_BYTES)
        // Trailing spaces keep the JSON valid, so only the size decides.
        val text = signedIn().toString()
        assertTrue(TailscaleNodeState.isSignedInState(text.padEnd(TailscaleNodeState.MAX_BYTES).toByteArray()))
        assertFalse(TailscaleNodeState.isSignedInState(text.padEnd(TailscaleNodeState.MAX_BYTES + 1).toByteArray()))
    }

    @Test
    fun valuesThatAreNotBase64AreRefused() {
        assertFalse(accepted(signedIn().put("_machinekey", machineKey)))
        assertFalse(accepted(signedIn().put("_current-profile", "$profileId!")))
        assertFalse(accepted(signedIn().put(profileId, prefs().toString())))
        assertFalse(accepted(signedIn().put(profileId, prefs())))
    }

    @Test
    fun missingMachineKeyIsRefused() {
        assertFalse(accepted(signedIn().apply { remove("_machinekey") }))
    }

    @Test
    fun missingOrDanglingCurrentProfileIsRefused() {
        assertFalse(accepted(signedIn().apply { remove("_current-profile") }))
        assertFalse(accepted(signedIn().put("_current-profile", b64("profile-9999"))))
        assertFalse(accepted(signedIn().apply { remove(profileId) }))
    }

    @Test
    fun profileThatIsNotJsonIsRefused() {
        assertFalse(accepted(signedIn().put(profileId, b64("not json"))))
    }

    @Test
    fun loggedOutProfileIsRefused() {
        assertFalse(accepted(signedIn(prefs(loggedOut = true))))
    }

    @Test
    fun absentZeroOrMalformedNodeKeyIsRefused() {
        assertFalse(accepted(signedIn(prefs(key = null))))
        assertFalse(accepted(signedIn(prefs().apply { remove("Config") })))
        assertFalse(accepted(signedIn(prefs(key = zeroKey))))
        assertFalse(accepted(signedIn(prefs(key = ""))))
        assertFalse(accepted(signedIn(prefs(key = nodeKey.removePrefix("privkey:")))))
        // The key only counts inside Config, not at the top level of the prefs.
        assertFalse(accepted(signedIn(prefs(key = null).put("PrivateNodeKey", nodeKey))))
    }
}
