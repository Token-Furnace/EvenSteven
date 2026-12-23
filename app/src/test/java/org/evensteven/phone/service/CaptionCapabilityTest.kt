package org.evensteven.phone.service

import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.service.captionmodel.CaptionModelPacks
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The capability matrix (#834, Task A): every row and every CPU gate.
 * Defaults are a phone that can run Nemotron; each test flips one fact.
 */
class CaptionCapabilityTest {

    private val nemotronBytes = CaptionModelPacks.NEMOTRON.totalBytes
    private val moonshineBytes = CaptionModelPacks.MOONSHINE.totalBytes
    private val margin = CaptionCapability.DOWNLOAD_SPACE_MARGIN_BYTES
    private val minRam = CaptionCapability.MIN_NEMOTRON_RAM_BYTES

    private fun facts(
        abi: String = "arm64-v8a",
        totalRamBytes: Long = minRam,
        freeStorageBytes: Long = nemotronBytes + margin,
        soc: String = "",
        nemotronEngineBundled: Boolean = true,
        moonshineEngineBundled: Boolean = true,
        storedSpeed: CaptionSpeed = CaptionSpeed.UNKNOWN,
        nemotronTooSlowForOneSide: Boolean = false,
        computePath: CaptionComputePath = CaptionComputePath.CPU,
    ) = CaptionCapabilityFacts(
        abi = abi,
        totalRamBytes = totalRamBytes,
        freeStorageBytes = freeStorageBytes,
        soc = soc,
        nemotronEngineBundled = nemotronEngineBundled,
        moonshineEngineBundled = moonshineEngineBundled,
        storedSpeed = storedSpeed,
        nemotronTooSlowForOneSide = nemotronTooSlowForOneSide,
        computePath = computePath,
    )

    // ---- matrix rows: NPU and GPU fall through to the CPU rule ----

    @Test
    fun `every compute path row falls through to the same CPU choice`() {
        for (path in CaptionComputePath.entries) {
            assertEquals(
                "row $path on a Nemotron-capable phone",
                CaptionModelPack.NEMOTRON,
                CaptionCapability.choose(facts(computePath = path)),
            )
            assertEquals(
                "row $path on a phone without arm64",
                CaptionModelPack.MOONSHINE,
                CaptionCapability.choose(facts(computePath = path, abi = "armeabi-v7a")),
            )
            assertEquals(
                "row $path with nothing bundled",
                CaptionModelPack.NONE,
                CaptionCapability.choose(
                    facts(
                        computePath = path,
                        nemotronEngineBundled = false,
                        moonshineEngineBundled = false,
                    ),
                ),
            )
        }
    }

    @Test
    fun `soc strings pick the accelerator rows that then fall through`() {
        assertEquals(CaptionComputePath.NPU, CaptionCapability.computePathForSoc("Qualcomm SM8650 qcom"))
        assertEquals(CaptionComputePath.NPU, CaptionCapability.computePathForSoc("google tensor g3"))
        assertEquals(CaptionComputePath.NPU, CaptionCapability.computePathForSoc("MediaTek Dimensity 8300"))
        assertEquals(CaptionComputePath.GPU, CaptionCapability.computePathForSoc("ARM Mali-G710 MC10"))
        assertEquals(CaptionComputePath.GPU, CaptionCapability.computePathForSoc("Adreno 650"))
        assertEquals(CaptionComputePath.CPU, CaptionCapability.computePathForSoc(""))
        assertEquals(CaptionComputePath.CPU, CaptionCapability.computePathForSoc("unknown chip"))
        // The row never changes the pack today: an NPU-row phone still gets
        // the CPU answer.
        val soc = "Qualcomm SM8650 qcom"
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(
                facts(soc = soc, computePath = CaptionCapability.computePathForSoc(soc)),
            ),
        )
    }

    // ---- CPU row: Nemotron gates ----

    @Test
    fun `capable arm64 phone with both engines downloads nemotron`() {
        assertEquals(CaptionModelPack.NEMOTRON, CaptionCapability.choose(facts()))
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(facts(abi = " arm64-v8a ")),
        )
    }

    @Test
    fun `nemotron needs arm64`() {
        for (abi in listOf("armeabi-v7a", "x86_64", "x86", "")) {
            assertEquals(
                "abi=$abi",
                CaptionModelPack.MOONSHINE,
                CaptionCapability.choose(facts(abi = abi)),
            )
        }
    }

    @Test
    fun `nemotron needs the ram floor, boundary included`() {
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(facts(totalRamBytes = minRam)),
        )
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(facts(totalRamBytes = minRam - 1)),
        )
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(facts(totalRamBytes = 4L * 1024 * 1024 * 1024)),
        )
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(facts(totalRamBytes = 0L)),
        )
    }

    @Test
    fun `nemotron needs its pack bytes plus the downloader margin`() {
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(facts(freeStorageBytes = nemotronBytes + margin)),
        )
        // One byte short of Nemotron still fits Moonshine comfortably.
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(facts(freeStorageBytes = nemotronBytes + margin - 1)),
        )
    }

    @Test
    fun `moonshine needs its pack bytes plus the margin too`() {
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(
                facts(abi = "armeabi-v7a", freeStorageBytes = moonshineBytes + margin),
            ),
        )
        assertEquals(
            CaptionModelPack.NONE,
            CaptionCapability.choose(
                facts(abi = "armeabi-v7a", freeStorageBytes = moonshineBytes + margin - 1),
            ),
        )
        assertEquals(
            CaptionModelPack.NONE,
            CaptionCapability.choose(facts(freeStorageBytes = 0L)),
        )
    }

    @Test
    fun `bundled engines gate each pack`() {
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(facts(nemotronEngineBundled = false)),
        )
        assertEquals(
            CaptionModelPack.NONE,
            CaptionCapability.choose(
                facts(nemotronEngineBundled = false, moonshineEngineBundled = false),
            ),
        )
        // Nemotron bundled but too little RAM, Moonshine not bundled: nothing.
        assertEquals(
            CaptionModelPack.NONE,
            CaptionCapability.choose(
                facts(totalRamBytes = minRam - 1, moonshineEngineBundled = false),
            ),
        )
    }

    // ---- CPU row: stored speed ----

    @Test
    fun `stored slow means one side, which still uses nemotron`() {
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(facts(storedSpeed = CaptionSpeed.SLOW)),
        )
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.choose(facts(storedSpeed = CaptionSpeed.FAST)),
        )
    }

    @Test
    fun `stored too slow for one side demotes to moonshine`() {
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.choose(facts(nemotronTooSlowForOneSide = true)),
        )
        assertEquals(
            CaptionModelPack.NONE,
            CaptionCapability.choose(
                facts(nemotronTooSlowForOneSide = true, moonshineEngineBundled = false),
            ),
        )
        // The hardware pack (used to pick the speed check) ignores the
        // stored verdict, so the demotion stays sticky between app starts.
        assertEquals(
            CaptionModelPack.NEMOTRON,
            CaptionCapability.hardwarePack(facts(nemotronTooSlowForOneSide = true)),
        )
        assertEquals(
            CaptionModelPack.MOONSHINE,
            CaptionCapability.hardwarePack(facts(abi = "armeabi-v7a")),
        )
    }

    // ---- the one downloadable backend a call may run ----

    @Test
    fun `downloadableToRun picks the chosen pack, falling back only to moonshine`() {
        data class Case(
            val chosen: CaptionModelPack,
            val nemotronReady: Boolean,
            val moonshineReady: Boolean,
            val expected: CaptionModelPack,
        )

        val cases = listOf(
            Case(CaptionModelPack.NEMOTRON, true, true, CaptionModelPack.NEMOTRON),
            Case(CaptionModelPack.NEMOTRON, true, false, CaptionModelPack.NEMOTRON),
            Case(CaptionModelPack.NEMOTRON, false, true, CaptionModelPack.MOONSHINE),
            Case(CaptionModelPack.NEMOTRON, false, false, CaptionModelPack.NEMOTRON),
            Case(CaptionModelPack.MOONSHINE, true, true, CaptionModelPack.MOONSHINE),
            Case(CaptionModelPack.MOONSHINE, false, true, CaptionModelPack.MOONSHINE),
            // A Moonshine-chosen phone (Nemotron gated out) never ungates a
            // leftover Nemotron model; it reports honestly unavailable instead.
            Case(CaptionModelPack.MOONSHINE, true, false, CaptionModelPack.MOONSHINE),
            Case(CaptionModelPack.MOONSHINE, false, false, CaptionModelPack.MOONSHINE),
            Case(CaptionModelPack.NONE, true, true, CaptionModelPack.NONE),
            Case(CaptionModelPack.NONE, false, false, CaptionModelPack.NONE),
        )
        for (case in cases) {
            assertEquals(
                "${case.chosen} nemotronReady=${case.nemotronReady} moonshineReady=${case.moonshineReady}",
                case.expected,
                CaptionCapability.downloadableToRun(
                    case.chosen,
                    case.nemotronReady,
                    case.moonshineReady,
                ),
            )
        }
    }
}
