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
 *   *   First launch with blank carrier -> "SIM N" effective fallback
 *   - Duplicate carriers (two SIMs both "Bell") -> both seeded "Bell"
 *   - Existing custom name respected (not overwritten)
 *   - Edit changes name
 *   - Clear to blank -> "SIM N" fallback
 *   - Replacement (new handle ID) -> new SIM seeded, old SIM's name kept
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
        // carrierName "Bell" for sim-1
        val name1 = repo.customNameForLoad(
            id = makeSimId(handleId = "sim-1"),
            candidates = listOf(makeSimId(handleId = "sim-1")),
            carrierName = "Bell"
        )
        assertEquals("Bell", name1)
        // Stored as custom name
        assertEquals("Bell", repo.getCustomName(makeSimId(handleId = "sim-1")))
    }

    @Test
    fun firstLaunchBlankCarrierNoStoredName() {
        clearPrefs()
        val repo = SimRepository(context)
        val name1 = repo.customNameForLoad(
            id = makeSimId(handleId = "sim-1"),
            candidates = listOf(makeSimId(handleId = "sim-1")),
            carrierName = ""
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
        // Both SIMs report carrier "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1, sim2), "Bell"))
        assertEquals("Bell", repo.customNameForLoad(sim2, listOf(sim1, sim2), "Bell"))
        assertEquals("Bell", repo.getCustomName(sim1))
        assertEquals("Bell", repo.getCustomName(sim2))
    }

    @Test
    fun existingCustomNameRespected() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // Pre-existing custom name "Personal"
        repo.setCustomName(sim1, "Personal")
        // Carrier is "Bell" but custom name wins
        assertEquals("Personal", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        assertEquals("Personal", repo.getCustomName(sim1))
    }

    @Test
    fun editChangesName() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // Seed with "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        // User edits to "Work"
        repo.setCustomName(sim1, "Work")
        assertEquals("Work", repo.getCustomName(sim1))
        // Reload respects edit (not carrier)
        assertEquals("Work", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
    }

    @Test
    fun clearToBlankRestoresSlotNumberFallback() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // Seed with "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        // User clears to blank
        repo.setCustomName(sim1, "")
        assertEquals("", repo.getCustomName(sim1))
        // Reload: seeded, no custom name -> "" (effectiveLabel shows "SIM N")
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
    }

    @Test
    fun replacementKeepsOldSimNameSeedsNewSim() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        val sim2 = makeSimId(handleId = "sim-2") // replacement SIM, different handleId
        // Old SIM sim-1 seeded with "Bell" (user label)
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        // New replacement SIM sim-2 with carrier "Rogers" - seeded independently
        assertEquals("Rogers", repo.customNameForLoad(sim2, listOf(sim1, sim2), "Rogers"))
        // Old SIM name unchanged even after replacement
        assertEquals("Bell", repo.getCustomName(sim1))
        // New SIM has its own name
        assertEquals("Rogers", repo.getCustomName(sim2))
    }

    @Test
    fun replacementOldHandleGoneNewHandlePersistsOwnLabel() {
        clearPrefs()
        val repo = SimRepository(context)
        val oldSim = makeSimId(handleId = "old-sim")
        val newSim = makeSimId(handleId = "new-sim") // same slot, different handleId
        // Old SIM user-labeled "Personal"
        assertEquals("Personal", repo.customNameForLoad(oldSim, listOf(oldSim), "Bell"))
        repo.setCustomName(oldSim, "Personal")
        // Old SIM removed; new SIM with carrier "Telus" seeded on its own identity
        assertEquals("Telus", repo.customNameForLoad(newSim, listOf(newSim), "Telus"))
        // Old SIM's stored label persists (not inherited by replacement)
        assertEquals("Personal", repo.getCustomName(oldSim))
    }

    @Test
    fun refreshRestartNamesStable() {

    @Test
    fun refreshRestartNamesStable() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        // First load seeds "Bell"
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        // Second load (refresh/restart) respects stored name, no auto-rename
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Telus"))
        // Even if carrier changed to "Telus", custom name "Bell" is kept
        assertEquals("Bell", repo.getCustomName(sim1))
    }
}
