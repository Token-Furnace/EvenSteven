package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1330 item5 held-without-debt guard (sip-net retest LEG1 HELD leg): the
 * repair sender must NOT target a held call that went offline without an
 * app-side end - it owes its hang-up first and must never be repaired or
 * resumed by checkRepair/sendRepairUpdates meanwhile (owesHangup true keys
 * are excluded by the marker filter; this guard covers the held-without-debt
 * key even before the coordinator recorded the deferred-end debt). RED on
 * the pre-fix head where none of the seams exist.
 */
class Linphone1314HeldOfflineOwedFirstTest {

    private val engine = File("src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt").readText()

    @Test
    fun guardStorageExistsOnce() {
        val decl = "private val heldOwedFirstKeys = HashSet<String>()"
        assertTrue("held-without-debt guard storage missing", engine.contains(decl))
    }

    @Test
    fun unreachableNetworkMarksHeldCallsWithoutAppSideEnd() {
        val at = engine.indexOf("override fun onNetworkReachable(core: Core, reachable: Boolean) {")
        assertTrue("onNetworkReachable override missing", at >= 0)
        val window = engine.substring(at, at + 900)
        assertTrue("guard must mark on unreachable", window.contains("if (!reachable) {"))
        assertTrue("guard must call the marker sweep", window.contains("noteHeldCallsOfflineWithoutEnd()"))
        assertTrue(
            "guard comment must name #1330 item5 held-without-debt",
            window.contains("#1330 item5 held-without-debt guard")
        )
    }

    @Test
    fun markerSweepCoversHeldStatesAndSkipsEnded() {
        val at = engine.indexOf("private fun noteHeldCallsOfflineWithoutEnd()")
        assertTrue("marker sweep missing", at >= 0)
        val window = engine.substring(at, at + 1600)
        assertTrue("sweep must skip app-side ended keys", window.contains("key in endedKeys"))
        assertTrue("sweep must cover local hold", window.contains("Call.State.Paused"))
        assertTrue("sweep must cover remote hold", window.contains("Call.State.PausedByRemote"))
        assertTrue(
            "sweep must log the owed-hang-up-first verdict",
            window.contains("Held call offline without app-side end owes hang-up first (#1330 item5)")
        )
    }

    @Test
    fun checkRepairExcludesHeldOwedFirstKeys() {
        assertTrue(
            "checkRepair eligible filter must exclude held-without-debt keys",
            engine.contains(".filter { (key, _) -> key !in heldOwedFirstKeys }")
        )
    }

    @Test
    fun sendRepairUpdatesBeltSkipsHeldOwedFirstKeys() {
        val at = engine.indexOf("private fun sendRepairUpdates(keys: List<String>)")
        assertTrue("sendRepairUpdates missing", at >= 0)
        val window = engine.substring(at, at + 700)
        assertTrue(
            "sendRepairUpdates must belt-skip held-without-debt keys",
            window.contains("if (key in heldOwedFirstKeys) return@forEach")
        )
    }

    @Test
    fun finishCallDischargesTheGuardExactlyOnceWithEndedKeys() {
        val at = engine.indexOf("if (!endedKeys.add(key)) return")
        assertTrue("finishCall endedKeys tombstone missing", at >= 0)
        val window = engine.substring(at, at + 300)
        assertTrue(
            "guard must discharge when the call ended app-side",
            window.contains("heldOwedFirstKeys.remove(key)")
        )
    }
}
