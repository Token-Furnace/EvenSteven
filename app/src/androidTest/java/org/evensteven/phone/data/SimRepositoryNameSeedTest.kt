package org.evensteven.phone.data

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.model.CallLineId
import org.evensteven.phone.model.SimLineDescriptor
import org.evensteven.phone.ui.settings.simSubtitle
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
 *   - Replacement (new handle ID in same slot) -> inherits the slot's label
 *     (first-setup carrier seed persisted by slot, or user edit) so same-slot
 *     display continuity holds: Bell seeded slot 1 replaced by Rogers still
 *     shows Bell with secondary "Rogers • SIM 1"; deliberate clears inherit
 *     nothing ("SIM N")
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
    fun replacementOldHandleClearedNewHandleGetsSIMN() {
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

    // ------------------------------------------------------------------
    // ES120-1440 persistence + restart: slot-seed persistence, replacements,
    // clears, blank fallback, manual labels across replacement AND restart.
    // User rationale (lead residual seq5882, supersedes DISAGREE-era "seeded
    // carrier names never inherited" for same-slot display): Bell seeded on
    // slot 1 then swap to Rogers must still show Bell, Settings secondary
    // "Rogers • SIM 1"; deliberate clears, blank fallback and edits survive
    // replacements and restart.
    // ------------------------------------------------------------------

    @Test
    fun firstSetupSeedPersistedBySlot() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        assertEquals("Bell", repo.getCustomName(sim1))
        // E1: the slot's first label persisted BY SLOT too (slot-seed persistence)
        assertEquals(
            "Bell",
            context.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
                .getString("sim_slot_name_0", "")
        )
    }

    @Test
    fun bellSeededSlotReplacedByRogersStillShowsBell() {
        clearPrefs()
        val repo = SimRepository(context)
        val oldSim = makeSimId(handleId = "old-sim")
        assertEquals("Bell", repo.customNameForLoad(oldSim, listOf(oldSim), "Bell", slotIndex = 0))
        // Replacement: new handleId, same slotIndex 0, carrier Rogers
        val newSim = makeSimId(handleId = "new-sim")
        assertEquals("Bell", repo.customNameForLoad(newSim, listOf(newSim), "Rogers", slotIndex = 0))
        assertEquals("Bell", repo.getCustomName(newSim))
        // Title stays Bell (effectiveLabel = customName when set)
        assertEquals(
            "Bell",
            SimLineDescriptor(id = newSim, slotIndex = 0, systemLabel = "Rogers", customName = "Bell").effectiveLabel
        )
        // Restart keeps the inherited slot label; carrier change does not rename
        val repo2 = SimRepository(context)
        assertEquals("Bell", repo2.customNameForLoad(newSim, listOf(newSim), "Telus", slotIndex = 0))
    }

    @Test
    fun thirdReplacementSameSlotStillSlotSeed() {
        clearPrefs()
        val repo = SimRepository(context)
        val simA = makeSimId(handleId = "sim-a")
        assertEquals("Bell", repo.customNameForLoad(simA, listOf(simA), "Bell", slotIndex = 0))
        val simB = makeSimId(handleId = "sim-b")
        assertEquals("Bell", repo.customNameForLoad(simB, listOf(simB), "Rogers", slotIndex = 0))
        val simC = makeSimId(handleId = "sim-c")
        assertEquals("Bell", repo.customNameForLoad(simC, listOf(simC), "Telus", slotIndex = 0))
        assertEquals("Bell", repo.getCustomName(simC))
    }

    @Test
    fun restartKeepsStoredNamesAcrossInstances() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        repo.setCustomName(sim1, "Work", slotIndex = 0)
        val simClear = makeSimId(handleId = "sim-clear")
        assertEquals("Bell", repo.customNameForLoad(simClear, listOf(simClear), "Bell", slotIndex = 1))
        repo.setCustomName(simClear, "", slotIndex = 1)
        val simSeed = makeSimId(handleId = "sim-seed")
        assertEquals("Bell", repo.customNameForLoad(simSeed, listOf(simSeed), "Bell", slotIndex = 2))
        // app restart: new SimRepository instance, same prefs
        val repo2 = SimRepository(context)
        assertEquals("Work", repo2.customNameForLoad(sim1, listOf(sim1), "Telus", slotIndex = 0))
        assertEquals("Work", repo2.getCustomName(sim1))
        assertEquals("", repo2.customNameForLoad(simClear, listOf(simClear), "Telus", slotIndex = 1))
        assertEquals("", repo2.getCustomName(simClear))
        assertEquals("Bell", repo2.customNameForLoad(simSeed, listOf(simSeed), "Telus", slotIndex = 2))
        assertEquals("Bell", repo2.getCustomName(simSeed))
    }

    @Test
    fun manualEditSurvivesReplacementAndRestart() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        repo.setCustomName(sim1, "Work", slotIndex = 0)
        val newSim = makeSimId(handleId = "new-sim")
        assertEquals("Work", repo.customNameForLoad(newSim, listOf(newSim), "Rogers", slotIndex = 0))
        assertEquals("Work", repo.getCustomName(newSim))
        // old SIM's stored label persists across the replacement
        assertEquals("Work", repo.getCustomName(sim1))
        // across restart still "Work" (not Bell slot seed, not carrier)
        val repo2 = SimRepository(context)
        assertEquals("Work", repo2.customNameForLoad(newSim, listOf(newSim), "Telus", slotIndex = 0))
        // SIM moved to another slot keeps its manual name (identity-keyed)
        assertEquals("Work", repo2.customNameForLoad(sim1, listOf(sim1), "Telus", slotIndex = 1))
    }

    @Test
    fun deliberateClearPreservedAcrossReplacementRestart() {
        clearPrefs()
        val prefs = context.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("Bell", repo.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        repo.setCustomName(sim1, "", slotIndex = 0)
        assertEquals("", repo.getCustomName(sim1))
        // slotClearedKey written on clear (E11)
        assertTrue(prefs.getBoolean("sim_slot_cleared_0", false))
        // replacement in same slot after clear reads "" - no Bell slot-seed
        // resurrection, no carrier reseed Rogers even if available later
        val newSim = makeSimId(handleId = "new-sim")
        assertEquals("", repo.customNameForLoad(newSim, listOf(newSim), "Rogers", slotIndex = 0))
        assertEquals("", repo.getCustomName(newSim))
        // across restart still blank/SIM N
        val repo2 = SimRepository(context)
        assertEquals("", repo2.customNameForLoad(newSim, listOf(newSim), "Telus", slotIndex = 0))
        // cleared SIM itself: re-read blank even when carrier label available
        assertEquals("", repo2.customNameForLoad(sim1, listOf(sim1), "Bell", slotIndex = 0))
        assertEquals("", repo2.getCustomName(sim1))
        // numbered fallback title
        assertEquals(
            "SIM 1",
            SimLineDescriptor(id = sim1, slotIndex = 0, systemLabel = "", customName = "").effectiveLabel
        )
        // E6 display gap (blank->Bell regression repair; scope "clearing to blank
        // -> numbered fallback"): cleared SIM titles numbered fallback SIM N even
        // when the carrier label is available - carrier non-blank Bell, cleared
        // true -> effectiveLabel "SIM 1", never the carrier "Bell"
        assertEquals(
            "SIM 1",
            SimLineDescriptor(
                id = sim1, slotIndex = 0, systemLabel = "Bell", customName = "", carrierFallbackSuppressed = true
            ).effectiveLabel
        )
        // live Settings secondary exactly carrier bullet SIM 1: simSubtitle omits
        // systemLabel only when equal, so the carrier shows under SIM N
        assertEquals(
            "Bell • SIM 1",
            simSubtitle(effectiveLabel = "SIM 1", systemLabel = "Bell", phoneNumber = "", slotIndex = 0)
        )
        // replacement in the cleared slot: carrier non-blank Rogers, cleared true
        // -> effectiveLabel "SIM 1", never the new carrier even when available
        assertEquals(
            "SIM 1",
            SimLineDescriptor(
                id = newSim, slotIndex = 0, systemLabel = "Rogers", customName = "", carrierFallbackSuppressed = true
            ).effectiveLabel
        )
        assertEquals(
            "Rogers • SIM 1",
            simSubtitle(effectiveLabel = "SIM 1", systemLabel = "Rogers", phoneNumber = "", slotIndex = 0)
        )
        // never-named SIM with carrier keeps the carrier title (cleared false)
        assertEquals(
            "My SIM",
            SimLineDescriptor(
                id = sim1, slotIndex = 0, systemLabel = "My SIM", customName = "", carrierFallbackSuppressed = false
            ).effectiveLabel
        )
        // rename un-sets slotClearedKey so a later slot occupant can be renamed
        repo.setCustomName(newSim, "Office", slotIndex = 0)
        assertFalse(prefs.contains("sim_slot_cleared_0"))
    }

    @Test
    fun blankCarrierFirstSetupSlotUnseededReplacementStaysSimN() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1), "", slotIndex = 0))
        assertEquals("", repo.getCustomName(sim1))
        assertEquals(
            "SIM 1",
            SimLineDescriptor(id = sim1, slotIndex = 0, systemLabel = "", customName = "").effectiveLabel
        )
        // replacement in that slot stays SIM N even when carrier later available
        val newSim = makeSimId(handleId = "new-sim")
        assertEquals("", repo.customNameForLoad(newSim, listOf(newSim), "Rogers", slotIndex = 0))
        assertEquals("", repo.getCustomName(newSim))
        val repo2 = SimRepository(context)
        assertEquals("", repo2.customNameForLoad(newSim, listOf(newSim), "Telus", slotIndex = 0))
        // E7 display gap: replacement in the unseeded slot titles SIM N never the
        // new carrier even when available later (wired cleared/seed-checked true):
        // carrier non-blank Rogers, cleared true -> effectiveLabel "SIM 1"
        assertEquals(
            "SIM 1",
            SimLineDescriptor(
                id = newSim, slotIndex = 0, systemLabel = "Rogers", customName = "", carrierFallbackSuppressed = true
            ).effectiveLabel
        )
        // subtitle secondary exactly carrier bullet SIM 1
        assertEquals(
            "Rogers • SIM 1",
            simSubtitle(effectiveLabel = "SIM 1", systemLabel = "Rogers", phoneNumber = "", slotIndex = 0)
        )
        // first SIM in the unseeded slot stays SIM N when its carrier later shows
        // Bell (seed-checked blank carrier): cleared true -> effectiveLabel "SIM 1"
        assertEquals(
            "SIM 1",
            SimLineDescriptor(
                id = sim1, slotIndex = 0, systemLabel = "Bell", customName = "", carrierFallbackSuppressed = true
            ).effectiveLabel
        )
    }

    @Test
    fun unknownSimsDistinctSlotNumberTitles() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        val sim2 = makeSimId(handleId = "sim-2")
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1, sim2), "", slotIndex = 0))
        assertEquals("", repo.customNameForLoad(sim2, listOf(sim1, sim2), "", slotIndex = 1))
        assertEquals(
            "SIM 1",
            SimLineDescriptor(id = sim1, slotIndex = 0, systemLabel = "", customName = "").effectiveLabel
        )
        assertEquals(
            "SIM 2",
            SimLineDescriptor(id = sim2, slotIndex = 1, systemLabel = "", customName = "").effectiveLabel
        )
    }

    @Test
    fun carrierBecomingAvailableLaterNeverRenamesSeedCheckedSim() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1), "", slotIndex = 0))
        assertEquals("", repo.getCustomName(sim1))
        // carrier becomes available later: never auto-renames the seed-checked SIM
        assertEquals("", repo.customNameForLoad(sim1, listOf(sim1), "Rogers", slotIndex = 0))
        assertEquals("", repo.getCustomName(sim1))
        val repo2 = SimRepository(context)
        assertEquals("", repo2.customNameForLoad(sim1, listOf(sim1), "Telus", slotIndex = 0))
    }

    @Test
    fun legacyUniqueAdoptionStillWorks() {
        clearPrefs()
        val prefs = context.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("sim_name_sim:org.evensteven.phone.TelecomConnectionService|sim-legacy", "Old")
            .apply()
        val repo = SimRepository(context)
        val sim = makeSimId(handleId = "sim-legacy")
        assertEquals("Old", repo.customNameForLoad(sim, listOf(sim), "Bell", slotIndex = 0))
        assertEquals("Old", repo.getCustomName(sim))
        // rewritten under the v2 key, legacy key removed
        assertNull(prefs.getString("sim_name_sim:org.evensteven.phone.TelecomConnectionService|sim-legacy", null))
        assertNotNull(prefs.getString("sim_name_" + sim.storageKey, null))
    }

    @Test
    fun legacyAmbiguousYieldsNoNameStoredFormIntact() {
        clearPrefs()
        val prefs = context.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("sim_name_sim:org.evensteven.phone.TelecomConnectionService|sim-x", "Old")
            .apply()
        val repo = SimRepository(context)
        val simA = makeSimId(packageName = "org.evensteven.phone.a", handleId = "sim-x")
        val simB = makeSimId(packageName = "org.evensteven.phone.b", handleId = "sim-x")
        assertEquals("", repo.customNameForLoad(simA, listOf(simA, simB), "Bell", slotIndex = 0))
        assertEquals("", repo.getCustomName(simA))
        // ambiguous legacy left stored intact
        assertEquals("Old", prefs.getString("sim_name_sim:org.evensteven.phone.TelecomConnectionService|sim-x", ""))
    }

    @Test
    fun legacyMissingCandidateLeavesStoredFormIntact() {
        clearPrefs()
        val prefs = context.getSharedPreferences("evensteven_sim_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("sim_name_sim:org.evensteven.phone.TelecomConnectionService|sim-gone", "Old")
            .apply()
        val repo = SimRepository(context)
        val sim = makeSimId(handleId = "sim-other")
        repo.customNameForLoad(sim, listOf(sim), "", slotIndex = 0)
        // the unrelated legacy entry is untouched
        assertEquals("Old", prefs.getString("sim_name_sim:org.evensteven.phone.TelecomConnectionService|sim-gone", ""))
    }

    @Test
    fun backupExportRestoreRoundtripUntouched() {
        clearPrefs()
        val repo = SimRepository(context)
        val sim1 = makeSimId(handleId = "sim-1")
        repo.setCustomName(sim1, "Work", slotIndex = 0)
        val exported = repo.exportCustomNames()
        val keys = mutableListOf<String>()
        val keyIterator = exported.keys()
        while (keyIterator.hasNext()) keys.add(keyIterator.next())
        assertTrue(keys.any { it.startsWith("sim_name_") })
        assertEquals("Work", exported.getString("sim_name_" + sim1.storageKey))
        assertTrue(repo.canRestoreCustomNames(exported))
        val undo = repo.checkpoint()
        val restored = JSONObject()
        restored.put("sim_name_" + sim1.storageKey, "Restored")
        assertTrue(repo.restoreCustomNames(restored))
        assertEquals("Restored", repo.getCustomName(sim1))
        undo()
        assertEquals("Work", repo.getCustomName(sim1))
    }
}
