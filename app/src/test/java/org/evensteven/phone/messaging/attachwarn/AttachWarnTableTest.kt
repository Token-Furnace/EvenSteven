package org.evensteven.phone.messaging.attachwarn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AttachWarnTableTest {

    private fun table(json: String) = parseAttachTable(json)

    @Test
    fun failsRule_zeroDeliveredFiveAttemptsTwoDaysSpan_isFails() {
        val cells = List(5) { i ->
            AttachCell(arrived = false, date = if (i < 2) "2026-12-18" else "2026-12-20", status = "undelivered")
        }
        assertEquals(AttachTier.FAILS, tierOfCells(cells))
    }

    @Test
    fun failsRule_singleDaySpan_isNotFails() {
        val cells = List(5) { AttachCell(arrived = false, date = "2026-12-20", status = "undelivered") }
        assertEquals(AttachTier.INCONCLUSIVE, tierOfCells(cells))
    }

    @Test
    fun failsRule_fourAttempts_isNotFails() {
        val cells = List(4) { AttachCell(arrived = false, date = "2026-12-18") }
        assertEquals(AttachTier.INCONCLUSIVE, tierOfCells(cells))
    }

    @Test
    fun intermittent_threeOfSix_isUnreliable() {
        val cells = List(6) { i -> AttachCell(arrived = i < 3, date = "2026-12-20") }
        assertEquals(AttachTier.UNRELIABLE, tierOfCells(cells))
    }

    @Test
    fun allArrived_isWorks() {
        val cells = List(3) { AttachCell(arrived = true, date = "2026-12-20") }
        assertEquals(AttachTier.WORKS, tierOfCells(cells))
    }

    @Test
    fun emptyCells_inconclusive() {
        assertEquals(AttachTier.INCONCLUSIVE, tierOfCells(emptyList()))
    }

    @Test
    fun shippedAsset_hasNoFailsRowsToday() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val fails = t.providers.flatMap { p -> p.routes.flatMap { r -> r.rows } }.filter { it.tier == AttachTier.FAILS }
        assertTrue("no fails rows today: mp3 81KB is a single 0/1 send below threshold", fails.isEmpty())
        val mp3 = t.rowsOf("voip.ms", "token").first { it.id == "audio-mp3-40kb-token" }
        assertEquals(AttachTier.UNRELIABLE, mp3.tier)
        assertEquals(3, mp3.delivered)
        assertEquals(6, mp3.attempts)
    }

    @Test
    fun spoof_jpgNameMp3Content_triggersByContentOnly() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        // A .jpg-named file whose content is MP3: detection reads magic bytes, never the name.
        val bytes = ByteArray(40000) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, bytes, 0, 3)
        val canonical = canonicalType(detectAttachmentType(bytes)!!)
        assertEquals("audio/mpeg", canonical)
        val row = warnDecision(t, "voip.ms", "token", canonical, bytes.size.toLong(), { _, _ -> false })
        assertNotNull("mp3 content triggers the unreliable row regardless of filename", row)
        assertEquals(AttachTier.UNRELIABLE, row!!.tier)
    }

    @Test
    fun renamedMp3AudioExtension_triggers() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val bytes = ByteArray(30000) { 0 }
        bytes[0] = 0xFF.toByte(); bytes[1] = 0xFB.toByte()
        val canonical = canonicalType(detectAttachmentType(bytes)!!)
        assertEquals("audio/mpeg", canonical)
        assertNotNull(warnDecision(t, "voip.ms", "token", canonical, bytes.size.toLong(), { _, _ -> false }))
    }

    @Test
    fun worksType_noPopup_zeroBehaviorChange() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val wav = ByteArray(30000) { 0 }
        System.arraycopy("RIFF".toByteArray(), 0, wav, 0, 4)
        System.arraycopy("WAVE".toByteArray(), 0, wav, 8, 4)
        val canonical = canonicalType(detectAttachmentType(wav)!!)
        assertEquals("audio/wav", canonical)
        assertNull("works row: no popup", warnDecision(t, "voip.ms", "token", canonical, wav.size.toLong(), { _, _ -> false }))
    }

    @Test
    fun wrongProvider_noPopup() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val bytes = ByteArray(40000) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, bytes, 0, 3)
        val canonical = canonicalType(detectAttachmentType(bytes)!!)
        assertNull(warnDecision(t, "telnyx", "token", canonical, bytes.size.toLong(), { _, _ -> false }))
        assertNull(warnDecision(t, "voip.ms", "relay", canonical, bytes.size.toLong(), { _, _ -> false }))
    }

    @Test
    fun sizeBoundary_rows() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val canonical = "audio/mpeg"
        val bytes = ByteArray(61440) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, bytes, 0, 3)
        assertNotNull(warnDecision(t, "voip.ms", "token", canonical, 61440, { _, _ -> false }))
        assertNull(warnDecision(t, "voip.ms", "token", canonical, 61441, { _, _ -> false }))
        assertNull(warnDecision(t, "voip.ms", "token", canonical, 20479, { _, _ -> false }))
        assertNotNull(warnDecision(t, "voip.ms", "token", canonical, 20480, { _, _ -> false }))
    }

    @Test
    fun preResizeRawPickedBytes_notPostResizeSynthesized() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val raw = ByteArray(40000) { 0 }
        System.arraycopy("ID3".toByteArray(), 0, raw, 0, 3)
        val canonical = canonicalType(detectAttachmentType(raw)!!)
        assertNotNull("pre-resize raw picked bytes trigger", warnDecision(t, "voip.ms", "token", canonical, raw.size.toLong(), { _, _ -> false }))
        val jpeg = ByteArray(30000) { 0 }
        jpeg[0] = 0xFF.toByte(); jpeg[1] = 0xD8.toByte(); jpeg[2] = 0xFF.toByte()
        val postResize = canonicalType(detectAttachmentType(jpeg)!!)
        assertEquals("image/jpeg", postResize)
        assertNull("post-resize synthesized type has no rows today", warnDecision(t, "voip.ms", "token", postResize, 30000, { _, _ -> false }))
    }

    @Test
    fun amrM4aOgg_warningCoveredSameIntermittentWarning_noOwnRows() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val rows = t.rowsOf("voip.ms", "token")
        assertTrue(rows.none { it.type == "audio/amr" || it.type == "audio/ogg" })
        for (fam in listOf("audio/amr", "audio/ogg", "audio/mp4")) {
            val row = warnDecision(t, "voip.ms", "token", fam, 50000, { _, _ -> false })
            assertNotNull("$fam covered by the same intermittent audio warning", row)
            assertEquals(AttachTier.UNRELIABLE, row!!.tier)
        }
    }

    @Test
    fun threeGp_exactWorksRow_noPopup() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        assertNull(warnDecision(t, "voip.ms", "token", "video/3gpp", 90000, { _, _ -> false }))
    }

    @Test
    fun dontWarnAgain_unreliableOnly_neverAutoSuppressesFails() {
        val path = listOf(
            "src/main/assets/provider_attach_results.json",
            "app/src/main/assets/provider_attach_results.json"
        ).first { java.io.File(it).exists() }
        val t = table(java.io.File(path).readText())
        val mp3 = "audio/mpeg"
        assertNull("opted-out unreliable is suppressed", warnDecision(t, "voip.ms", "token", mp3, 40000, { _, _ -> true }))
        val failsCells = List(5) { i -> AttachCell(arrived = false, date = if (i < 2) "2026-12-18" else "2026-12-20") }
        val failsRow = AttachRow(id = "fixture-fails", type = mp3, label = "MP3", cells = failsCells)
        val fixture = t.copy(providers = t.providers.map { p ->
            if (p.id.equals("voip.ms", ignoreCase = true)) p.copy(routes = p.routes.map { r ->
                if (r.id == "token") r.copy(rows = r.rows + failsRow) else r
            }) else p
        })
        val row = warnDecision(fixture, "voip.ms", "token", mp3, 40000, { _, _ -> true })
        assertNotNull("fails tier warns even with the opt-out set", row)
        assertEquals(AttachTier.FAILS, row!!.tier)
    }

    @Test
    fun staleRow_wordingWindow() {
        val t = table("""{"lastTested":"2026-12-20","staleDays":90,"appVersion":"1","carrierLabel":"c","providers":[]}""")
        val fresh = AttachRow(id = "r", label = "MP3", tested = "2026-12-20", cells = emptyList())
        val old = AttachRow(id = "o", label = "MP3", tested = "2026-09-01", cells = emptyList())
        assertTrue(!rowStale(t, fresh, "2026-12-20"))
        assertTrue(rowStale(t, old, "2026-12-20"))
    }
}
