package org.evensteven.phone.ui

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #1573: after "Set default for texts" the Messages list must load as
 * soon as the texting role is granted — without leaving the screen, without a
 * restart — and an incoming text after the grant must appear in the list too.
 *
 * JVM source pins (precedent: SmsRoleGateAccessTest, BlankCallerRecentsWiringTest):
 * the reload is wiring in MainActivity.kt and ProofObservingState.kt, so the
 * keys and the receiver export are pinned by exact source-presence assertions.
 */
class SetDefaultRoleReloadWiringTest {

    private val mainSource: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    private val stateSource: String = listOf(
        File("src/main/java/org/evensteven/phone/sms/ProofObservingState.kt"),
        File("app/src/main/java/org/evensteven/phone/sms/ProofObservingState.kt")
    ).first { it.exists() }.readText()

    @Test
    fun messagesLoadKeysWatchTheTextingRole() {
        assertTrue(
            "the carrier-history load must re-run when the texting role changes",
            mainSource.contains("LaunchedEffect(selectedTab, carrierVersion, textsAgreed, smsRoleAction)")
        )
    }

    @Test
    fun observingReArmsWhenTheRoleArrives() {
        assertTrue(
            "the provider observer must re-arm when EvenSteven becomes the texting app",
            mainSource.contains("DisposableEffect(textsAgreed, smsRoleAction)")
        )
    }

    @Test
    fun roleStateIsDeclaredBeforeTheLoadKeys() {
        val load = mainSource.indexOf("LaunchedEffect(selectedTab, carrierVersion, textsAgreed, smsRoleAction)")
        val declared = mainSource.indexOf("var smsRoleAction by remember")
        assertTrue("smsRoleAction must be declared before the Messages load effect", declared >= 0 && declared < load)
    }

    @Test
    fun launcherReturnStillReReadsTheRole() {
        val launcher = mainSource.indexOf("val smsRoleLauncher")
        val reRead = mainSource.indexOf("smsRoleAction = SmsRoleSupportHolder.actionFor(context)", launcher)
        assertTrue("the role-request return path must re-read the role", reRead > launcher)
    }

    @Test
    fun regainWatcherIsExportedSoItCanSeeTheBroadcast() {
        val arm = stateSource.indexOf("fun armRegainWatcher")
        val exported = stateSource.indexOf("ContextCompat.RECEIVER_EXPORTED", arm)
        assertTrue("the regain watcher must be registered exported to receive the system broadcast", exported > arm)
        assertTrue("the old not-exported flag must be gone", !stateSource.contains("ContextCompat.RECEIVER_NOT_EXPORTED"))
    }

    @Test
    fun regainWatcherReloadsOnGainAndLoss() {
        val arm = stateSource.indexOf("fun armRegainWatcher")
        val section = stateSource.substring(arm)
        assertTrue("an early return on role loss would skip the reload", !section.contains("if (!heldNow) return"))
        val onChangeCalls = section.split("onChange()").size - 1
        assertTrue("the watcher must reload on the role change either way", onChangeCalls >= 1)
        val registers = section.contains("register()")
        assertTrue("the watcher must register the observers when the role returns", registers)
    }
}
