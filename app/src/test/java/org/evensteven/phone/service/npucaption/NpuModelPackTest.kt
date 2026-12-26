package org.evensteven.phone.service.npucaption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The pack table: sizes and hashes from MODEL-35.txt / MODEL.txt, one chip entry. */
class NpuModelPackTest {

    @Test
    fun nemotron35_pinnedFromMODEL35() {
        val pack = NpuModelPacks.NEMOTRON_35
        assertEquals("SM8750", pack.chip)
        assertEquals(443068258L, pack.archiveBytes)
        assertEquals("the download text names what is fetched", 443, pack.downloadMb)
        assertEquals("installed and freed space", 650, pack.totalMb)
        assertEquals("ecb219a8289258d62907dbd941f904afb4857c1f51603955a9568759021f8001", pack.archiveSha256)
        val byName = pack.files.associate { it.name to it }
        assertEquals(29978624L, byName["decoder.bin"]?.bytes)
        assertEquals("4c97678937969d5347b1a1b861c27bc6cde3a0e9b76221c011b6ec19a5fbb72b", byName["decoder.bin"]?.sha256)
        assertEquals(610848768L, byName["encoder.bin"]?.bytes)
        assertEquals("11f3295bc29b773c63085520f5a2159372b4c0b94ad41931d9b04f7606d3f514", byName["encoder.bin"]?.sha256)
        assertEquals(9732096L, byName["joiner.bin"]?.bytes)
        assertEquals("8232c88b1817ffa352a69efcdfbd494b229ffddbc6edd95dcf7e9929859f27a9", byName["joiner.bin"]?.sha256)
        assertEquals(131440L, byName["tokens.txt"]?.bytes)
        assertEquals("729cc103155bafa785f9cd45746cd41cabe97eab7182fc04d594129587958f8a", byName["tokens.txt"]?.sha256)
        assertEquals(29978624L + 610848768L + 9732096L + 131440L, pack.storedBytes)
        assertEquals("nemotron35-npu-1120", pack.dirName)
        // "en" for now; a bench decides en or null (see the pack table).
        assertEquals("en", pack.language)
        assertFalse(pack.licence.needsAcceptance)
    }

    @Test
    fun en06b_pinnedFromMODEL() {
        val pack = NpuModelPacks.EN_06B
        assertEquals("SM8750", pack.chip)
        assertEquals(424601441L, pack.archiveBytes)
        assertEquals("39d936383c0802c770ba1ffa7c60711376853d7110b158fd3ed10234cd84871c", pack.archiveSha256)
        val byName = pack.files.associate { it.name to it }
        assertEquals(14540800L, byName["decoder.bin"]?.bytes)
        assertEquals("71435c6b2a452283a05de1689963dd245a0fa636ea639a4a8f27677d2e1e3b5c", byName["decoder.bin"]?.sha256)
        assertEquals(607068160L, byName["encoder.bin"]?.bytes)
        assertEquals("3367c6cb4f5f1d7045838be5d0b3460104f84410c194752f0be744cd5e85033c", byName["encoder.bin"]?.sha256)
        assertEquals(1826816L, byName["joiner.bin"]?.bytes)
        assertEquals("afdc76e6a3d543542a1dd5753942c377978e0f2c2907a22b0d9d0300de32d3c2", byName["joiner.bin"]?.sha256)
        assertEquals(8952L, byName["tokens.txt"]?.bytes)
        assertEquals("dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff", byName["tokens.txt"]?.sha256)
    }

    @Test
    fun chipTable_oneEntry() {
        assertEquals(1, NpuChips.SUPPORTED.size)
        val pack = NpuModelPacks.forChip("SM8750")
        assertNotNull(pack)
    }

    @Test
    fun selected_isNemotron35() {
        assertEquals("nemotron-35", NpuModelPacks.SELECTED_PACK_ID)
        assertEquals("nemotron-35", NpuModelPacks.selected().id)
    }

    @Test
    fun unselectedPack_offeredForRemoval() {
        val other = NpuModelPacks.unselected()
        assertTrue(other != null && other.id != NpuModelPacks.selected().id)
    }
}
