package org.evensteven.phone.data

import org.evensteven.phone.model.MediaRelayPolicy
import org.evensteven.phone.model.SipMediaEncryption
import org.evensteven.phone.model.SipTransport
import org.evensteven.phone.model.SignalingProxyType
import org.evensteven.phone.model.TurnRelayTransport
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
        // #750 Part B: non-voip.ms legacy row absent videoEnabled reads true.
        assertTrue(account.videoEnabled)
        assertFalse(account.requiresPolicyReview)
        assertEquals(SipTransport.UDP, account.transport)
        assertEquals(SipMediaEncryption.NONE, account.mediaEncryption)
        assertEquals(MediaRelayPolicy.OFF, account.mediaRelayPolicy)
        assertEquals(SignalingProxyType.NONE, account.signalingProxyType)
        assertEquals("", account.signalingProxyHost)
        assertNull(account.signalingProxyPort)
        assertEquals("", account.signalingProxyUsername)
        assertEquals("", account.signalingProxyPassword)
        assertFalse(account.signalingProxyAuthRequired)
        assertFalse(account.signalingProxyTls)
        // TURN endpoint fields (issue #53) predate legacy rows.
        assertEquals("", account.turnRelayHost)
        assertNull(account.turnRelayPort)
        assertEquals("", account.turnRelayUsername)
        assertEquals("", account.turnRelayPassword)
        assertEquals("", account.turnRelayRealm)
        assertEquals(TurnRelayTransport.TLS, account.turnRelayTransport)
        // Caller ID name (issue #516) predates legacy rows: absent = empty.
        assertEquals("", account.callerIdName)
        // Issue #1462: voicemail number predates legacy rows: absent = empty,
        // nothing else changed.
        assertEquals("", account.voicemailNumber)
    }

    @Test fun voicemailNumberRoundTripsPerAccount() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).put(line("b")).toString())
        val a = records.accounts.single { it.id == "a" }.copy(voicemailNumber = "*97")
        val b = records.accounts.single { it.id == "b" }.copy(voicemailNumber = "sip:vm@pbx.example")
        val saved = records.save(a).save(b).encode()
        val reread = SipAccountRecords.decode(saved).accounts
        assertEquals("*97", reread.single { it.id == "a" }.voicemailNumber)
        assertEquals("sip:vm@pbx.example", reread.single { it.id == "b" }.voicemailNumber)
    }

    @Test fun callerIdNameRoundTripsAndSanitizes() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        val named = records.accounts.single().copy(callerIdName = "Bugs Bunny")
        val saved = records.save(named).encode()
        val reread = SipAccountRecords.decode(saved).accounts.single()
        assertEquals("Bugs Bunny", reread.callerIdName)
        // Sanitization on save: quotes/controls stripped, length capped.
        val dirty = records.accounts.single().copy(
            callerIdName = "  Bad \"Name\"\u0007" + "x".repeat(40),
        )
        val encodedDirty = records.save(dirty).encode()
        // Pin SAVE-side sanitization in the encoded JSON itself (decode
        // sanitizes again, so a round-trip alone cannot isolate save).
        val rawCallerId = JSONArray(encodedDirty).getJSONObject(0)
            .getString("callerIdName")
        assertEquals(15, rawCallerId.length)
        assertFalse(rawCallerId.contains('"'))
        assertFalse(rawCallerId.contains('\u0007'))
        val rereadDirty = SipAccountRecords.decode(encodedDirty).accounts.single()
        assertEquals(15, rereadDirty.callerIdName.length)
        assertFalse(rereadDirty.callerIdName.contains('"'))
        assertFalse(rereadDirty.callerIdName.contains('\u0007'))
    }

    @Test fun turnRelayFieldsRoundTripIncludingPassword() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        val withTurn = records.accounts.single().copy(
            mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
            turnRelayHost = "turn-sentinel.example",
            turnRelayPort = 3479,
            turnRelayUsername = "turn-user-sentinel",
            turnRelayPassword = "TURN_SECRET_SENTINEL",
            turnRelayRealm = "turn-realm-sentinel",
        )
        val encoded = records.save(withTurn).encode()
        val stored = JSONArray(encoded).getJSONObject(0)
        assertEquals("turn-sentinel.example", stored.getString("turnRelayHost"))
        assertEquals(3479, stored.getInt("turnRelayPort"))
        assertEquals("turn-user-sentinel", stored.getString("turnRelayUsername"))
        assertEquals("TURN_SECRET_SENTINEL", stored.getString("turnRelayPassword"))
        assertEquals("turn-realm-sentinel", stored.getString("turnRelayRealm"))
        val restored = SipAccountRecords.decode(encoded).accounts.single()
        assertEquals(withTurn, restored)
        assertTrue(restored.enabled)
        assertFalse(restored.requiresPolicyReview)

        val withoutPort = withTurn.copy(turnRelayPort = null)
        val nullPortEncoded = records.save(withoutPort).encode()
        assertTrue(JSONArray(nullPortEncoded).getJSONObject(0).isNull("turnRelayPort"))
        assertNull(SipAccountRecords.decode(nullPortEncoded).accounts.single().turnRelayPort)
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

    @Test fun touchedRowKeepsUnknownFieldsAcrossSaveAndRestart() {
        val raw = JSONArray().put(line("a").put("futureField", "keep-me").put("futureCount", 7))
        val records = SipAccountRecords.decode(raw.toString())
        val edited = records.accounts.single().copy(displayName = "Office")
        val encoded = records.save(edited).encode()
        val row = JSONArray(encoded).getJSONObject(0)
        assertEquals("keep-me", row.getString("futureField"))
        assertEquals(7, row.getInt("futureCount"))
        assertEquals("Office", row.getString("displayName"))
        val restored = SipAccountRecords.decode(encoded)
        assertEquals("Office", restored.accounts.single().displayName)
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

    @Test fun unknownSignalingProxyTypeStaysDisabledAcrossSave() {
        val raw = JSONArray().put(line("a").put("signalingProxyType", "future-socks")).put(line("b"))
        val records = SipAccountRecords.decode(raw.toString())
        val bad = records.accounts.first()
        assertTrue(bad.requiresPolicyReview)
        assertFalse(bad.enabled)
        assertEquals(SignalingProxyType.NONE, bad.signalingProxyType)
        assertSame(records, records.save(bad.copy(enabled = true)))
        val encoded = records.save(records.accounts.last().copy(displayName = "Office")).encode()
        assertEquals("future-socks", JSONArray(encoded).getJSONObject(0).get("signalingProxyType"))
        val restored = SipAccountRecords.decode(encoded)
        assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
        assertEquals("Office", restored.accounts.last().displayName)
    }

    @Test fun signalingProxyFieldsRoundTripIncludingPassword() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        val withProxy = records.accounts.single().copy(
            signalingProxyType = SignalingProxyType.SOCKS5,
            signalingProxyHost = "socks-sentinel.example",
            signalingProxyPort = 1081,
            signalingProxyUsername = "proxy-user-sentinel",
            signalingProxyPassword = "PROXY_SECRET_SENTINEL",
            signalingProxyAuthRequired = true,
        )
        val encoded = records.save(withProxy).encode()
        val stored = JSONArray(encoded).getJSONObject(0)
        assertEquals("SOCKS5", stored.getString("signalingProxyType"))
        assertEquals("socks-sentinel.example", stored.getString("signalingProxyHost"))
        assertEquals(1081, stored.getInt("signalingProxyPort"))
        assertEquals("proxy-user-sentinel", stored.getString("signalingProxyUsername"))
        assertEquals("PROXY_SECRET_SENTINEL", stored.getString("signalingProxyPassword"))
        assertTrue(stored.getBoolean("signalingProxyAuthRequired"))
        val restored = SipAccountRecords.decode(encoded).accounts.single()
        assertEquals(withProxy, restored)
        assertTrue(restored.enabled)
        assertFalse(restored.requiresPolicyReview)

        val withoutPort = withProxy.copy(signalingProxyPort = null)
        val nullPortEncoded = records.save(withoutPort).encode()
        assertTrue(JSONArray(nullPortEncoded).getJSONObject(0).isNull("signalingProxyPort"))
        assertNull(SipAccountRecords.decode(nullPortEncoded).accounts.single().signalingProxyPort)
    }

    @Test fun signalingRouteFieldsPreservedVerbatimThroughUnrelatedSave() {
        val raw = JSONArray()
            .put(
                line("a")
                    .put("domain", "[2001:db8::1]")
                    .put("port", 5060)
                    .put("outboundProxy", "[2001:db8::2]:5060")
                    .put("signalingProxyType", "SOCKS5")
                    .put("signalingProxyHost", "socks.example:1081")
                    .put("signalingProxyPort", JSONObject.NULL)
                    .put("signalingProxyUsername", "socks-user")
                    .put("signalingProxyPassword", "PROXY_SECRET_SENTINEL")
                    .put("signalingProxyAuthRequired", true)
            )
            .put(line("b"))
        val records = SipAccountRecords.decode(raw.toString())
        // Saving an unrelated account must not rewrite this row's route fields.
        val encoded = records.save(records.accounts.last().copy(displayName = "Office")).encode()
        val restored = SipAccountRecords.decode(encoded).accounts.first { it.id == "a" }
        assertEquals("[2001:db8::1]", restored.domain)
        assertEquals(5060, restored.port)
        assertEquals("[2001:db8::2]:5060", restored.outboundProxy)
        assertEquals(SignalingProxyType.SOCKS5, restored.signalingProxyType)
        assertEquals("socks.example:1081", restored.signalingProxyHost)
        assertNull(restored.signalingProxyPort)
        assertEquals("socks-user", restored.signalingProxyUsername)
        assertEquals("PROXY_SECRET_SENTINEL", restored.signalingProxyPassword)
        assertTrue(restored.signalingProxyAuthRequired)
        // Re-saving the account itself (e.g. an unrelated edit) keeps them too.
        val resaved = SipAccountRecords.decode(
            SipAccountRecords.decode(encoded).save(restored.copy(displayName = "Renamed")).encode()
        ).accounts.first { it.id == "a" }
        assertEquals("Renamed", resaved.displayName)
        assertEquals(restored.copy(displayName = "Renamed"), resaved)
    }

    @Test fun mediaRelayPolicyFieldsRoundTrip() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        for (policy in MediaRelayPolicy.entries) {
            val withPolicy = records.accounts.single().copy(mediaRelayPolicy = policy)
            val encoded = records.save(withPolicy).encode()
            assertEquals(policy.name, JSONArray(encoded).getJSONObject(0).getString("mediaRelayPolicy"))
            val restored = SipAccountRecords.decode(encoded).accounts.single()
            assertEquals(withPolicy, restored)
            assertTrue(restored.enabled)
            assertFalse(restored.requiresPolicyReview)
        }
    }

    @Test fun unknownMediaRelayPolicyStaysDisabledAcrossSave() {
        for (value in listOf<Any>("future-relay", 3, JSONObject.NULL)) {
            val raw = JSONArray().put(line("a").put("mediaRelayPolicy", value)).put(line("b"))
            val records = SipAccountRecords.decode(raw.toString())
            val bad = records.accounts.first()
            assertTrue(bad.requiresPolicyReview)
            assertFalse(bad.enabled)
            assertEquals(MediaRelayPolicy.OFF, bad.mediaRelayPolicy)
            assertSame(records, records.save(bad.copy(enabled = true)))
            val saved = records.save(records.accounts.last().copy(displayName = "Office"))
            val encoded = saved.encode()
            assertEquals(value, JSONArray(encoded).getJSONObject(0).get("mediaRelayPolicy"))
            val restored = SipAccountRecords.decode(encoded)
            assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
            assertEquals("Office", restored.accounts.last().displayName)
            assertEquals("b", restored.delete("a").accounts.single().id)
        }
    }

    @Test fun signalingProxyTlsAndTurnRelayTransportRoundTrip() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        for (turnTransport in TurnRelayTransport.entries) {
            val acc = records.accounts.single().copy(
                signalingProxyType = SignalingProxyType.SOCKS5,
                signalingProxyHost = "socks-tls.example",
                signalingProxyPort = 443,
                signalingProxyUsername = "socks-user",
                signalingProxyPassword = "PROXY_TLS_SECRET_SENTINEL",
                signalingProxyAuthRequired = true,
                signalingProxyTls = true,
                mediaRelayPolicy = MediaRelayPolicy.RELAY_ONLY,
                turnRelayHost = "turn-tls.example",
                turnRelayPort = 443,
                turnRelayUsername = "turn-user",
                turnRelayPassword = "TURN_TLS_SECRET_SENTINEL",
                turnRelayRealm = "turn.example",
                turnRelayTransport = turnTransport,
            )
            val encoded = records.save(acc).encode()
            val stored = JSONArray(encoded).getJSONObject(0)
            assertTrue(stored.getBoolean("signalingProxyTls"))
            assertEquals(turnTransport.name, stored.getString("turnRelayTransport"))
            val restored = SipAccountRecords.decode(encoded).accounts.single()
            assertEquals(acc, restored)
            assertTrue(restored.enabled)
            assertFalse(restored.requiresPolicyReview)
        }
    }

    // Issue #591: one bad row must never drop the good rows, and its raw
    // text must be quarantined rather than thrown away. A row fails
    // readAccount when a required string field is absent (here: no
    // "password"), which used to abort the whole decode.
    @Test fun malformedRowIsQuarantinedAndGoodRowsSurviveSave() {
        val bad = JSONObject()
            .put("id", "bad-row").put("username", "quarantined-user")
            .put("domain", "example.invalid").put("quarantineMarker", "BAD_ROW_SENTINEL")
        val raw = JSONArray().put(line("a")).put(bad).put(line("b"))
        val records = SipAccountRecords.decode(raw.toString())
        assertEquals(listOf("a", "b"), records.accounts.map { it.id })
        assertEquals(1, records.quarantinedRowTexts.size)
        assertTrue(records.quarantinedRowTexts.single().contains("BAD_ROW_SENTINEL"))
        assertTrue(records.quarantinedRowTexts.single().contains("bad-row"))
        // Saving an unrelated good row keeps the other good row and the
        // quarantined raw text (in-memory); the encoded blob holds only
        // good rows, which re-decode to exactly those rows.
        val saved = records.save(records.accounts.last().copy(displayName = "Office"))
        assertEquals(listOf("a", "b"), saved.accounts.map { it.id })
        assertEquals(records.quarantinedRowTexts, saved.quarantinedRowTexts)
        val restored = SipAccountRecords.decode(saved.encode())
        assertEquals(listOf("a", "b"), restored.accounts.map { it.id })
        assertEquals("Office", restored.accounts.last().displayName)
        // The quarantine survives a delete of a good row too.
        val afterDelete = records.delete("a")
        assertEquals(listOf("b"), afterDelete.accounts.map { it.id })
        assertEquals(records.quarantinedRowTexts, afterDelete.quarantinedRowTexts)
    }

    @Test fun nonObjectElementsAreQuarantinedAndGoodRowsSurvive() {
        val raw = JSONArray().put(line("a")).put("junk-sentinel").put(42).put(line("b"))
        val records = SipAccountRecords.decode(raw.toString())
        assertEquals(listOf("a", "b"), records.accounts.map { it.id })
        assertEquals(listOf("junk-sentinel", "42"), records.quarantinedRowTexts)
        val restored = SipAccountRecords.decode(
            records.save(records.accounts.first().copy(displayName = "Home")).encode()
        )
        assertEquals(listOf("a", "b"), restored.accounts.map { it.id })
    }

    @Test fun withQuarantinedRowTextsMergesWithoutTouchingGoodRows() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        val merged = records.withQuarantinedRowTexts(listOf("bad-1", "bad-2"))
        assertEquals(listOf("a"), merged.accounts.map { it.id })
        assertEquals(listOf("bad-1", "bad-2"), merged.quarantinedRowTexts)
        // A later save preserves the merged quarantine.
        val saved = merged.save(records.accounts.single().copy(displayName = "Home"))
        assertEquals(listOf("bad-1", "bad-2"), saved.quarantinedRowTexts)
    }

    // Whole-store failures stay failures: truncated text and a non-array
    // root must throw so the repository can refuse to overwrite the blob
    // instead of treating the store as empty (issue #591).
    @Test fun truncatedJsonStillThrows() {
        try {
            SipAccountRecords.decode("[{\"id\":\"a\"")
            fail("expected decode of truncated JSON to throw")
        } catch (expected: Exception) {
            // JSONArray construction failure: whole-store unreadable.
        }
    }

    @Test fun nonArrayRootStillThrows() {
        try {
            SipAccountRecords.decode("{\"id\":\"a\"}")
            fail("expected decode of a non-array root to throw")
        } catch (expected: Exception) {
            // Non-array root: whole-store unreadable.
        }
    }

    @Test fun unknownSignalingProxyTlsOrTurnRelayTransportFailsClosed() {
        for ((key, value) in listOf(
            "signalingProxyTls" to "true",
            "signalingProxyTls" to 1,
            "signalingProxyTls" to JSONObject.NULL,
            "turnRelayTransport" to "QUIC",
            "turnRelayTransport" to 3,
            "turnRelayTransport" to JSONObject.NULL,
        )) {
            val raw = JSONArray().put(line("a").put(key, value)).put(line("b"))
            val records = SipAccountRecords.decode(raw.toString())
            val bad = records.accounts.first()
            assertTrue("$key=$value", bad.requiresPolicyReview)
            assertFalse("$key=$value", bad.enabled)
            assertSame(records, records.save(bad.copy(enabled = true)))
            val saved = records.save(records.accounts.last().copy(displayName = "Office"))
            val encoded = saved.encode()
            assertEquals(value, JSONArray(encoded).getJSONObject(0).get(key))
            val restored = SipAccountRecords.decode(encoded)
            assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
        }
    }

    // #750 Part B: SipAccount.videoEnabled persistence. Explicit values win;
    // a missing key (legacy row) defaults on read via the shared audio-only
    // classifier (no one-time migration pass or marker).
    @Test fun videoEnabledExplicitTrueAndFalseRoundTrip() {
        val records = SipAccountRecords.decode(JSONArray().put(line("a")).toString())
        val base = records.accounts.single()
        for (value in listOf(false, true)) {
            val account = base.copy(videoEnabled = value)
            val encoded = records.save(account).encode()
            val stored = JSONArray(encoded).getJSONObject(0)
            assertTrue(stored.has("videoEnabled"))
            assertEquals(value, stored.getBoolean("videoEnabled"))
            val restored = SipAccountRecords.decode(encoded).accounts.single()
            assertEquals(value, restored.videoEnabled)
            assertEquals(account, restored)
        }
    }

    @Test fun legacyRowWithoutVideoEnabledKey_voipMsAndSubdomainsDefaultFalse() {
        val voipForms = listOf(
            "voip.ms", "toronto3.voip.ms", "sip.voip.ms:5061",
            "sips://atlanta.voip.ms", "  TORONTO3.VOIP.MS ", "https://voip.ms/path?q=1",
        )
        for (domain in voipForms) {
            val raw = JSONArray().put(line("a").put("domain", domain))
            val account = SipAccountRecords.decode(raw.toString()).accounts.single()
            assertFalse("domain=$domain", account.videoEnabled)
            assertFalse("domain=$domain", account.requiresPolicyReview)
            assertTrue("domain=$domain", account.enabled)
        }
    }

    @Test fun legacyRowWithoutVideoEnabledKey_otherAndBlankDomainDefaultTrue() {
        // Blank/whitespace domain = unknown provider: keep today's behavior
        // (Video enabled), same as every non-voip.ms legacy account.
        val otherDomains = listOf(
            "pbx.lab.example.net", "fakevoip.ms", "voip.ms.evil.example",
            "sip.linphone.org", "192.168.1.10", "[2001:db8::1]:5061",
            "", "   ",
        )
        for (domain in otherDomains) {
            val raw = JSONArray().put(line("a").put("domain", domain))
            val account = SipAccountRecords.decode(raw.toString()).accounts.single()
            assertTrue("domain='$domain'", account.videoEnabled)
            assertFalse("domain='$domain'", account.requiresPolicyReview)
            assertTrue("domain='$domain'", account.enabled)
        }
    }

    @Test fun legacyRowBlankDomainWithVoipMsOutboundProxy_defaultsTrue_domainOnlyClassifier() {
        // AudioOnlyProviderPolicy is a domain-only check; outboundProxy
        // never feeds it, so an unknown/blank domain keeps the legacy true.
        val raw = JSONArray().put(
            line("a").put("domain", "").put("outboundProxy", "toronto3.voip.ms:5061")
        )
        val account = SipAccountRecords.decode(raw.toString()).accounts.single()
        assertTrue(account.videoEnabled)
    }

    @Test fun legacyVideoDefaultIsReadOnlyUntilAnExplicitWritePersistsIt() {
        val raw = JSONArray().put(line("a").put("domain", "toronto3.voip.ms")).put(line("b"))
        val records = SipAccountRecords.decode(raw.toString())
        val voip = records.accounts.first()
        val other = records.accounts.last()
        assertFalse(voip.videoEnabled)
        assertTrue(other.videoEnabled)
        // Saving an unrelated row does not write a key onto the untouched
        // legacy row: the default stays a read-time default, no flip-back.
        val untouchedEncoded = records.save(other.copy(displayName = "Office")).encode()
        assertFalse(JSONArray(untouchedEncoded).getJSONObject(0).has("videoEnabled"))
        assertEquals(false, SipAccountRecords.decode(untouchedEncoded).accounts.first().videoEnabled)
        // Explicit user edits are written and win on read, both directions.
        val voipOn = records.save(voip.copy(videoEnabled = true)).encode()
        assertTrue(JSONArray(voipOn).getJSONObject(0).getBoolean("videoEnabled"))
        assertTrue(SipAccountRecords.decode(voipOn).accounts.first().videoEnabled)
        val otherOff = records.save(other.copy(videoEnabled = false)).encode()
        assertFalse(JSONArray(otherOff).getJSONObject(1).getBoolean("videoEnabled"))
        assertFalse(SipAccountRecords.decode(otherOff).accounts.last().videoEnabled)
    }

    @Test fun videoEnabledSaveKeepsUnknownExtraKeys() {
        val raw = JSONArray().put(line("a").put("futureField", "keep-me").put("futureCount", 7))
        val records = SipAccountRecords.decode(raw.toString())
        val encoded = records.save(records.accounts.single().copy(videoEnabled = false)).encode()
        val row = JSONArray(encoded).getJSONObject(0)
        assertFalse(row.getBoolean("videoEnabled"))
        assertEquals("keep-me", row.getString("futureField"))
        assertEquals(7, row.getInt("futureCount"))
        assertFalse(SipAccountRecords.decode(encoded).accounts.single().videoEnabled)
    }

    @Test fun unknownVideoEnabledValueStaysDisabledAcrossSave() {
        for (value in listOf<Any>("true", 1, JSONObject.NULL)) {
            val raw = JSONArray().put(line("a").put("videoEnabled", value)).put(line("b"))
            val records = SipAccountRecords.decode(raw.toString())
            val bad = records.accounts.first()
            assertTrue("value=$value", bad.requiresPolicyReview)
            assertFalse("value=$value", bad.enabled)
            assertFalse("value=$value", bad.videoEnabled)
            assertSame(records, records.save(bad.copy(enabled = true)))
            val saved = records.save(records.accounts.last().copy(displayName = "Office"))
            val encoded = saved.encode()
            assertEquals(value, JSONArray(encoded).getJSONObject(0).get("videoEnabled"))
            val restored = SipAccountRecords.decode(encoded)
            assertEquals(listOf("b"), restored.accounts.filter { it.enabled }.map { it.id })
        }
    }
}
