package org.evensteven.phone.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.model.CallLineId
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * SIM-NAME26: SIM name seeding on first launch.
 *
 * Tests the carrier-name seeding behavior of [SimRepository]:
 *   - First launch with carrier name -> carrier name used
 *   - First launch with blank carrier -> no stored name (effectiveLabel "SIM N")
 *   - Duplicate carriers (two SIMs both "Bell") -> both seeded independently
 *   - Existing custom name respected (not overwritten)
 *   - Edit changes name
 *   - Clear to blank -> "SIM N" fallback
 *   - Replacement (new handle ID in same slot) -> inherits old SIM's user name
 *   - Refresh/restart -> names stable (no auto-rename)
 *
 * Runs on device/emulator only (needs Android Context for SharedPreferences).
 */
@RunWith(AndroidJUnit4::class)
class SimRepositoryNameSeedTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun makeSimId(
        packageName: String = "org.evensteven.phone",
        componentClassName: String = "org.evensteven.phone.TelecomConnectionService",
        handleId: String,
        userId: Int = 0
    ): CallLineId.Sim = CallLineId.Sim(
        packageName = packageName,
        componentClassName = componentClassName,
        handleId = handleId,
        userId = userId
    )

    private fun clearPrefs() {
        context.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
            .edit().clear().apply()
    }

    @Test
    fun firstLaunchStoresCarrierName() {
        clearPrefs()
        val repo = SimRepository(context)
        // First SIM in slot 0 gets carrier name seeded
        val name1 = repo.customNameForLoad(
            id = makeSimId(handleId = "sim-1"),
            candidates = listOf(makeSimId(handleId = "sim-1")),
            carrierName = "Bell",
            slotIndex = 0
        )
        assertEquals("Bell", name1)
        assertEquals("Bell", repo.getCustomName(makeSimId(handleId = "sim-1")))
    }

    @Test
    fun firstLaunchBlankCarrierNoStoredName() {
        clearPrefs()
        val repo = SimRepository(context)
        val name1 = repo.customNameForLoad(
            id = makeSimId(handleId = "sim-1"),
            candidates = listOf(makeSimId(handleId = "sim-1")),
            carrierName = "",
            slotIndex = 0
        )
        assertEquals("", name1)
        // Nothing stored - effectiveLabel falls back to "SIM N"
        assertEquals("", repo.getCustomName(makeSimId(handleId = "sim-1")))
    }

    @Test
    fun duplicateCarriersBothSeeded() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        val sim2 = makeSimId(handleId = "sim-2")
        // Two SIMs in different slots, both report carrier "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1, sim2), "Bell", slotIndex = 0))
        assertEquals("Bell", repo.customNameForLoad(sim2, listOf(sim1, sim2), "Bell", slotIndex = 1))
        assertEquals("Bell", repo.getCustomName(sim1))
        assertEquals("Bell", repo.getCustomName(sim2))
    }

    @Test
    fun existingCustomNameRespected() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // Pre-existing custom name "Personal"
        repo.setCustomName(sim1, "Personal", slotIndex = 0)
        // Carrier is "Bell" but custom name wins
        assertEquals("Personal", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        assertEquals("Personal", repo.getCustomName(sim1))
    }

    @Test
    fun editChangesName() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // Seed with "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        // User edits to "Work"
        repo.setCustomName(sim1, "Work", slotIndex = 0)
        assertEquals("Work", repo.getCustomName(sim1))
        // Reload respects edit (not carrier)
        assertEquals("Work", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
    }

    @Test
    fun clearToBlankRestoresSlotNumberFallback() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // Seed with "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        // User clears to blank
        repo.setCustomName(sim1, "", slotIndex = 0)
        assertEquals("", repo.getCustomName(sim1))
        // Reload: seeded, no custom name -> "" (effectiveLabel shows "SIM N")
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
    }

    @Test
    fun replacementKeepsOldSimNameSeedsNewSim() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        val sim2 = makeSimId(handleId = "sim-2") // different slot, different handleId
        // Old SIM sim-1 seeded with "Bell" in slot 0
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        // sim-2 is a new SIM in a different slot, seeded with "Rogers"
        assertEquals("Rogers", repo.customNameForLoad(sim2, listOf(sim1, sim2), "Rogers", slotIndex = 1))
        // sim-1's name is unchanged
        assertEquals("Bell", repo.getCustomName(sim1))
    }

    @Test
    fun replacementOldHandleGoneNewHandleInheritsName() {
        clearPrefs()
        val repo = SimRepository(context)
        val oldSim = makeSimId(handleId = "old-sim")
        val newSim = makeSimId(handleId = "new-sim") // same slot 0, different handleId (replacement)
        // Old SIM user-labeled "Personal" before any seeding
        repo.setCustomName(oldSim, "Personal", slotIndex = 0)
        // customNameForLoad respects existing custom name "Personal" over carrier "Bell"
        assertEquals("Personal", repo.customNameForLoad(oldSim, listOf(oldSim), "Bell", slotIndex = 0))
        // New SIM in same slot inherits "Personal" from old SIM (not carrier "Telus")
        assertEquals("Personal", repo.customNameForLoad(newSim, listOf(newSim), "Telus", slotIndex = 0))
        // Old SIM's stored label persists (not overwritten by replacement)
        assertEquals("Personal", repo.getCustomName(oldSim))
    }

    @Test
    fun replacementOldHandleGoneNewHandleInheritsClearedName() {
        clearPrefs()
        val repo = SimRepository(context)
        val oldSim = makeSimId(handleId = "old-sim")
        val newSim = makeSimId(handleId = "new-sim") // same slot 0, different handleId
        // Old SIM user-labeled "Personal", then cleared
        repo.setCustomName(oldSim, "Personal", slotIndex = 0)
        repo.setCustomName(oldSim, "", slotIndex = 0)
        // New SIM in same slot should NOT inherit "Personal" - cleared means SIM N
        assertEquals("", repo.customNameForLoad(newSim, listOf(newSim), "Telus", slotIndex = 0))
    }

    @Test
    fun refreshRestartNamesStable() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // First load seeds "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        // Second load (refresh/restart) respects stored name, no auto-rename
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Telus", slotIndex = 0))
        // Even if carrier changed to "Telus", custom name "Bell" is kept
        assertEquals("Bell", repo.getCustomName(sim1))
    }
}
