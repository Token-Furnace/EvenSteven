package org.evensteven.phone.messaging.attachwarn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachWarnTableTest {

    private fun table(json: String) = parseAttachTable(json)

    private fun asset(): String {
        val path = listOf(
            "src/main/assets/provider_results.json",
            "app/src/main/assets/provider_results.json"
        ).first { java.io.File(it).exists() }
        return java.io.File(path).readText()
    }

    private fun shipped(): AttachResultsTable = table(asset())

    @Test
    fun shippedAsset_failsRowsOnlyByEvidenceVideo() {
        val t = shipped()
        val fails = t.rows.filter { it.tier == AttachTier.FAILS }
        assertEquals("only the video row fails, by evidence (488 refusals), counts honest",
            listOf("provider.voipms.video-not-carried"), fails.map { it.id })
        val mp3 = t.rowsOf("voip.ms", "token").first { it.id == "provider.voipms.audio-mp3-40kb-token" }
        assertEquals(AttachTier.UNRELIABLE, mp3.tier)
        assertEquals(3, mp3.arrived)
        assertEquals(6, mp3.attempts)
        val single = t.rowsOf("voip.ms", "token").first { it.id == "provider.voipms.audio-mp3-81kb-stereo-token" }
        assertEquals(AttachTier.INCONCLUSIVE, single.tier)
    }

    @Test
    fun shippedAsset_publishFalseFixturesNeverShip() {
        val t = shipped()
        assertTrue(t.rows.none { it.id.startsWith("provider.exampleprovider.") })
    }

    @Test
    fun spoof_jpgNameMp3Content_triggersByContentOnly() {
        val t = shipped()
        // A .jpg-named file whose content is MP3: detection reads magic bytes, never the name.
        val bytes = ByteArray(40000) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, bytes, 0, 3)
        val canonical = canonicalType(detectAttachmentType(bytes)!!)
        assertEquals("audio/mpeg", canonical)
        val row = warnDecision(t, "voip.ms", "token", canonical, bytes.size.toLong(), { _, _, _ -> false })
        assertNotNull("mp3 content triggers the unreliable row regardless of filename", row)
        assertEquals(AttachTier.UNRELIABLE, row!!.tier)
    }

    @Test
    fun renamedMp3AudioExtension_triggers() {
        val t = shipped()
        val bytes = ByteArray(30000) { 0 }
        bytes[0] = 0xFF.toByte(); bytes[1] = 0xFB.toByte()
        val canonical = canonicalType(detectAttachmentType(bytes)!!)
        assertEquals("audio/mpeg", canonical)
        assertNotNull(warnDecision(t, "voip.ms", "token", canonical, bytes.size.toLong(), { _, _, _ -> false }))
    }

    @Test
    fun worksType_noPopup_zeroBehaviorChange() {
        val t = shipped()
        val wav = ByteArray(30000) { 0 }
        System.arraycopy("RIFF".toByteArray(), 0, wav, 0, 4)
        System.arraycopy("WAVE".toByteArray(), 0, wav, 8, 4)
        val canonical = canonicalType(detectAttachmentType(wav)!!)
        assertEquals("audio/wav", canonical)
        assertNull("works row: no popup", warnDecision(t, "voip.ms", "token", canonical, wav.size.toLong(), { _, _, _ -> false }))
    }

    @Test
    fun wrongProvider_noPopup() {
        val t = shipped()
        val bytes = ByteArray(40000) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, bytes, 0, 3)
        val canonical = canonicalType(detectAttachmentType(bytes)!!)
        assertNull(warnDecision(t, "telnyx", "token", canonical, bytes.size.toLong(), { _, _, _ -> false }))
        assertNull(warnDecision(t, "voip.ms", "relay", canonical, bytes.size.toLong(), { _, _, _ -> false }))
    }

    @Test
    fun sizeBoundary_rows() {
        val t = shipped()
        val canonical = "audio/mpeg"
        val bytes = ByteArray(61440) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, bytes, 0, 3)
        assertNotNull(warnDecision(t, "voip.ms", "token", canonical, 61440, { _, _, _ -> false }))
        assertNull(warnDecision(t, "voip.ms", "token", canonical, 61441, { _, _, _ -> false }))
        assertNull(warnDecision(t, "voip.ms", "token", canonical, 20479, { _, _, _ -> false }))
        assertNotNull(warnDecision(t, "voip.ms", "token", canonical, 20480, { _, _, _ -> false }))
    }

    @Test
    fun preResizeRawPickedBytes_notPostResizeSynthesized() {
        val t = shipped()
        val raw = ByteArray(40000) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, raw, 0, 3)
        val canonical = canonicalType(detectAttachmentType(raw)!!)
        assertNotNull("pre-resize raw picked bytes trigger", warnDecision(t, "voip.ms", "token", canonical, raw.size.toLong(), { _, _, _ -> false }))
        val jpeg = ByteArray(30000) { 0 }
        jpeg[0] = 0xFF.toByte(); jpeg[1] = 0xD8.toByte(); jpeg[2] = 0xFF.toByte()
        val postResize = canonicalType(detectAttachmentType(jpeg)!!)
        assertEquals("image/jpeg", postResize)
        assertNull("post-resize synthesized type has no rows today", warnDecision(t, "voip.ms", "token", postResize, 30000, { _, _, _ -> false }))
    }

    @Test
    fun amrM4aOgg_warningCoveredSameIntermittentWarning_noOwnRows() {
        val t = shipped()
        val rows = t.rowsOf("voip.ms", "token")
        assertTrue(rows.none { rowMime(it) == "audio/amr" || rowMime(it) == "audio/ogg" })
        for (fam in listOf("audio/amr", "audio/ogg", "audio/mp4")) {
            val row = warnDecision(t, "voip.ms", "token", fam, 50000, { _, _, _ -> false })
            assertNotNull("$fam covered by the same intermittent audio warning", row)
            assertEquals(AttachTier.UNRELIABLE, row!!.tier)
        }
    }

    @Test
    fun threeGp_exactWorksRow_noPopup() {
        val t = shipped()
        assertNull(warnDecision(t, "voip.ms", "token", "video/3gpp", 90000, { _, _, _ -> false }))
    }

    @Test
    fun dontWarnAgain_unreliableOnly_neverAutoSuppressesFails() {
        val t = shipped()
        val mp3 = "audio/mpeg"
        assertNull("opted-out unreliable is suppressed", warnDecision(t, "voip.ms", "token", mp3, 40000, { _, _, _ -> true }))
        val failsRow = AttachRow(
            id = "fixture-fails",
            provider = "voip.ms",
            route = "voip.ms token route (3CX webhook)",
            attachmentType = "audio",
            tier = AttachTier.FAILS,
            attempts = 5,
            arrived = 0,
            firstDate = "2026-12-18",
            lastTested = "2026-12-20",
            triggerWhen = "audio/mpeg fixture fails row",
            optOutSupported = false
        )
        val fixture = t.copy(rows = t.rows + failsRow)
        val row = warnDecision(fixture, "voip.ms", "token", mp3, 40000, { _, _, _ -> true })
        assertNotNull("fails tier warns even with the opt-out set", row)
        assertEquals(AttachTier.FAILS, row!!.tier)
    }

    @Test
    fun staleRow_wordingWindow() {
        val t = table("""{"rows":[]}""")
        val fresh = AttachRow(id = "r", provider = "voip.ms", route = "voip.ms token route (3CX webhook)", attachmentType = "audio", tier = AttachTier.WORKS, attempts = 1, arrived = 1, lastTested = "2026-12-20")
        val old = AttachRow(id = "o", provider = "voip.ms", route = "voip.ms token route (3CX webhook)", attachmentType = "audio", tier = AttachTier.WORKS, attempts = 1, arrived = 1, lastTested = "2026-09-01")
        assertTrue(!rowStale(t, fresh, "2026-12-20"))
        assertTrue(rowStale(t, old, "2026-12-20"))
    }

    @Test
    fun markedMessageIds_onlyMayPublishShip() {
        val json = """{"rows":[{
            "id": "provider.fixture.audio-x", "provider": "fixture", "route": "fixture route",
            "attachmentType": "audio", "size": 100, "tier": "works", "attempts": 1, "arrived": 1,
            "firstDate": "2026-01-01", "lastTested": "2026-01-01", "statusesSeen": [],
            "messageIds": [{"value": "keep-1", "mayPublish": true}, {"value": "lab-2", "mayPublish": false}],
            "carrier": null, "evidencePath": "lab-not-published/x", "resultsPageAnchor": "audio",
            "triggerWhen": null, "fallbackNote": null, "supportMessageTemplate": null,
            "plainText": null, "exactWords": [], "publish": true}]}"""
        val row = table(json).rows.first()
        assertEquals(listOf("keep-1"), row.providerMessageIds)
    }
}
