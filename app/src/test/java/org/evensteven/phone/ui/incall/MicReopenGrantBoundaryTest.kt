package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #1249mic P2 failing-first pins: a dialog grant consumed by the permission
 * result before onResume (ActivityResult precedes the resume pass) must not be
 * erased by the resume boundary recheck as if it were a boundary flip of the
 * same grant - otherwise the resume seam re-opens capture twice for one grant
 * (two hold/resume rebuilds, duplicated mic_reopen log). The consumed-grant
 * guard skips the same-grant reset; a distinct revoke+regrant keeps reopening
 * once more (flag cleared on observed loss). RED on base -> GREEN with the fix.
 */
class MicReopenGrantBoundaryTest {

    private val activity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun dialogGrantConsumptionGuardsBoundaryRecheckBeforeReset() {
        val recheck = activity.substringAfter("private fun micGrantResumeRecheck()")
        assertTrue(
            "the boundary recheck must consult the consumed-dialog-grant flag",
            recheck.contains("micGrantConsumedByResult")
        )
        assertTrue(
            "the same-grant guard must run before the marker reset erases the grant",
            recheck.indexOf("micGrantConsumedByResult") < recheck.indexOf("micGrantedPrev = false")
        )
    }

    @Test
    fun permissionResultMarksConsumedDialogGrant() {
        val onResult = activity.substringAfter("rememberPermissionOrAppInfo(onResult")
        assertTrue(
            "the permission result must mark a consumed dialog grant",
            onResult.contains("micGrantConsumedByResult = true")
        )
        assertTrue(
            "the marking must follow the seam invocation it records",
            onResult.indexOf("micGrantReopenSeam()") < onResult.indexOf("micGrantConsumedByResult = true")
        )
    }

    @Test
    fun observedPermissionLossClearsConsumedGrantFlag() {
        val observed = activity.substringAfter("LaunchedEffect(recordAudioGrantedNow)")
        assertTrue(
            "observed permission loss must clear the consumed-grant flag so a distinct regrant reopens once more",
            observed.contains("micGrantConsumedByResult = false")
        )
        assertTrue(
            "the clear must sit with the marker invalidation",
            observed.indexOf("micGrantConsumedByResult = false") > observed.indexOf("micGrantedPrev = false")
        )
    }

    @Test
    fun resumePassClearsConsumedGrantFlagAfterSeam() {
        val resume = activity.substringAfter("override fun onResume()")
        assertTrue(
            "the resume pass must clear the consumed-grant flag after the seam",
            resume.indexOf("micGrantReopenSeam()") < resume.indexOf("micGrantConsumedByResult = false")
        )
    }

    @Test
    fun seamExactlyOnceMarkerSkipsBeforeEngineReopen() {
        val seam = activity.substringAfter("private fun micGrantReopenSeam()")
        assertTrue(
            "the exactly-once marker must skip before the engine reopen is invoked",
            seam.indexOf("micGrantedPrev == true") < seam.indexOf("reopenMicCaptureOnGrant")
        )
    }

    @Test
    fun consumptionMarkedOnlyWhenEngineReopenInvoked() {
        val seam = activity.substringAfter("private fun micGrantReopenSeam()")
        assertTrue(
            "the consumption helper must arm before the engine reopen is invoked",
            seam.indexOf("micGrantReopenConsumed = true") < seam.indexOf("reopenMicCaptureOnGrant")
        )
        assertTrue(
            "an ineligible call must never mark consumption",
            activity.substringAfter("rememberPermissionOrAppInfo(onResult").contains("micGrantReopenConsumed")
        )
        assertTrue(
            "the marking condition must require the invoked reopen",
            activity.substringAfter("rememberPermissionOrAppInfo(onResult")
                .contains("grantWasDeniedBefore && micGrantedPrev && micGrantReopenConsumed")
        )
    }
}
