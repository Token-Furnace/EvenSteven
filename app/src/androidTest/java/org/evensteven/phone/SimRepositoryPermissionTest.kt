package org.evensteven.phone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.evensteven.phone.data.SimRepository
import org.evensteven.phone.data.SimStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * READ_PHONE_STATE revocation against a real [SimRepository] (issue #27
 * residual; no calls, no activities).
 *
 * Two-phase because of two measured S25 (Android 17) behaviours:
 * 1. While the app holds the DIALER role, `pm revoke READ_PHONE_STATE`
 *    does not stick in-process (role grant and/or the startup-permission
 *    re-request in MainActivity silently undoes it; dumpsys shows
 *    granted=false right after revoke, granted=true after relaunch).
 *    Denial is therefore only observable with the role dropped.
 * 2. Dropping the role / revoking the permission kills the target
 *    process, which is the process hosting this instrumentation
 *    (`Process crashed` on device) — a single-run test cannot survive
 *    its own denial step.
 *
 * Protocol (adb-driven on device; CI unit tests do not run androidTest):
 *   phase=deny:  baseline must be non-RESTRICTED; writes the
 *     baseline status to files/denial-phase.txt, drops the DIALER role,
 *     revokes READ_PHONE_STATE. Process death here is EXPECTED.
 *   phase=verify: asserts RESTRICTED + empty lines (role still dropped,
 *     permission still revoked), then re-grants permission, restores the
 *     DIALER role, and asserts the baseline status is recovered.
 * On OEMs where the process survives the revoke, `deny` also asserts
 * RESTRICTED inline before returning.
 */
@RunWith(AndroidJUnit4::class)
class SimRepositoryPermissionTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun phase(): String =
        InstrumentationRegistry.getArguments().getString("phase") ?: "deny"

    private fun markerFile(): File = File(context.filesDir, "denial-phase.txt")

    private fun shell(cmd: String) {
        InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand(cmd)
            .close()
    }

    private fun setReadPhoneState(granted: Boolean) {
        val verb = if (granted) "grant" else "revoke"
        shell("pm $verb ${context.packageName} android.permission.READ_PHONE_STATE")
    }

    private fun setDialerRoleHeld(held: Boolean) {
        val verb = if (held) "add-role-holder" else "remove-role-holder"
        shell("cmd role $verb --user 0 android.app.role.DIALER ${context.packageName}")
    }

    @Test
    fun denyPhaseDropsRoleAndRevokes() {
        assumeTrue("phase=deny run", phase() == "deny")
        val ctx = context
        setReadPhoneState(granted = true)
        setDialerRoleHeld(held = true)
        val repository = SimRepository(ctx.applicationContext)
        val before = repository.refreshSims()
        assertTrue(
            "precondition: READ_PHONE_STATE granted + role held, baseline must not be RESTRICTED (was ${before.status})",
            before.status != SimStatus.RESTRICTED
        )
        markerFile().writeText(before.status.name)
        setDialerRoleHeld(held = false)
        setReadPhoneState(granted = false)
        // OEMs that do not kill the process on revoke/role-loss reach here:
        // denial must already be observable in-process. On S25 the process
        // dies at the revoke above and `verify` phase completes the proof.
        // S20 (Android 13) is a third shape, measured 2026-12-18: the process
        // SURVIVES but `pm revoke` may not be observable via checkSelfPermission
        // in-process (refresh returned the baseline EMPTY, which SimRepository
        // only reaches when canRead() is still true) — or may simply lag the
        // shell revoke. Poll briefly first; then gate the skip on the permission
        // checker itself: if it still reports GRANTED, denial is unobservable
        // in this process (harness limit, not product) and the fresh-process
        // `verify` phase completes the proof (marker above; role stays dropped
        // + permission revoked for it). If the checker says DENIED but status
        // is not RESTRICTED, the strict assert below hard-fails (product bug).
        var revoked = repository.refreshSims()
        var polls = 0
        while (revoked.status != SimStatus.RESTRICTED && polls < 10) {
            Thread.sleep(200)
            revoked = repository.refreshSims()
            polls++
        }
        val checkerDenied = context.checkSelfPermission(
            Manifest.permission.READ_PHONE_STATE
        ) != PackageManager.PERMISSION_GRANTED
        assumeTrue(
            "revoke not observable in-process on this OEM after ${polls * 200}ms poll " +
                "(status=${revoked.status}, checkerDenied=$checkerDenied); " +
                "deferring RESTRICTED assertion to verify phase",
            revoked.status == SimStatus.RESTRICTED || checkerDenied
        )
        assertEquals(SimStatus.RESTRICTED, revoked.status)
        assertTrue("revoked inventory must expose no lines", revoked.lines.isEmpty())
        // Survived: restore immediately so a lone deny run leaves no debris.
        setReadPhoneState(granted = true)
        setDialerRoleHeld(held = true)
        markerFile().delete()
    }

    @Test
    fun verifyPhaseAssertsRestrictedThenRestores() {
        assumeTrue("phase=verify run", phase() == "verify")
        val ctx = context
        val baseline = markerFile().readText().trim()
        val repository = SimRepository(ctx.applicationContext)
        val revoked = repository.refreshSims()
        assertEquals(
            "denied (role dropped + permission revoked) inventory must be RESTRICTED",
            SimStatus.RESTRICTED,
            revoked.status
        )
        assertTrue("revoked inventory must expose no lines", revoked.lines.isEmpty())
        assertEquals(SimStatus.RESTRICTED, repository.inventory.value.status)
        try {
            setReadPhoneState(granted = true)
            setDialerRoleHeld(held = true)
            // S25 finding: `pm revoke` also flips the READ_PHONE_STATE appop
            // to `ignore`, which `pm grant` alone does not reset, and the
            // in-process check can lag the grant. Reset the appop explicitly
            // and poll briefly instead of asserting instant recovery.
            shell("appops set ${context.packageName} READ_PHONE_STATE allow")
            var after = repository.refreshSims()
            var polls = 0
            while (after.status.name != baseline && polls < 10) {
                Thread.sleep(500)
                after = repository.refreshSims()
                polls++
            }
            assertEquals(
                "re-grant + role restore must recover baseline status (after $polls polls)",
                baseline,
                after.status.name
            )
        } finally {
            markerFile().delete()
        }
    }
}
