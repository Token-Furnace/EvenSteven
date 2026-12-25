package org.evensteven.phone.sip

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1314 fix-shape contract (forced test): with a call running, syncAccounts
 * must never remove the account - the change is postponed until the call has
 * ended (healthy line) or applied in place (really broken line). RED on clean
 * main: every guard seam below is absent there.
 */
class Linphone1314SyncAccountsGuardContractTest {

    private fun readRepoFile(relativePath: String): String = listOf(
        File(relativePath),
        File("app/$relativePath"),
    ).first { it.exists() }.readText()

    @Test
    fun syncAccountsPostponesRemoveReaddWhileCallRunning() {
        val src = readRepoFile("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        assertTrue(
            "fix-shape guard must divert the Admitted remove/re-add branch",
            src.contains("postponeAccountChange(acc.id, list)"),
        )
        assertTrue(
            "really broken line under a live call must update in place",
            src.contains("applyAccountInPlace("),
        )
        assertTrue(
            "fix-shape RFC comment must be in syncAccounts",
            src.contains("#1314 fix shape"),
        )
        assertTrue(
            "RFC 3261 14.2 quote must be in the guard",
            src.contains("MUST return a 500") && src.contains("Retry-After") &&
                src.contains("randomly chosen value of between 0 and 10 seconds"),
        )
        assertTrue(
            "RFC 3261 section 15 BYE quote must be in the guard",
            src.contains("MUST NOT send a BYE on a confirmed"),
        )
    }

    @Test
    fun orphanedLineRemovalIsPostponedWhileCallRunning() {
        val src = readRepoFile("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        assertTrue(
            "dropped-from-wanted lines with live calls must be postponed",
            src.contains("postponedRemoval.add(it)"),
        )
    }

    @Test
    fun onNetworkAvailableRecoveryFilterSeam() {
        val src = readRepoFile("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        assertTrue(
            "recovery-filter seam must exclude still-trying lines while update open",
            src.contains("networkRecoveryOwed(st, updateOpen)"),
        )
        assertTrue(
            "still-trying states must be excluded only while update open",
            src.contains("REG_STILL_TRYING_STATES"),
        )
    }

    @Test
    fun onNetworkRecoveredDedupeSeam() {
        val src = readRepoFile("src/main/java/org/evensteven/phone/EvenStevenApp.kt")
        assertTrue(
            "onNetworkRecovered dedupe gate must exist",
            src.contains("lastNetworkRecoveredRefreshAtMs"),
        )
        assertTrue(
            "coalesce window must be defined",
            src.contains("NETWORK_RECOVERY_COALESCE_MS"),
        )
    }

    @Test
    fun postponedChangesApplyWhenCallEnded() {
        val src = readRepoFile("../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt")
        assertTrue(
            "applyPostponed must run at call end",
            src.contains("applyPostponed()"),
        )
        assertTrue(
            "call-to-account pinning must exist",
            src.contains("callAccountIds"),
        )
    }
}
