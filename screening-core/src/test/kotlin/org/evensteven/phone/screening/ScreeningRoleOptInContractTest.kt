package org.evensteven.phone.screening

import org.evensteven.phone.screening.RoleGateway
import org.evensteven.phone.screening.ScreeningRoleOptIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract tests for the REAL [ScreeningRoleOptIn] (screening-core) driven
 * through the REAL [RoleGateway] port (feature-api).
 *
 * No telecom-sim and no Android classes: the gateway is faked here because it
 * is the production input port, but every assertion goes through real
 * ScreeningRoleOptIn methods (state/requestIntent/onActivityResult/onResume/
 * isSupported/...).
 *
 * Deliberately named ScreeningRoleOptInContractTest to avoid clashing with the
 * existing ScreeningCoordinatorTest etc.
 */
class ScreeningRoleOptInContractTest {

    /** Test double of the feature-api input port only; no logic of its own. */
    private class ScriptedRoleGateway(
        override var sdkInt: Int = 35,
        available: Set<String> = setOf(
            ScreeningRoleOptIn.ROLE_CALL_SCREENING,
            ScreeningRoleOptIn.ROLE_DIALER,
            ScreeningRoleOptIn.ROLE_SMS,
        ),
        held: Set<String> = emptySet(),
        /** When false, createRequestIntent behaves like a platform that cannot build the intent. */
        var intentFactoryWorks: Boolean = true,
    ) : RoleGateway {
        val availableSet: MutableSet<String> = available.toMutableSet()
        val heldSet: MutableSet<String> = held.toMutableSet()
        val intentRequests: MutableList<String> = mutableListOf()
        val lastProducedIntent = Any()

        override fun isRoleAvailable(role: String) = role in availableSet
        override fun isRoleHeld(role: String) = role in heldSet
        override fun createRequestIntent(role: String): Any? {
            intentRequests += role
            return if (intentFactoryWorks) lastProducedIntent else null
        }
    }

    // ---- SDK below 29: UNSUPPORTED, nothing requestable ----

    @Test
    fun sdkBelowMin_isUnsupported() {
        val o = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 28))
        assertEquals(ScreeningOptInState.UNSUPPORTED, o.state())
    }

    @Test
    fun sdkBelowMin_isNotSupportedFlag() {
        val o = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 28))
        assertFalse(o.isSupported)
    }

    @Test
    fun sdkBelowMin_requestIntentIsNullEvenIfRoleAvailable() {
        val o = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 28))
        assertNull(o.requestIntent())
    }

    @Test
    fun sdkBelowMin_unsupportedWinsOverHeldRole() {
        val g = ScriptedRoleGateway(sdkInt = 28)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.UNSUPPORTED, o.state())
        assertNull("no intent below MIN_SDK even when a role is held", o.requestIntent())
    }

    @Test
    fun sdkBoundary_minSdkIs29() {
        assertEquals(29, ScreeningRoleOptIn.MIN_SDK)
        val atMin = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 29))
        assertTrue("SDK 29 is exactly the supported floor", atMin.isSupported)
        val below = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 28))
        assertFalse(below.isSupported)
    }

    @Test
    fun sdkBoundary_29_supportedDeniable() {
        val o = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 29))
        assertEquals(ScreeningOptInState.DENIED, o.state())
        assertNotNull(o.requestIntent())
    }

    // ---- available + not held: DENIED ----

    @Test
    fun available_notHeld_isDenied() {
        val o = ScreeningRoleOptIn(ScriptedRoleGateway(sdkInt = 35))
        assertEquals(ScreeningOptInState.DENIED, o.state())
    }

    @Test
    fun available_notHeld_requestIntentIsProduced() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        assertNotNull(o.requestIntent())
        assertEquals(
            "the real opt-in asks the gateway for CALL_SCREENING",
            listOf(ScreeningRoleOptIn.ROLE_CALL_SCREENING),
            g.intentRequests,
        )
    }

    @Test
    fun available_notHeld_requestIntentReturnsGatewayIntentUnchanged() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        assertSame(g.lastProducedIntent, o.requestIntent())
    }

    @Test
    fun state_andRechecks_neverCreateAnIntent() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        o.state(); o.onResume(); o.onActivityResult()
        assertEquals(
            "intent is only created on an explicit requestIntent() tap",
            0, g.intentRequests.size,
        )
    }

    // ---- unavailable (Samsung shape) + not held: DENIED_VIA_SETTINGS ----

    @Test
    fun unavailable_notHeld_isDeniedViaSettings() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED_VIA_SETTINGS, o.state())
    }

    @Test
    fun unavailable_notHeld_requestIntentIsNull() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        val o = ScreeningRoleOptIn(g)
        assertNull(o.requestIntent())
        assertEquals(
            "never ask the platform for an intent it reports as unavailable",
            0, g.intentRequests.size,
        )
    }

    @Test
    fun unavailable_notHeld_recheckPathStaysDeniedViaSettings() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED_VIA_SETTINGS, o.onResume())
        assertEquals(ScreeningOptInState.DENIED_VIA_SETTINGS, o.onActivityResult())
    }

    @Test
    fun unsupported_unavailable_isStillUnsupported() {
        val g = ScriptedRoleGateway(sdkInt = 28)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.UNSUPPORTED, o.state())
        assertNull(o.requestIntent())
    }

    // ---- held wins over everything: GRANTED ----

    @Test
    fun held_available_isGranted() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.GRANTED, o.state())
    }

    @Test
    fun heldUnavailable_isStillGranted_samsungShape() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertEquals("held wins over reported unavailability", ScreeningOptInState.GRANTED, o.state())
    }

    @Test
    fun held_requestIntentIsNull_evenWhenAvailable() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertNull("no relaunch when the role is already held", o.requestIntent())
        assertEquals("no intent factory call either", 0, g.intentRequests.size)
    }

    @Test
    fun heldUnavailable_requestIntentIsNull() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertNull(o.requestIntent())
        assertEquals(0, g.intentRequests.size)
    }

    // ---- requestIntent failure and idempotence shape ----

    @Test
    fun gatewayCannotCreateIntent_requestIntentIsNull() {
        val g = ScriptedRoleGateway(sdkInt = 35, intentFactoryWorks = false)
        val o = ScreeningRoleOptIn(g)
        assertNull("a null platform intent propagates as null", o.requestIntent())
        assertEquals(1, g.intentRequests.size)
    }

    @Test
    fun requestIntent_eachCallQueriesGatewayAgain_noCaching() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        assertNotNull(o.requestIntent())
        assertNotNull(o.requestIntent())
        assertEquals(2, g.intentRequests.size)
    }

    // ---- role loss then reacquisition (recheck paths) ----

    @Test
    fun lossThenReacquisition_viaOnResume() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.GRANTED, o.state())

        g.heldSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        assertEquals("role revoked elsewhere -> resumed state is DENIED", ScreeningOptInState.DENIED, o.onResume())

        g.heldSet.add(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        assertEquals("reacquired role is visible on resume", ScreeningOptInState.GRANTED, o.onResume())
    }

    @Test
    fun grantThenReflect_viaOnActivityResult() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED, o.state())
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        assertEquals("granting via the role dialog shows after the activity result",
            ScreeningOptInState.GRANTED, o.onActivityResult())
        assertNull("once granted, no further request intent", o.requestIntent())
    }

    @Test
    fun revokeWhileNowUnavailable_onResumeIsDeniedViaSettings() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.GRANTED, o.state())

        g.heldSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        assertEquals(ScreeningOptInState.DENIED_VIA_SETTINGS, o.onResume())
        assertNull(o.requestIntent())
    }

    @Test
    fun lossThenRequestIntentIsOfferedAgain() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        val o = ScreeningRoleOptIn(g)
        assertNull(o.requestIntent())

        g.heldSet.remove(ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        assertNotNull("after losing the role it is requestable again", o.requestIntent())
        assertEquals(
            listOf(ScreeningRoleOptIn.ROLE_CALL_SCREENING),
            g.intentRequests,
        )
    }

    // ---- other system roles never affect the screening state ----

    @Test
    fun dialerHeld_screeningStaysDenied() {
        val g = ScriptedRoleGateway(sdkInt = 35, held = setOf(ScreeningRoleOptIn.ROLE_DIALER))
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED, o.state())
        assertTrue(o.dialerRoleHeld())
    }

    @Test
    fun smsHeld_screeningStaysDenied() {
        val g = ScriptedRoleGateway(sdkInt = 35, held = setOf(ScreeningRoleOptIn.ROLE_SMS))
        val o = ScreeningRoleOptIn(g)
        assertEquals(ScreeningOptInState.DENIED, o.state())
        assertTrue(o.smsRoleHeld())
    }

    @Test
    fun phoneRoleHeld_mirrorsDialer() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        assertFalse(o.phoneRoleHeld())
        assertFalse(o.dialerRoleHeld())
        g.heldSet += ScreeningRoleOptIn.ROLE_DIALER
        assertTrue(o.phoneRoleHeld())
        assertTrue(o.dialerRoleHeld())
    }

    @Test
    fun changingOtherRoles_neverChangesScreeningState() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        val before = o.state()
        g.heldSet += ScreeningRoleOptIn.ROLE_DIALER
        g.heldSet += ScreeningRoleOptIn.ROLE_SMS
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_DIALER)
        g.availableSet.remove(ScreeningRoleOptIn.ROLE_SMS)
        assertEquals("dialer/sms churn is invisible to screening", before, o.state())
    }

    @Test
    fun screeningStateChange_neverChangesOtherRoleReporting() {
        val g = ScriptedRoleGateway(sdkInt = 35)
        val o = ScreeningRoleOptIn(g)
        val dialerBefore = o.dialerRoleHeld()
        val smsBefore = o.smsRoleHeld()
        g.heldSet += ScreeningRoleOptIn.ROLE_CALL_SCREENING
        assertEquals(ScreeningOptInState.GRANTED, o.state())
        assertEquals(dialerBefore, o.dialerRoleHeld())
        assertEquals(smsBefore, o.smsRoleHeld())
    }

    // ---- constants are the production role names ----

    @Test
    fun roleConstants_matchPlatformNames() {
        assertEquals("android.app.role.CALL_SCREENING", ScreeningRoleOptIn.ROLE_CALL_SCREENING)
        assertEquals("android.app.role.DIALER", ScreeningRoleOptIn.ROLE_DIALER)
        assertEquals("android.app.role.SMS", ScreeningRoleOptIn.ROLE_SMS)
    }
}
