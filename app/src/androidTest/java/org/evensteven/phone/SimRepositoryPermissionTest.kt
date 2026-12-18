package org.evensteven.phone

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SimStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * READ_PHONE_STATE revocation against a real [SimRepository] (issue #28
 * residual scaffolding; silent: no calls, no activities).
 *
 * Deliberately repository-level and in-process: it never launches
 * MainActivity, because a cold launch re-requests every missing startup
 * permission — READ_PHONE_STATE included — via
 * `MainPermissionDecisions.startupPermissions` (ui/MainPermissionDecisions.kt)
 * launched from `LaunchedEffect(Unit)` in ui/MainActivity.kt, with no
 * rationale / never-ask check anywhere in app code. On the S25 that path
 * (system dialog and/or default-dialer role re-grant) silently undoes a
 * `pm revoke` after relaunch, so a revoke->relaunch->assert test would be
 * testing the re-grant, not RESTRICTED. Here the permission is revoked via
 * UiAutomation while this test process stays alive, then the same
 * repository instance is refreshed in-process.
 *
 * Prerequisites / caveats for the device run: a SIM may or may not be
 * present (READY and EMPTY are both valid non-RESTRICTED baselines).
 * `pm revoke` of a granted permission may kill/restart the target process
 * on some OEM builds, which would abort instrumentation mid-test; the
 * initial pm grant below normalises state on any rerun, and the finally
 * block always attempts to restore the grant.
 */
@RunWith(AndroidJUnit4::class)
class SimRepositoryPermissionTest {

    private fun setReadPhoneState(granted: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val verb = if (granted) "grant" else "revoke"
        automation
            .executeShellCommand("pm $verb ${context.packageName} android.permission.READ_PHONE_STATE")
            .close()
    }

    /**
     * S25 (Android 17) device finding, 2026-12-18: while this app holds the
     * DIALER role, `pm revoke READ_PHONE_STATE` does not stick in-process —
     * dumpsys shows granted=false immediately after revoke, but the running
     * app reads READY and a cold launch flips it back to granted=true
     * (role grant and/or the startup-permission re-request in MainActivity).
     * Denial is therefore only observable with the role dropped, which this
     * test does explicitly and restores in `finally`.
     */
    private fun setDialerRoleHeld(held: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val verb = if (held) "add-role-holder" else "remove-role-holder"
        automation
            .executeShellCommand(
                "cmd role $verb --user 0 android.app.role.DIALER ${context.packageName}"
            )
            .close()
    }

    @Test
    fun revokingReadPhoneStateRestrictsInventoryAndRegrantRecovers() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        setReadPhoneState(granted = true)
        val repository = SimRepository(context.applicationContext)
        val before = repository.refreshSims()
        assertTrue(
            "precondition: READ_PHONE_STATE granted, so baseline must not be RESTRICTED (was ${before.status})",
            before.status != SimStatus.RESTRICTED
        )

        try {
            setDialerRoleHeld(held = false)
            setReadPhoneState(granted = false)
            val revoked = repository.refreshSims()
            assertEquals(SimStatus.RESTRICTED, revoked.status)
            assertTrue("revoked inventory must expose no lines", revoked.lines.isEmpty())
            assertEquals(SimStatus.RESTRICTED, repository.inventory.value.status)
            assertTrue(repository.inventory.value.lines.isEmpty())
        } finally {
            setReadPhoneState(granted = true)
            setDialerRoleHeld(held = true)
        }

        val after = repository.refreshSims()
        assertEquals(
            "re-grant must recover the pre-revoke inventory status",
            before.status,
            after.status
        )
    }
}
