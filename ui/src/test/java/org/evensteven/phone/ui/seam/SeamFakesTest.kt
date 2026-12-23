package org.evensteven.phone.ui.seam

import android.content.Context
import android.content.Intent
import org.evensteven.phone.model.CallTransportType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #20 service-seam exercises at the :ui boundary, driven ONLY through
 * hand-written fakes (no mocking library): every interface member runs both
 * branches, including the failure branches (start false, canUse false,
 * moonshine stub false / full true, unparseable notification intents).
 */
class SeamFakesTest {

    // ---------- fakes ----------

    private class FakeForegroundServiceStarter(var succeeds: Boolean = true) : ForegroundServiceStarter {
        var started = 0
        override fun startSipForegroundService(context: Context): Boolean {
            started += 1
            return succeeds
        }
    }

    private class FakeCanUseFullScreenIntent(var allowed: Boolean = true) : CanUseFullScreenIntent {
        var asked = 0
        override fun canUse(context: Context): Boolean {
            asked += 1
            return allowed
        }
    }

    private class FakeMoonshineBundledFlag(var bundled: Boolean) : MoonshineBundledFlag {
        var asked = 0
        override fun moonshineEngineBundled(): Boolean {
            asked += 1
            return bundled
        }
    }

    private class FakeCallActionKeys(
        override val actionAnswer: String,
        override val actionAnswerWithVideo: String
    ) : CallActionKeys

    private class FakeNotificationTargetSeam(
        private val target: NotificationTarget?,
        private val asked: MutableList<Int> = mutableListOf()
    ) : NotificationTargetSeam {
        override fun notificationTarget(intent: android.content.Intent): NotificationTarget? {
            asked.add(1)
            return target
        }
    }

    // ---------- ForegroundServiceStarter ----------

    @Test
    fun foregroundServiceStarter_trueBranchDispatchesAndReportsSuccess() {
        val fake = FakeForegroundServiceStarter(succeeds = true)
        assertTrue(fake.startSipForegroundService(stubContext()))
        assertEquals(1, fake.started)
        assertTrue(fake.startSipForegroundService(stubContext()))
        assertEquals(2, fake.started)
    }

    @Test
    fun foregroundServiceStarter_falseBranchReportsFailure() {
        val fake = FakeForegroundServiceStarter(succeeds = false)
        assertFalse(fake.startSipForegroundService(stubContext()))
        assertEquals(1, fake.started)
    }

    // ---------- CanUseFullScreenIntent ----------

    @Test
    fun canUseFullScreenIntent_trueBranch() {
        val fake = FakeCanUseFullScreenIntent(allowed = true)
        assertTrue(fake.canUse(stubContext()))
        assertEquals(1, fake.asked)
    }

    @Test
    fun canUseFullScreenIntent_falseBranch() {
        val fake = FakeCanUseFullScreenIntent(allowed = false)
        assertFalse(fake.canUse(stubContext()))
        assertEquals(1, fake.asked)
    }

    // ---------- MoonshineBundledFlag ----------

    @Test
    fun moonshineBundledFlag_stubFlavorBranchIsFalse() {
        val fake = FakeMoonshineBundledFlag(bundled = false)
        assertFalse(fake.moonshineEngineBundled())
        assertEquals(1, fake.asked)
    }

    @Test
    fun moonshineBundledFlag_fullFlavorBranchIsTrue() {
        val fake = FakeMoonshineBundledFlag(bundled = true)
        assertTrue(fake.moonshineEngineBundled())
        assertEquals(1, fake.asked)
    }

    // ---------- CallActionKeys ----------

    @Test
    fun callActionKeysMembersCarryTheirKeys() {
        val fake = FakeCallActionKeys(actionAnswer = "answer", actionAnswerWithVideo = "answer_video")
        assertEquals("answer", fake.actionAnswer)
        assertEquals("answer_video", fake.actionAnswerWithVideo)
    }


    // Android framework types cannot be constructed on the host JVM without
    // a mocking library; allocate hollow instances reflectively (fakes never
    // dereference them), mirroring part C's SeamRemoteFakes doubles.
    // Reflection-only: sun.misc.Unsafe is not compile-visible against the
    // Android stub jar.
    private fun stubContext(): Context = stubInstance(android.content.ContextWrapper::class.java)
    private fun stubIntent(): Intent = stubInstance(Intent::class.java)
    private fun <T> stubInstance(type: Class<T>): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val theUnsafe = unsafeClass.getDeclaredField("theUnsafe")
        theUnsafe.isAccessible = true
        val unsafe = theUnsafe.get(null)
        val allocate = unsafeClass.getMethod("allocateInstance", Class::class.java)
        @Suppress("UNCHECKED_CAST")
        return allocate.invoke(unsafe, type) as T
    }

    // ---------- NotificationTargetSeam ----------

    @Test
    fun notificationTargetSeam_nullBranchAndTargetBranch() {
        val asked = mutableListOf<Int>()
        val missing = FakeNotificationTargetSeam(target = null, asked = asked)
        assertNull(missing.notificationTarget(stubIntent()))
        assertEquals(1, asked.size)

        val target = NotificationTarget("call-1", CallTransportType.SIP)
        val hit = FakeNotificationTargetSeam(target = target, asked = asked)
        assertEquals(target, hit.notificationTarget(stubIntent()))
        assertEquals(2, asked.size)
    }

    // ---------- moved pure matcher ----------

    @Test
    fun notificationTarget_pureMatcherFailureBranches() {
        assertNull(notificationTarget(null, "CELLULAR", "evensteven:cellular/cell-a"))
        assertNull(notificationTarget("", "CELLULAR", "evensteven:cellular/cell-a"))
        assertNull(notificationTarget(" ", "CELLULAR", "evensteven:cellular/cell-a"))
        assertNull(notificationTarget("cell-a", null, "evensteven:cellular/cell-a"))
        assertNull(notificationTarget("cell-a", "unknown", "evensteven:cellular/cell-a"))
        assertNull(notificationTarget("cell-a", "CELLULAR", null))
        assertNull(notificationTarget("cell-a", "CELLULAR", "evensteven:cellular/other"))
        assertNull(notificationTarget("cell-a", "SIP", "evensteven:sip/other"))
        assertNull(notificationTarget("sip-a", "SIP", "evensteven:cellular/sip-a"))
    }

    @Test
    fun notificationTarget_pureMatcherSuccessBranches() {
        val cellular = notificationTarget("cell-a", "CELLULAR", "evensteven:cellular/cell-a")
        assertEquals("cell-a", cellular?.id)
        assertEquals(CallTransportType.CELLULAR, cellular?.transport)
        val sip = notificationTarget("sip-a", "SIP", "evensteven:sip/sip-a")
        assertEquals("sip-a", sip?.id)
        assertEquals(CallTransportType.SIP, sip?.transport)
    }

    @Test
    fun shouldShowFsiExplainer_matrix() {
        assertFalse(shouldShowFsiExplainer(sdkInt = 33, canUseFsi = false, dismissed = false))
        assertTrue(shouldShowFsiExplainer(sdkInt = 34, canUseFsi = false, dismissed = false))
        assertTrue(shouldShowFsiExplainer(sdkInt = 36, canUseFsi = false, dismissed = false))
        assertFalse(shouldShowFsiExplainer(sdkInt = 34, canUseFsi = true, dismissed = false))
        assertFalse(shouldShowFsiExplainer(sdkInt = 34, canUseFsi = false, dismissed = true))
    }
}
