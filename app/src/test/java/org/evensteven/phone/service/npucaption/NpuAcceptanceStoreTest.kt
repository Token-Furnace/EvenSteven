package org.evensteven.phone.service.npucaption

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NpuAcceptanceStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun roundtrip_andRemovalStamp() {
        val store = NpuAcceptanceStore(File(tmp.root, "accept"))
        val pack = NpuModelPacks.EN_06B
        val key = NpuAcceptance.key(pack.licence.id, pack.licence.version, pack.id)
        assertNull(store.load(key))
        val record = NpuAcceptanceRecord(
            licenceId = pack.licence.id,
            licenceVersion = pack.licence.version,
            packId = pack.id,
            licenceFingerprint = "fp",
            summaryVersion = "1",
            summaryLanguage = "en",
            modelFiles = mapOf("tokens.txt" to "hash"),
            acceptedAt = "2026-12-25T00:00:00+01:00",
            appVersion = "1.2.0",
        )
        store.save(key, record)
        val loaded = store.load(key)
        assertEquals("fp", loaded?.licenceFingerprint)
        assertTrue(NpuAcceptance.accepted(loaded))
        store.save(key, loaded!!.copy(removedAt = "2026-12-25T01:00:00+01:00"))
        assertFalse(NpuAcceptance.accepted(store.load(key)))
        store.delete(key)
        assertNull(store.load(key))
    }

    @Test
    fun key_distinctPerLicencePack() {
        val a = NpuAcceptance.key("L1", "v1", "p1")
        val b = NpuAcceptance.key("L1", "v1", "p2")
        val c = NpuAcceptance.key("L1", "v2", "p1")
        assertTrue(a != b && a != c && b != c)
    }
}
