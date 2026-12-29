package org.evensteven.phone.voicemail

import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.evensteven.phone.telecom.DefaultDialerHelper
import org.evensteven.voicemail.testkit.KnownBugRule
import org.evensteven.voicemail.testkit.ScriptedMailbox.Reply
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * The service and receiver switching on and off. The tests that need EvenSteven as the phone app or
 * a TELUS SIM are skipped without them (a simulated one is enough: see the script's README line in
 * the pull request).
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class VoicemailLifecycleTest {
    private val rig = VoicemailRig()
    @get:Rule val rules: TestRule = RuleChain.outerRule(KnownBugRule()).around(rig)

    private val dialer get() = DefaultDialerHelper.isDefaultDialer(rig.context)

    private fun becomeDialer(): Boolean {
        rig.shell("cmd role add-role-holder android.app.role.DIALER ${rig.context.packageName}")
        repeat(50) { if (!dialer) Thread.sleep(100) }
        return dialer
    }

    private fun parts() = listOf(CarrierVoicemailService::class.java, CarrierDataTextReceiver::class.java)

    @Test
    fun a1TurningOnWithoutBeingThePhoneAppSendsNothingAndEnablesNothing() {
        assumeTrue("already the phone app", !dialer)
        rig.voicemail.turnOn(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        assertEquals(VoicemailPhase.OFF, rig.state.phase)
        assertEquals(VoicemailProblem.NOT_DEFAULT_DIALER, rig.state.problem)
        parts().forEach { assertFalse(it.simpleName, rig.enabled(it)) }
    }

    @Test
    fun withoutASupportedSimNothingIsEnabled() {
        assumeTrue(becomeDialer())
        assumeTrue("a TELUS SIM is present", rig.voicemail.supportedSim() == null)
        rig.voicemail.turnOn(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        assertNull(rig.state.problem)
        assertEquals(VoicemailPhase.OFF, rig.state.phase)
        parts().forEach { assertFalse(it.simpleName, rig.enabled(it)) }
    }

    @Test
    fun turningOnEnablesBothWaysInAndWaits() {
        assumeTrue(becomeDialer())
        // The SIM that is really in this device; its texts are still only counted.
        rig.line.simList = AndroidVoicemailLine(rig.context).sims().take(1)
        val sim = rig.voicemail.supportedSim()
        assumeTrue("needs a TELUS SIM", sim != null)
        val before = System.currentTimeMillis()
        rig.voicemail.turnOn(sim!!.first)
        assertEquals(VoicemailPhase.WAITING_FOR_CARRIER, rig.state.phase)
        assertEquals(sim!!.first, rig.state.subscriptionId)
        assertEquals(listOf(SentText(sim.first, sim.second.activationNumber, sim.second.activationText)), rig.line.sent.toList())
        assertTrue(rig.state.requestedAtMs >= before)
        parts().forEach { assertTrue(it.simpleName, rig.enabled(it)) }
        val telephony = rig.context.getSystemService(TelephonyManager::class.java).createForSubscriptionId(sim.first)
        assertTrue(rig.context.getSystemService(TelephonyManager::class.java).simState == TelephonyManager.SIM_STATE_READY)
        assertTrue(telephony.simCarrierId == 1404)
    }

    /** What the app does at every start (see EvenStevenApp.onCreate). It must never send a text. */
    private fun startUp() = rig.voicemail.reconcileComponents()

    @Test
    fun offStaysOffAtStartUpAndClearsAStrayEnable() {
        rig.enable(true)
        startUp()
        parts().forEach { assertFalse(it.simpleName, rig.enabled(it)) }
    }

    /**
     * A build without the service, then this one again (PR, main, PR): Android forgets that the
     * components were enabled while the user's choice is still saved.
     */
    @Test
    fun aSavedOptInIsRepairedAfterAComponentWasForgotten() {
        assumeTrue(becomeDialer())
        rig.ready()
        rig.enable(false)
        startUp()
        parts().forEach { assertTrue(it.simpleName, rig.enabled(it)) }
        assertEquals(VoicemailPhase.READY, rig.state.phase)
        assertEquals(0, rig.server.connections.get())
    }

    @Test
    fun anUnansweredRequestIsRepairedWithoutSendingAgain() {
        assumeTrue(becomeDialer())
        rig.waiting()
        rig.voicemail.store.update { it.copy(requestedAtMs = 5) }
        rig.enable(false)
        startUp()
        parts().forEach { assertTrue(it.simpleName, rig.enabled(it)) }
        assertEquals(VoicemailPhase.WAITING_FOR_CARRIER, rig.state.phase)
        assertEquals("a new send would move the time", 5, rig.state.requestedAtMs)
    }

    @Test
    fun a0WithoutThePhoneAppRoleItIsDisabledButTheChoiceIsKept() {
        // Taking the role away from inside a test would kill the app, so this runs first, before
        // another test takes the role, and is skipped on a device where the app already holds it.
        assumeTrue("already the phone app", !dialer)
        rig.ready()
        rig.enable(true)
        startUp()
        parts().forEach { assertFalse(it.simpleName, rig.enabled(it)) }
        assertEquals(VoicemailPhase.READY, rig.state.phase)
        assertEquals(rig.login(), rig.voicemail.store.readLogin())
    }

    /** Turn off during a slow sync, then a restart before it ends: the repair must not undo it. */
    @Test
    fun turningOffDuringASyncIsNotUndoneByTheRepair() {
        assumeTrue(becomeDialer())
        rig.ready()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        rig.server.script = {
            if (it.startsWith("SELECT")) {
                holding.countDown()
                release.await(60, TimeUnit.SECONDS)
                Reply(listOf("{tag} NO later"))
            } else {
                null
            }
        }
        try {
            rig.voicemail.refresh()
            assertTrue(holding.await(30, TimeUnit.SECONDS))
            rig.voicemail.turnOff()
            startUp()
            parts().forEach { assertFalse(it.simpleName, rig.enabled(it)) }
        } finally {
            release.countDown()
            rig.drain()
        }
    }
}
