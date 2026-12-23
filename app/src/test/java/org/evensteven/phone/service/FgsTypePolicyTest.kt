package org.evensteven.phone.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pins the intended foreground-service type mask per call state (issue #2).
 * Platform values: FOREGROUND_SERVICE_TYPE_PHONE_CALL = 4,
 * FOREGROUND_SERVICE_TYPE_CAMERA = 64, so phoneCall|camera = 68.
 * REGISTRATION_IDLE is specialUse (boot-originated start; see FgsTypePolicy).
 * The masks are policy output only; SipForegroundService must never
 * substitute a different mask after a failure with the intended one.
 */
class FgsTypePolicyTest {

    private val phoneCall = 4
    private val phoneCallWithCamera = 4 or 64
    private val specialUse = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

    @Test
    fun stateMask_registrationIdle_specialUse() {
        for (isVideoCall in listOf(false, true)) {
            for (hasCameraPermission in listOf(false, true)) {
                assertEquals(
                    "isVideoCall=$isVideoCall hasCameraPermission=$hasCameraPermission",
                    specialUse,
                    FgsTypePolicy.stateMask(
                        FgsTypePolicy.State.REGISTRATION_IDLE,
                        isVideoCall = isVideoCall,
                        hasCameraPermission = hasCameraPermission
                    )
                )
            }
        }
    }

    @Test
    fun stateMask_ringing_nullNoOp() {
        for (isVideoCall in listOf(false, true)) {
            for (hasCameraPermission in listOf(false, true)) {
                assertNull(
                    FgsTypePolicy.stateMask(
                        FgsTypePolicy.State.RINGING,
                        isVideoCall = isVideoCall,
                        hasCameraPermission = hasCameraPermission
                    )
                )
            }
        }
    }

    @Test
    fun stateMask_activeAudio_phoneCall() {
        for (hasCameraPermission in listOf(false, true)) {
            assertEquals(
                phoneCall,
                FgsTypePolicy.stateMask(
                    FgsTypePolicy.State.ACTIVE_AUDIO,
                    isVideoCall = false,
                    hasCameraPermission = hasCameraPermission
                )
            )
        }
    }

    @Test
    fun stateMask_activeVideo_videoAndCameraGranted_phoneCallWithCamera() {
        assertEquals(
            phoneCallWithCamera,
            FgsTypePolicy.stateMask(
                FgsTypePolicy.State.ACTIVE_VIDEO,
                isVideoCall = true,
                hasCameraPermission = true
            )
        )
    }

    @Test
    fun stateMask_activeVideo_cameraPermissionDenied_phoneCall() {
        assertEquals(
            phoneCall,
            FgsTypePolicy.stateMask(
                FgsTypePolicy.State.ACTIVE_VIDEO,
                isVideoCall = true,
                hasCameraPermission = false
            )
        )
    }

    @Test
    fun stateMask_activeVideo_notVideoCall_phoneCall() {
        assertEquals(
            phoneCall,
            FgsTypePolicy.stateMask(
                FgsTypePolicy.State.ACTIVE_VIDEO,
                isVideoCall = false,
                hasCameraPermission = true
            )
        )
    }

    @Test
    fun stateMask_teardownRestore_specialUse() {
        for (isVideoCall in listOf(false, true)) {
            for (hasCameraPermission in listOf(false, true)) {
                assertEquals(
                    "isVideoCall=$isVideoCall hasCameraPermission=$hasCameraPermission",
                    specialUse,
                    FgsTypePolicy.stateMask(
                        FgsTypePolicy.State.TEARDOWN_RESTORE,
                        isVideoCall = isVideoCall,
                        hasCameraPermission = hasCameraPermission
                    )
                )
            }
        }
    }
}
