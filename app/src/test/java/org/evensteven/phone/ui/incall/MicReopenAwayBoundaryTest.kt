package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249 F2 failing-first pins: the previous-grant marker (micGrantedPrev=true,
 * granted at activity start) must not skip the capture reopen across an away
 * interval that contained a revoke+regrant (App info before returning). The
 * boundary recheck forgets the per-call reopen cache and the marker whenever
 * the away interval cannot prove continuity, so the seam re-opens exactly once.
 * RED on base -> GREEN with the fix.
 */
class MicReopenAwayBoundaryTest {

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val permissionOrAppInfo: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/PermissionOrAppInfo.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/PermissionOrAppInfo.kt")
    ).first { it.exists() }.readText()

    @Test
    fun resumeRechecksPermissionBoundaryBeforeGrantSeam() {
        val resume = activity.substringAfter("override fun onResume()")
        assertTrue(
            "onResume must recheck the away boundary before the grant seam",
            resume.contains("micGrantResumeRecheck()")
        )
        assertTrue(
            "the boundary recheck must run before the seam so the marker cannot skip a revoked interval",
            resume.indexOf("micGrantResumeRecheck()") < resume.indexOf("micGrantReopenSeam()")
        )
    }

    @Test
    fun pauseSnapshotsVerdictForBoundaryCompare() {
        assertTrue(
            "leaving must snapshot the verdict so the return recheck can see a boundary flip",
            activity.contains("micGrantedPauseSnapshot")
        )
    }

    @Test
    fun boundaryFlipForgetsReopenCacheOutcomeAndMarker() {
        assertTrue(
            "the boundary recheck function must exist",
            activity.contains("private fun micGrantResumeRecheck()")
        )
        val recheck = activity.substringAfter("private fun micGrantResumeRecheck()")
        assertTrue(
            "a boundary flip must forget the per-call reopen cache",
            recheck.contains("micReopenReset(it)")
        )
        assertTrue(
            "a boundary flip must forget the stored outcome",
            recheck.contains("micReopenOutcome = null")
        )
        assertTrue(
            "a boundary flip must invalidate the previous-grant marker",
            recheck.contains("micGrantedPrev = false")
        )
    }

    @Test
    fun settingsLeaveArmsMarkerInvalidation() {
        assertTrue(
            "the App-info leave must arm the marker invalidation before starting Settings",
            permissionOrAppInfo.contains("MicGrantLeaveWatch.arm()")
        )
    }

    @Test
    fun leaveWatchArmsExactlyOncePerLeave() {
        org.evensteven.phone.ui.MicGrantLeaveWatch.arm()
        assertTrue("armed leave must be consumed once", org.evensteven.phone.ui.MicGrantLeaveWatch.takeArmed())
        assertTrue(
            "second consume must be empty",
            !org.evensteven.phone.ui.MicGrantLeaveWatch.takeArmed()
        )
    }
}
