package org.evensteven.phone.service.npucaption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which pack a phone gets and which phones take the CPU route (#834). */
class CpuCaptionsTest {

    private fun eligible(
        enabled: Boolean = true,
        arm64: Boolean = true,
        sdk: Int = 33,
        totalMem: Long = 5_600_000_000L,
        hasNpuPack: Boolean = false,
    ) = CpuCaptions.eligible(enabled, arm64, sdk, totalMem, hasNpuPack)

    @Test
    fun aSixGigabyteArm64PhoneWithoutNpuModelIsEligible() = assertTrue(eligible())

    @Test
    fun eachGateAloneRefuses() {
        assertFalse(eligible(enabled = false))
        assertFalse(eligible(arm64 = false))
        assertFalse(eligible(sdk = 30))
        assertFalse(eligible(totalMem = 4_100_000_000L))
        assertFalse(eligible(hasNpuPack = true))
    }

    @Test
    fun aChipInTheTableKeepsItsNpuPackWhetherOrNotTheCpuRouteIsOn() {
        for (cpu in listOf(true, false)) {
            assertEquals(NpuModelPacks.NEMOTRON_35, NpuModelPacks.selected("SM8750", cpu))
        }
    }

    @Test
    fun otherChipsGetTheCpuPackOnlyWithTheRouteOn() {
        assertEquals(NpuModelPacks.CPU_35, NpuModelPacks.selected("SM8250", cpuEnabled = true))
        assertEquals(NpuModelPacks.NEMOTRON_35, NpuModelPacks.selected("SM8250", cpuEnabled = false))
        assertEquals(NpuModelPacks.NEMOTRON_35, NpuModelPacks.selected(null, cpuEnabled = true))
        assertEquals(NpuModelPacks.NEMOTRON_35, NpuModelPacks.selected("", cpuEnabled = true))
    }

    @Test
    fun onlyAPackOfTheSameBackendIsOfferedForRemoval() {
        assertEquals(NpuModelPacks.EN_06B, NpuModelPacks.unselected(NpuModelPacks.NEMOTRON_35))
        assertNull(NpuModelPacks.unselected(NpuModelPacks.CPU_35))
    }

    @Test
    fun theCpuPackIsPinnedAndAsksForNoNvidiaTerms() {
        val pack = NpuModelPacks.CPU_35
        assertEquals(CaptionBackend.CPU, pack.backend)
        assertEquals(475276334L, pack.archiveBytes)
        assertEquals(pack.files.sumOf { it.bytes }, pack.storedBytes)
        assertEquals(
            listOf("decoder", "encoder", "joiner", "tokens"),
            pack.files.map { it.name.substringBefore('.') },
        )
        assertFalse(pack.licence.needsAcceptance)
        assertTrue(NpuModelDownloader.freeSpaceNeeded(pack) > pack.archiveBytes + pack.storedBytes)
    }
}
