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
                        hasCameraPermission = hasCameraPermission,
                        hasMicrophonePermission = false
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
                        hasCameraPermission = hasCameraPermission,
                        hasMicrophonePermission = false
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
                    hasCameraPermission = hasCameraPermission,
                    hasMicrophonePermission = false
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
                hasCameraPermission = true,
                hasMicrophonePermission = false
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
                hasCameraPermission = false,
                hasMicrophonePermission = false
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
                hasCameraPermission = true,
                hasMicrophonePermission = false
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
                        hasCameraPermission = hasCameraPermission,
                        hasMicrophonePermission = false
                    )
                )
            }
        }
    }

    @Test
    fun stateMask_activeCall_microphoneOnlyWhenGranted() {
        val microphone = 128
        for (video in listOf(false, true)) for (camera in listOf(false, true)) {
            val state = if (video) FgsTypePolicy.State.ACTIVE_VIDEO else FgsTypePolicy.State.ACTIVE_AUDIO
            val without = FgsTypePolicy.stateMask(state, video, camera, hasMicrophonePermission = false)!!
            val with = FgsTypePolicy.stateMask(state, video, camera, hasMicrophonePermission = true)!!
            assertEquals(without or microphone, with)
            assertEquals(false, FgsTypePolicy.hasMicrophone(without))
            assertEquals(true, FgsTypePolicy.hasMicrophone(with))
            assertEquals(without, FgsTypePolicy.withoutMicrophone(with))
        }
    }

    @Test
    fun stateMask_noCall_neverMicrophone() {
        for (state in listOf(FgsTypePolicy.State.REGISTRATION_IDLE, FgsTypePolicy.State.TEARDOWN_RESTORE)) {
            assertEquals(specialUse, FgsTypePolicy.stateMask(state, true, true, hasMicrophonePermission = true))
        }
    }
}
