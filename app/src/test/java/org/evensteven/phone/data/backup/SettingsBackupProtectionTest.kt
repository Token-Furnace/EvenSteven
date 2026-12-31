package org.evensteven.phone.data.backup

import org.evensteven.phone.data.SettingsValueEncoder
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsBackupProtectionTest {
    private val phrase = "synthetic-passphrase-42"

    @Test
    fun protectionComesFromSuccessfullyOpenedEnvelopeNotCredentialPresence() {
        val privatePayload = JSONObject().put("spamLists", JSONArray())
        val protected = SettingsBackupCodec.encrypt(privatePayload, phrase.toCharArray())
        val opened = openBackup(protected, phrase.toCharArray())
        assertTrue("encrypted backup without line-password section is protected", opened.protectedFile)
        assertFalse(opened.payload.has("sip"))

        val plain = SettingsBackupCodec.plain(JSONObject().put("prefs", JSONObject()))
        assertFalse("unprotected backup remains unprotected", openBackup(plain, null).protectedFile)
        val wrong = assertThrows(BackupException::class.java) {
            openBackup(protected, "different-synthetic-passphrase".toCharArray())
        }
        assertEquals(BackupFailure.WRONG_PASSPHRASE, wrong.failure)
    }

    @Test
    fun plainEnvelopeWithRowPasswordIsRejectedInsteadOfPromotedToProtected() {
        val payload = JSONObject().put(
            "sip", JSONObject().put("sipAccounts", JSONArray().put(JSONObject().put("password", "fake-line-password"))),
        )
        val forgedPlain = JSONObject()
            .put("format", SettingsBackupCodec.FORMAT)
            .put("version", SettingsBackupCodec.VERSION)
            .put("encrypted", false)
            .put("payload", payload)
            .toString()
            .toByteArray()

        val failure = assertThrows(BackupException::class.java) { openBackup(forgedPlain, null) }
        assertEquals(BackupFailure.DAMAGED, failure.failure)
    }

    @Test
    fun differingEndpointsKeepExistingCredentialsWithTheirOriginalUrls() {
        val result = guardEndpointCredentials(
            sipPart = sip("backup-key", "backup-token"),
            prefs = prefs("https://new.invalid", "https://new-push.invalid"),
            restoreSettings = true,
            currentTailscaleUrl = "https://old.invalid",
            currentNtfyUrl = "https://old-push.invalid",
            currentTailscaleKey = "existing-key",
            currentNtfyToken = "existing-token",
        )

        assertEquals("existing-key", result.sipPart!!.getJSONObject("credentials").getString("tailscaleAuthKey"))
        assertEquals("existing-token", result.sipPart.getJSONObject("credentials").getString("ntfyAuthToken"))
        assertEquals("https://old.invalid", setting(result.prefs!!, SettingsValueEncoder.KEY_EMBEDDED_TS_CONTROL_URL))
        assertEquals("https://old-push.invalid", setting(result.prefs, SettingsValueEncoder.KEY_PUSH_NTFY_SERVER_URL))
        assertFalse(result.tailscaleCredentialMatchesEndpoint)
        assertFalse(result.ntfyCredentialMatchesEndpoint)
    }

    @Test
    fun sourceCredentialIsAcceptedOnlyForTheEndpointThatWillBeUsed() {
        val matching = guardEndpointCredentials(
            sipPart = sip("backup-key", "backup-token"),
            prefs = prefs("https://same.invalid", "https://same-push.invalid"),
            restoreSettings = true,
            currentTailscaleUrl = "https://same.invalid",
            currentNtfyUrl = "https://same-push.invalid",
            currentTailscaleKey = "old-key",
            currentNtfyToken = "old-token",
        )
        assertEquals("backup-key", matching.sipPart!!.getJSONObject("credentials").getString("tailscaleAuthKey"))
        assertEquals("backup-token", matching.sipPart.getJSONObject("credentials").getString("ntfyAuthToken"))
        assertTrue(matching.tailscaleCredentialMatchesEndpoint)
        assertTrue(matching.ntfyCredentialMatchesEndpoint)

        val settingsSkipped = guardEndpointCredentials(
            sipPart = sip("untrusted-key", "untrusted-token"),
            prefs = prefs("https://other.invalid", "https://other-push.invalid"),
            restoreSettings = false,
            currentTailscaleUrl = "https://local.invalid",
            currentNtfyUrl = "https://local-push.invalid",
            currentTailscaleKey = "",
            currentNtfyToken = "",
        )
        assertEquals("", settingsSkipped.sipPart!!.getJSONObject("credentials").getString("tailscaleAuthKey"))
        assertEquals("", settingsSkipped.sipPart.getJSONObject("credentials").getString("ntfyAuthToken"))
        assertEquals("https://other.invalid", setting(settingsSkipped.prefs!!, SettingsValueEncoder.KEY_EMBEDDED_TS_CONTROL_URL))
        assertFalse(settingsSkipped.tailscaleCredentialMatchesEndpoint)
        assertFalse(settingsSkipped.ntfyCredentialMatchesEndpoint)
    }

    @Test
    fun skippedSettingsCannotClaimTailscaleSettingsWereRestored() {
        val source = prefs("https://mesh.invalid", "https://notify.invalid")
        assertFalse(tailscaleSettingsWereRestored(selected = false, prefs = source))
        assertTrue(tailscaleSettingsWereRestored(selected = true, prefs = source))
        assertFalse(tailscaleSettingsWereRestored(selected = true, prefs = source, endpointMatches = false))
        assertFalse(tailscaleSettingsWereRestored(selected = true, prefs = null))
    }

    @Test
    fun linePasswordPresenceIsIndependentFromCredentialsObjectAndSelection() {
        val rows = JSONObject().put("sipAccounts", JSONArray()
            .put(JSONObject().put("password", "fake-secret"))
            .put(JSONObject().put("password", "")))
        assertTrue(hasLinePasswords(rows))
        assertFalse(hasLinePasswords(JSONObject().put("sipAccounts", JSONArray().put(JSONObject().put("password", "")))))
        assertFalse(hasLinePasswords(null))
    }

    private fun sip(key: String, token: String) = JSONObject()
        .put("sipAccounts", JSONArray())
        .put("credentials", JSONObject().put("tailscaleAuthKey", key).put("ntfyAuthToken", token))

    private fun prefs(ts: String, ntfy: String) = JSONObject().put(
        "settings", JSONObject()
            .put(SettingsValueEncoder.KEY_EMBEDDED_TS_CONTROL_URL, JSONObject().put("t", "s").put("v", ts))
            .put(SettingsValueEncoder.KEY_PUSH_NTFY_SERVER_URL, JSONObject().put("t", "s").put("v", ntfy)),
    )

    private fun setting(prefs: JSONObject, key: String): String =
        prefs.getJSONObject("settings").getJSONObject(key).getString("v")
}
