package org.evensteven.phone.data

import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SipAccountRecordsTest {
    private fun line(id: String) = JSONObject()
        .put("id", id).put("username", "alice").put("password", "")
        .put("domain", "example.invalid").put("enabled", true)

    @Test fun absentFieldsKeepLegacyDefaults() {
        val account = SipAccountRecords.decode(JSONArray().put(line("old")).toString()).accounts.single()
        assertTrue(account.enabled)
        assertFalse(account.requiresPolicyReview)
        assertEquals(SipTransport.UDP, account.transport)
        assertEquals(SipMediaEncryption.NONE, account.mediaEncryption)
    }

    @Test fun unknownPolicyStaysDisabledAcrossUnrelatedSaveAndRestart() {
        for ((key, value) in listOf(
            "transport" to "new-protocol", "transport" to JSONObject.NULL,
            "mediaEncryption" to "future", "mediaEncryption" to 3,
            "mediaEncryptionMandatory" to "true", "mediaEncryptionMandatory" to JSONObject.NULL
        )) {
            val raw = JSONArray().put(line("a").put(key, value)).put(line("b"))
            val records = SipAccountRecords.decode(raw.toString())
            val bad = records.accounts.first()
            assertTrue(key, bad.requiresPolicyReview)
            assertFalse(key, bad.enabled)
            assertSame(records, records.save(bad.copy(enabled = true)))
            val saved = records.save(records.accounts.last().copy(displayName = "Office"))
            val encoded = saved.encode()
            assertEquals(value, JSONArray(encoded).getJSONObject(0).get(key))
            val restored = SipAccountRecords.decode(encoded)
            assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
            assertEquals("Office", restored.accounts.last().displayName)
            assertEquals("b", restored.delete("a").accounts.single().id)
        }
    }

    @Test fun requiredEncryptionWithoutAModeCannotRegister() {
        val raw = JSONArray().put(line("a").put("mediaEncryptionMandatory", true))
        val account = SipAccountRecords.decode(raw.toString()).accounts.single()
        assertFalse(account.enabled)
        assertTrue(account.requiresPolicyReview)
    }

    @Test fun explicitRepairStaysOffUntilEnabled() {
        val raw = JSONArray().put(line("a").put("transport", "unknown"))
        val records = SipAccountRecords.decode(raw.toString())
        val repaired = records.accounts.single().copy(transport = SipTransport.TLS,
            mediaEncryption = SipMediaEncryption.SRTP, mediaEncryptionMandatory = true,
            requiresPolicyReview = false)
        val saved = SipAccountRecords.decode(records.save(repaired).encode())
        assertFalse(saved.accounts.single().enabled)
        assertEquals(repaired, saved.accounts.single())
        assertTrue(saved.save(repaired.copy(enabled = true)).accounts.single().enabled)
    }
}
