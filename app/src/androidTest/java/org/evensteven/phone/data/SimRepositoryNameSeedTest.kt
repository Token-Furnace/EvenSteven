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
 *   - Existing custom name respected (not overwritten by carrier)
 *   - Edit changes name
 *   - Clear to blank -> no stored name (effectiveLabel "SIM N" fallback)
 *   - Replacement (new handle ID) -> new SIM seeded independently, old SIM kept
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
        val name1 = repo.customNameForLoad(
            id = makeSimId(handleId = "sim-1"),
            candidates = listOf(makeSimId(handleId = "sim-1")),
            carrierName = "Bell"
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
            carrierName = ""
        )
        assertEquals("", name1)
        assertEquals("", repo.getCustomName(makeSimId(handleId = "sim-1")))
    }

    @Test
    fun duplicateCarriersBothSeeded() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        val sim2 = makeSimId(handleId = "sim-2")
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
        repo.setCustomName(sim1, "Personal")
        assertEquals("Personal", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        assertEquals("Personal", repo.getCustomName(sim1))
    }

    @Test
    fun editChangesName() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        repo.setCustomName(sim1, "Work")
        assertEquals("Work", repo.getCustomName(sim1))
        assertEquals("Work", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
    }

    @Test
    fun clearToBlankRestoresSlotNumberFallback() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        repo.setCustomName(sim1, "")
        assertEquals("", repo.getCustomName(sim1))
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
    }

    @Test
    fun replacementKeepsOldSimNameSeedsNewSim() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        val sim2 = makeSimId(handleId = "sim-2")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        assertEquals("Rogers", repo.customNameForLoad(sim2, listOf(sim1, sim2), "Rogers"))
        assertEquals("Bell", repo.getCustomName(sim1))
        assertEquals("Rogers", repo.getCustomName(sim2))
    }

    @Test
    fun replacementOldHandleGoneNewHandlePersistsOwnLabel() {
        clearPrefs()
        val repo = SimRepository(context)
        val oldSim = makeSimId(handleId = "old-sim")
        val newSim = makeSimId(handleId = "new-sim")
        repo.setCustomName(oldSim, "Personal")
        assertEquals("Personal", repo.customNameForLoad(oldSim, listOf(oldSim), "Bell"))
        assertEquals("Telus", repo.customNameForLoad(newSim, listOf(newSim), "Telus"))
        assertEquals("Personal", repo.getCustomName(oldSim))
    }

    @Test
    fun refreshRestartNamesStable() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell"))
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Telus"))
        assertEquals("Bell", repo.getCustomName(sim1))
    }
}
